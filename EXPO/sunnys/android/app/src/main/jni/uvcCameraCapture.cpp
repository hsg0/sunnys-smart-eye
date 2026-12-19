/*
FILE: uvcCameraCapture.cpp
LOCATION: EXPO/sunnys/android/app/src/main/jni/uvcCameraCapture.cpp
WHY: Plugged-in USB webcams and the Waveshare USB TO AUDIO adapter use USB isochronous streams for live video, speaker output (VOLP/VOLN and VORN/VORP), and microphone input.
WHAT: Maintains continuous background UVC camera streams and provides direct USB Audio Class 1.0 isochronous speaker playback, microphone capture, and kernel-driver reattachment.
HOW: Uses Linux usbdevfs ioctl calls (USBDEVFS_SETINTERFACE, USBDEVFS_SUBMITURB, USBDEVFS_REAPURBNDELAY, USBDEVFS_DISCARDURB, USBDEVFS_IOCTL/USBDEVFS_CONNECT) on the USB file descriptor. Each camera keeps its own stream and uses a medium packet size (512 to 1024 bytes). Only the newest finished frame is returned. The first frame may wait up to 1 second. Later frames wait up to 20 milliseconds so a 30 frame-per-second request can return in time.
WHEN: Runs when the Private screen views USB cameras, listens to USB microphones, or speaks through the Waveshare USB TO AUDIO speakers.
WHERE: Called by PluggedDeviceModule.kt through JNI and compiled by EXPO/sunnys/android/app/src/main/jni/CMakeLists.txt.
*/

#include <jni.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace {

const int urbCount = 8;
const int packetsPerUrb = 32;
const size_t maximumFrameBytes = 1536 * 1024;

int64_t getMonotonicMilliseconds() {
  struct timespec currentTime {};
  clock_gettime(CLOCK_MONOTONIC, &currentTime);
  return static_cast<int64_t>(currentTime.tv_sec) * 1000LL +
         static_cast<int64_t>(currentTime.tv_nsec) / 1000000LL;
}

bool setUsbAlternateInterface(int usbFileDescriptor, int interfaceNumber, int alternateSetting) {
  struct usbdevfs_setinterface setInterfaceRequest {};
  setInterfaceRequest.interface = static_cast<unsigned int>(interfaceNumber);
  setInterfaceRequest.altsetting = static_cast<unsigned int>(alternateSetting);
  return ioctl(usbFileDescriptor, USBDEVFS_SETINTERFACE, &setInterfaceRequest) == 0;
}

bool claimUsbInterface(int usbFileDescriptor, int interfaceNumber) {
  unsigned int iface = static_cast<unsigned int>(interfaceNumber);
  struct usbdevfs_ioctl disconnectRequest {};
  disconnectRequest.ifno = interfaceNumber;
  disconnectRequest.ioctl_code = USBDEVFS_DISCONNECT;
  disconnectRequest.data = nullptr;
  ioctl(usbFileDescriptor, USBDEVFS_IOCTL, &disconnectRequest);
  return ioctl(usbFileDescriptor, USBDEVFS_CLAIMINTERFACE, &iface) == 0;
}

void releaseAndReconnectUsbInterface(int usbFileDescriptor, int interfaceNumber) {
  unsigned int iface = static_cast<unsigned int>(interfaceNumber);
  ioctl(usbFileDescriptor, USBDEVFS_RELEASEINTERFACE, &iface);
  struct usbdevfs_ioctl connectRequest {};
  connectRequest.ifno = interfaceNumber;
  connectRequest.ioctl_code = USBDEVFS_CONNECT;
  connectRequest.data = nullptr;
  ioctl(usbFileDescriptor, USBDEVFS_IOCTL, &connectRequest);
}

void setUac1EndpointSampleRate(int usbFileDescriptor, int endpointAddress, int sampleRate) {
  uint8_t rateBytes[3] = {
      static_cast<uint8_t>(sampleRate & 0xFF),
      static_cast<uint8_t>((sampleRate >> 8) & 0xFF),
      static_cast<uint8_t>((sampleRate >> 16) & 0xFF),
  };
  struct usbdevfs_ctrltransfer ctrl {};
  ctrl.bRequestType = 0x22;
  ctrl.bRequest = 0x01;
  ctrl.wValue = 0x0100;
  ctrl.wIndex = static_cast<uint16_t>(endpointAddress & 0xFF);
  ctrl.wLength = 3;
  ctrl.timeout = 300;
  ctrl.data = rateBytes;
  ioctl(usbFileDescriptor, USBDEVFS_CONTROL, &ctrl);
}

int findJpegStartOffset(const uint8_t* dataBuffer, int dataLength) {
  for (int byteIndex = 0; byteIndex + 1 < dataLength; ++byteIndex) {
    if (dataBuffer[byteIndex] == 0xFF && dataBuffer[byteIndex + 1] == 0xD8) {
      return byteIndex;
    }
  }
  return -1;
}

int findJpegEndOffset(const std::vector<uint8_t>& frameBytes) {
  if (frameBytes.size() < 600) {
    return -1;
  }
  if (frameBytes[0] != 0xFF || frameBytes[1] != 0xD8) {
    return -1;
  }
  for (size_t byteIndex = frameBytes.size() - 2; byteIndex > 2; --byteIndex) {
    if (frameBytes[byteIndex] == 0xFF && frameBytes[byteIndex + 1] == 0xD9) {
      return static_cast<int>(byteIndex + 2);
    }
  }
  return -1;
}

struct PersistentUvcStream {
  int usbFileDescriptor = -1;
  int streamingInterfaceNumber = -1;
  int chosenAlternateSetting = -1;
  int chosenPacketSize = 0;
  int endpointAddress = 0;
  int expectedFrameBytes = 0;
  bool isMjpegStream = true;

  std::atomic<bool> keepRunning{false};
  std::atomic<int> reapedUrbCount{0};
  std::atomic<int> nonEmptyPacketCount{0};
  std::atomic<int> maxBytesCollected{0};
  std::atomic<int> completedFrameCount{0};
  int lastDeliveredFrameCount = 0;
  int64_t progressCheckedAtMs = 0;
  int completedCountAtProgressCheck = 0;
  int maxBytesAtProgressCheck = 0;

  std::mutex frameMutex;
  std::vector<uint8_t> latestFrameBytes;
  std::thread workerThread;
};

std::mutex streamsMapMutex;
std::map<int, std::shared_ptr<PersistentUvcStream>> activeStreamsByFd;

void stopStreamInternal(const std::shared_ptr<PersistentUvcStream>& stream) {
  if (!stream) {
    return;
  }
  stream->keepRunning.store(false);
  if (stream->workerThread.joinable()) {
    stream->workerThread.join();
  }
}

void runContinuousUvcLoop(std::shared_ptr<PersistentUvcStream> stream) {
  const int fd = stream->usbFileDescriptor;
  const int packetSize = stream->chosenPacketSize;
  size_t urbStructBytes =
      sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * packetsPerUrb;

  std::vector<usbdevfs_urb*> allocatedUrbs(urbCount, nullptr);
  std::vector<std::vector<uint8_t>> urbBuffers(urbCount);

  for (int urbIndex = 0; urbIndex < urbCount; ++urbIndex) {
    urbBuffers[urbIndex].assign(static_cast<size_t>(packetSize * packetsPerUrb), 0);
    auto* urb = static_cast<usbdevfs_urb*>(std::calloc(1, urbStructBytes));
    if (urb == nullptr) {
      stream->keepRunning.store(false);
      break;
    }
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<unsigned char>(stream->endpointAddress & 0xFF);
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->buffer = urbBuffers[urbIndex].data();
    urb->buffer_length = static_cast<int>(urbBuffers[urbIndex].size());
    urb->number_of_packets = packetsPerUrb;
    for (int packetIndex = 0; packetIndex < packetsPerUrb; ++packetIndex) {
      urb->iso_frame_desc[packetIndex].length = static_cast<unsigned int>(packetSize);
    }
    allocatedUrbs[urbIndex] = urb;
    if (ioctl(fd, USBDEVFS_SUBMITURB, urb) < 0) {
      stream->keepRunning.store(false);
      break;
    }
  }

  std::vector<uint8_t> currentFrameBytes;
  currentFrameBytes.reserve(256 * 1024);
  bool syncedToFrameBoundary = false;
  int previousFrameIdentifier = -1;

  while (stream->keepRunning.load()) {
    usbdevfs_urb* completedUrb = nullptr;
    if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &completedUrb) < 0 || completedUrb == nullptr) {
      usleep(2500);
      continue;
    }

    stream->reapedUrbCount.fetch_add(1);
    auto* baseBuffer = static_cast<uint8_t*>(completedUrb->buffer);
    int packetOffset = 0;

    for (int packetIndex = 0; packetIndex < completedUrb->number_of_packets; ++packetIndex) {
      const usbdevfs_iso_packet_desc& packetDescriptor = completedUrb->iso_frame_desc[packetIndex];
      const uint8_t* packetPointer = baseBuffer + packetOffset;
      packetOffset += static_cast<int>(packetDescriptor.length);

      if (packetDescriptor.status != 0 || packetDescriptor.actual_length < 2) {
        continue;
      }

      int headerLength = packetPointer[0] & 0xFF;
      int headerFlags = packetPointer[1] & 0xFF;
      if (headerLength < 2 ||
          headerLength > static_cast<int>(packetDescriptor.actual_length) ||
          headerLength > 12) {
        continue;
      }

      bool streamError = (headerFlags & 0x40) != 0;
      bool endOfFrame = (headerFlags & 0x02) != 0;
      int frameIdentifier = headerFlags & 0x01;

      if (streamError) {
        currentFrameBytes.clear();
        continue;
      }

      if (previousFrameIdentifier != -1 && frameIdentifier != previousFrameIdentifier) {
        if (syncedToFrameBoundary) {
          int jpegEnd = findJpegEndOffset(currentFrameBytes);
          if (jpegEnd > 0) {
            std::lock_guard<std::mutex> lock(stream->frameMutex);
            stream->latestFrameBytes.assign(
                currentFrameBytes.begin(),
                currentFrameBytes.begin() + jpegEnd);
            stream->completedFrameCount.fetch_add(1);
          } else if (!stream->isMjpegStream && stream->expectedFrameBytes > 0 &&
                     static_cast<int>(currentFrameBytes.size()) >= (stream->expectedFrameBytes * 3) / 4) {
            std::lock_guard<std::mutex> lock(stream->frameMutex);
            stream->latestFrameBytes = currentFrameBytes;
            if (static_cast<int>(stream->latestFrameBytes.size()) < stream->expectedFrameBytes) {
              stream->latestFrameBytes.resize(static_cast<size_t>(stream->expectedFrameBytes), 128);
            }
            stream->completedFrameCount.fetch_add(1);
          }
        }
        syncedToFrameBoundary = true;
        currentFrameBytes.clear();
      }
      previousFrameIdentifier = frameIdentifier;

      const uint8_t* payloadPointer = packetPointer + headerLength;
      int payloadLength = static_cast<int>(packetDescriptor.actual_length) - headerLength;

      if (payloadLength > 0) {
        stream->nonEmptyPacketCount.fetch_add(1);
        int jpegStartOffset = findJpegStartOffset(payloadPointer, payloadLength);
        if (currentFrameBytes.empty() && jpegStartOffset >= 0) {
          syncedToFrameBoundary = true;
          currentFrameBytes.insert(
              currentFrameBytes.end(),
              payloadPointer + jpegStartOffset,
              payloadPointer + payloadLength);
        } else if (syncedToFrameBoundary) {
          if (currentFrameBytes.size() + static_cast<size_t>(payloadLength) <= maximumFrameBytes) {
            currentFrameBytes.insert(
                currentFrameBytes.end(),
                payloadPointer,
                payloadPointer + payloadLength);
          } else {
            currentFrameBytes.clear();
          }
        }

        int currentSize = static_cast<int>(currentFrameBytes.size());
        if (currentSize > stream->maxBytesCollected.load()) {
          stream->maxBytesCollected.store(currentSize);
        }
      }

      int jpegEndOffset = findJpegEndOffset(currentFrameBytes);
      if (jpegEndOffset > 0) {
        {
          std::lock_guard<std::mutex> lock(stream->frameMutex);
          stream->latestFrameBytes.assign(
              currentFrameBytes.begin(),
              currentFrameBytes.begin() + jpegEndOffset);
          stream->completedFrameCount.fetch_add(1);
        }
        currentFrameBytes.clear();
      } else if (!stream->isMjpegStream && syncedToFrameBoundary && stream->expectedFrameBytes > 0 &&
                 static_cast<int>(currentFrameBytes.size()) >= stream->expectedFrameBytes) {
        {
          std::lock_guard<std::mutex> lock(stream->frameMutex);
          stream->latestFrameBytes.assign(
              currentFrameBytes.begin(),
              currentFrameBytes.begin() + stream->expectedFrameBytes);
          stream->completedFrameCount.fetch_add(1);
        }
        currentFrameBytes.clear();
      }

      if (endOfFrame) {
        if (!stream->isMjpegStream && syncedToFrameBoundary && stream->expectedFrameBytes > 0 &&
            static_cast<int>(currentFrameBytes.size()) >= (stream->expectedFrameBytes * 3) / 4) {
          std::lock_guard<std::mutex> lock(stream->frameMutex);
          stream->latestFrameBytes = currentFrameBytes;
          if (static_cast<int>(stream->latestFrameBytes.size()) < stream->expectedFrameBytes) {
            stream->latestFrameBytes.resize(static_cast<size_t>(stream->expectedFrameBytes), 128);
          }
          stream->completedFrameCount.fetch_add(1);
        }
        syncedToFrameBoundary = true;
        currentFrameBytes.clear();
      }
    }

    if (stream->keepRunning.load()) {
      for (int packetIndex = 0; packetIndex < completedUrb->number_of_packets; ++packetIndex) {
        completedUrb->iso_frame_desc[packetIndex].actual_length = 0;
        completedUrb->iso_frame_desc[packetIndex].status = 0;
      }
      if (ioctl(fd, USBDEVFS_SUBMITURB, completedUrb) < 0) {
        break;
      }
    }
  }

  // The read loop ended, so the next request must start a fresh stream
  // instead of handing back the last picture forever.
  stream->keepRunning.store(false);

  for (int urbIndex = 0; urbIndex < urbCount; ++urbIndex) {
    if (allocatedUrbs[urbIndex] != nullptr) {
      ioctl(fd, USBDEVFS_DISCARDURB, allocatedUrbs[urbIndex]);
    }
  }
  void* remainingUrb = nullptr;
  while (ioctl(fd, USBDEVFS_REAPURBNDELAY, &remainingUrb) == 0) {
  }
  for (int urbIndex = 0; urbIndex < urbCount; ++urbIndex) {
    std::free(allocatedUrbs[urbIndex]);
  }
  setUsbAlternateInterface(fd, stream->streamingInterfaceNumber, 0);
}

std::shared_ptr<PersistentUvcStream> getOrStartStream(
    int usbFileDescriptor,
    int streamingInterfaceNumber,
    const std::vector<int>& candidateAlts,
    const std::vector<int>& candidatePacketSizes,
    int endpointAddress,
    int expectedFrameBytes,
    bool isMjpegStream) {
  std::lock_guard<std::mutex> mapLock(streamsMapMutex);
  bool anotherCameraIsStreaming = false;
  for (const auto& pair : activeStreamsByFd) {
    if (pair.first != usbFileDescriptor && pair.second->keepRunning.load()) {
      anotherCameraIsStreaming = true;
      break;
    }
  }

  // Two cameras on one hub cannot both keep the largest packet size.
  // 1024 bytes leaves enough room for the other camera to keep finishing frames.
  const int sharedPacketLimit = 1024;
  std::vector<int> altsToTry;
  std::vector<int> packetSizesToTry;
  int largestAllowedPacket = anotherCameraIsStreaming ? sharedPacketLimit : 100000;

  auto existingIt = activeStreamsByFd.find(usbFileDescriptor);
  if (existingIt != activeStreamsByFd.end() && existingIt->second->keepRunning.load()) {
    auto runningStream = existingIt->second;
    bool packetTooBigForTwoCameras =
        anotherCameraIsStreaming && runningStream->chosenPacketSize > sharedPacketLimit;
    if (!packetTooBigForTwoCameras) {
      return runningStream;
    }
    stopStreamInternal(runningStream);
    activeStreamsByFd.erase(existingIt);
  } else if (existingIt != activeStreamsByFd.end()) {
    stopStreamInternal(existingIt->second);
    activeStreamsByFd.erase(existingIt);
  }

  for (size_t index = 0; index < candidateAlts.size(); ++index) {
    int packetSize = candidatePacketSizes[index];
    if (packetSize > 0 && packetSize <= largestAllowedPacket) {
      altsToTry.push_back(candidateAlts[index]);
      packetSizesToTry.push_back(packetSize);
    }
  }
  if (altsToTry.empty()) {
    altsToTry = candidateAlts;
    packetSizesToTry = candidatePacketSizes;
  }
  // A tiny packet submits successfully but often never finishes a JPEG.
  // Try 512–1024 bytes first, then larger packets, and only then the tiny ones.
  auto packetRank = [](int packetSize) -> int {
    if (packetSize >= 512 && packetSize <= 1024) {
      return 0;
    }
    if (packetSize > 1024) {
      return 1;
    }
    return 2;
  };
  for (size_t leftIndex = 0; leftIndex + 1 < packetSizesToTry.size(); ++leftIndex) {
    for (size_t rightIndex = leftIndex + 1; rightIndex < packetSizesToTry.size(); ++rightIndex) {
      int leftRank = packetRank(packetSizesToTry[leftIndex]);
      int rightRank = packetRank(packetSizesToTry[rightIndex]);
      bool rightIsBetter = rightRank < leftRank ||
          (rightRank == leftRank && packetSizesToTry[rightIndex] < packetSizesToTry[leftIndex]);
      if (rightIsBetter) {
        std::swap(packetSizesToTry[leftIndex], packetSizesToTry[rightIndex]);
        std::swap(altsToTry[leftIndex], altsToTry[rightIndex]);
      }
    }
  }

  auto trySelectAlt = [&]() -> std::pair<int, int> {
    for (size_t index = 0; index < altsToTry.size(); ++index) {
      int alt = altsToTry[index];
      int pkt = packetSizesToTry[index];
      if (alt <= 0 || pkt <= 0) {
        continue;
      }
      if (!setUsbAlternateInterface(usbFileDescriptor, streamingInterfaceNumber, alt)) {
        continue;
      }
      size_t testUrbBytes = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * 8;
      std::vector<uint8_t> testBuffer(static_cast<size_t>(pkt * 8), 0);
      auto* testUrb = static_cast<usbdevfs_urb*>(std::calloc(1, testUrbBytes));
      if (!testUrb) {
        continue;
      }
      testUrb->type = USBDEVFS_URB_TYPE_ISO;
      testUrb->endpoint = static_cast<unsigned char>(endpointAddress & 0xFF);
      testUrb->flags = USBDEVFS_URB_ISO_ASAP;
      testUrb->buffer = testBuffer.data();
      testUrb->buffer_length = static_cast<int>(testBuffer.size());
      testUrb->number_of_packets = 8;
      for (int i = 0; i < 8; ++i) {
        testUrb->iso_frame_desc[i].length = static_cast<unsigned int>(pkt);
      }
      int submitStatus = ioctl(usbFileDescriptor, USBDEVFS_SUBMITURB, testUrb);
      if (submitStatus == 0) {
        ioctl(usbFileDescriptor, USBDEVFS_DISCARDURB, testUrb);
        void* reaped = nullptr;
        while (ioctl(usbFileDescriptor, USBDEVFS_REAPURBNDELAY, &reaped) == 0) {
        }
        std::free(testUrb);
        return {alt, pkt};
      }
      std::free(testUrb);
      setUsbAlternateInterface(usbFileDescriptor, streamingInterfaceNumber, 0);
    }
    return {-1, 0};
  };

  auto chosen = trySelectAlt();
  if (chosen.first < 0) {
    return nullptr;
  }

  auto stream = std::make_shared<PersistentUvcStream>();
  stream->usbFileDescriptor = usbFileDescriptor;
  stream->streamingInterfaceNumber = streamingInterfaceNumber;
  stream->chosenAlternateSetting = chosen.first;
  stream->chosenPacketSize = chosen.second;
  stream->endpointAddress = endpointAddress;
  stream->expectedFrameBytes = expectedFrameBytes;
  stream->isMjpegStream = isMjpegStream;
  stream->keepRunning.store(true);
  stream->progressCheckedAtMs = getMonotonicMilliseconds();
  stream->completedCountAtProgressCheck = 0;
  stream->maxBytesAtProgressCheck = 0;
  stream->workerThread = std::thread(runContinuousUvcLoop, stream);
  activeStreamsByFd[usbFileDescriptor] = stream;
  return stream;
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_com_anonymous_sunnys_PluggedDeviceModule_reattachUsbAudioDrivers(
    JNIEnv* /* jniEnvironment */,
    jobject /* thiz */,
    jint usbFileDescriptor,
    jint interfaceCount) {
  if (usbFileDescriptor < 0) {
    return;
  }
  for (int iface = 0; iface < interfaceCount; ++iface) {
    releaseAndReconnectUsbInterface(usbFileDescriptor, iface);
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_anonymous_sunnys_PluggedDeviceModule_playUsbAudioIsochronousOut(
    JNIEnv* jniEnvironment,
    jobject /* thiz */,
    jint usbFileDescriptor,
    jint streamingInterfaceNumber,
    jint alternateSetting,
    jint endpointAddress,
    jint sampleRate,
    jint channelCount,
    jint maxPacketSize,
    jbyteArray pcmBytesArray) {
  if (usbFileDescriptor < 0 || pcmBytesArray == nullptr || sampleRate <= 0 || channelCount <= 0) {
    return JNI_FALSE;
  }

  jsize totalPcmBytes = jniEnvironment->GetArrayLength(pcmBytesArray);
  if (totalPcmBytes <= 0) {
    return JNI_FALSE;
  }

  if (!claimUsbInterface(usbFileDescriptor, streamingInterfaceNumber)) {
    return JNI_FALSE;
  }
  if (!setUsbAlternateInterface(usbFileDescriptor, streamingInterfaceNumber, alternateSetting)) {
    releaseAndReconnectUsbInterface(usbFileDescriptor, streamingInterfaceNumber);
    return JNI_FALSE;
  }
  setUac1EndpointSampleRate(usbFileDescriptor, endpointAddress, sampleRate);

  std::vector<uint8_t> pcmData(static_cast<size_t>(totalPcmBytes));
  jniEnvironment->GetByteArrayRegion(
      pcmBytesArray,
      0,
      totalPcmBytes,
      reinterpret_cast<jbyte*>(pcmData.data()));

  const int frameByteStep = channelCount * 2;
  const int audioUrbCount = 4;
  const int audioPacketsPerUrb = 20;
  const int safeMaxPacket = std::max(maxPacketSize, ((sampleRate / 1000) + 2) * frameByteStep);
  size_t urbStructBytes =
      sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * audioPacketsPerUrb;

  std::vector<usbdevfs_urb*> urbs(audioUrbCount, nullptr);
  std::vector<std::vector<uint8_t>> buffers(audioUrbCount);
  size_t readCursor = 0;
  uint64_t sampleRemainder = 0;

  auto fillAndSubmitUrb = [&](int urbIndex) -> bool {
    if (readCursor >= pcmData.size()) {
      return false;
    }
    auto* urb = urbs[urbIndex];
    auto& buf = buffers[urbIndex];
    size_t bufferOffset = 0;
    int activePackets = 0;

    for (int pktIdx = 0; pktIdx < audioPacketsPerUrb; ++pktIdx) {
      if (readCursor >= pcmData.size()) {
        break;
      }
      sampleRemainder += static_cast<uint64_t>(sampleRate);
      int samplesThisMs = static_cast<int>(sampleRemainder / 1000ULL);
      sampleRemainder %= 1000ULL;
      int bytesThisMs = std::min(samplesThisMs * frameByteStep, safeMaxPacket);
      int available = static_cast<int>(pcmData.size() - readCursor);
      int copyBytes = std::min(bytesThisMs, available);

      std::memcpy(buf.data() + bufferOffset, pcmData.data() + readCursor, static_cast<size_t>(copyBytes));
      if (copyBytes < bytesThisMs) {
        std::memset(buf.data() + bufferOffset + copyBytes, 0, static_cast<size_t>(bytesThisMs - copyBytes));
      }
      readCursor += static_cast<size_t>(copyBytes);
      urb->iso_frame_desc[pktIdx].length = static_cast<unsigned int>(bytesThisMs);
      urb->iso_frame_desc[pktIdx].actual_length = 0;
      urb->iso_frame_desc[pktIdx].status = 0;
      bufferOffset += static_cast<size_t>(bytesThisMs);
      activePackets += 1;
    }

    if (activePackets == 0) {
      return false;
    }
    urb->buffer = buf.data();
    urb->buffer_length = static_cast<int>(bufferOffset);
    urb->number_of_packets = activePackets;
    return ioctl(usbFileDescriptor, USBDEVFS_SUBMITURB, urb) == 0;
  };

  int inFlightUrbs = 0;
  for (int urbIndex = 0; urbIndex < audioUrbCount; ++urbIndex) {
    buffers[urbIndex].assign(static_cast<size_t>(safeMaxPacket * audioPacketsPerUrb), 0);
    auto* urb = static_cast<usbdevfs_urb*>(std::calloc(1, urbStructBytes));
    if (!urb) {
      break;
    }
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<unsigned char>(endpointAddress & 0x7F);
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->usercontext = reinterpret_cast<void*>(static_cast<intptr_t>(urbIndex));
    urbs[urbIndex] = urb;
    if (fillAndSubmitUrb(urbIndex)) {
      inFlightUrbs += 1;
    }
  }

  int64_t deadline =
      getMonotonicMilliseconds() +
      static_cast<int64_t>((pcmData.size() * 1000ULL) / static_cast<size_t>(sampleRate * frameByteStep)) +
      1500LL;

  while (inFlightUrbs > 0 && getMonotonicMilliseconds() < deadline) {
    usbdevfs_urb* completedUrb = nullptr;
    if (ioctl(usbFileDescriptor, USBDEVFS_REAPURBNDELAY, &completedUrb) < 0 ||
        completedUrb == nullptr) {
      usleep(2000);
      continue;
    }
    inFlightUrbs -= 1;
    int urbIndex = static_cast<int>(reinterpret_cast<intptr_t>(completedUrb->usercontext));
    if (urbIndex >= 0 && urbIndex < audioUrbCount && fillAndSubmitUrb(urbIndex)) {
      inFlightUrbs += 1;
    }
  }

  for (int urbIndex = 0; urbIndex < audioUrbCount; ++urbIndex) {
    if (urbs[urbIndex] != nullptr) {
      ioctl(usbFileDescriptor, USBDEVFS_DISCARDURB, urbs[urbIndex]);
    }
  }
  void* remaining = nullptr;
  while (ioctl(usbFileDescriptor, USBDEVFS_REAPURBNDELAY, &remaining) == 0) {
  }
  for (int urbIndex = 0; urbIndex < audioUrbCount; ++urbIndex) {
    std::free(urbs[urbIndex]);
  }

  setUsbAlternateInterface(usbFileDescriptor, streamingInterfaceNumber, 0);
  releaseAndReconnectUsbInterface(usbFileDescriptor, streamingInterfaceNumber);
  return JNI_TRUE;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_anonymous_sunnys_PluggedDeviceModule_captureUsbAudioIsochronousIn(
    JNIEnv* jniEnvironment,
    jobject /* thiz */,
    jint usbFileDescriptor,
    jint streamingInterfaceNumber,
    jint alternateSetting,
    jint endpointAddress,
    jint sampleRate,
    jint maxPacketSize,
    jint durationMilliseconds) {
  if (usbFileDescriptor < 0 || maxPacketSize <= 0 || durationMilliseconds <= 0) {
    return nullptr;
  }

  if (!claimUsbInterface(usbFileDescriptor, streamingInterfaceNumber)) {
    return nullptr;
  }
  if (!setUsbAlternateInterface(usbFileDescriptor, streamingInterfaceNumber, alternateSetting)) {
    releaseAndReconnectUsbInterface(usbFileDescriptor, streamingInterfaceNumber);
    return nullptr;
  }
  setUac1EndpointSampleRate(usbFileDescriptor, endpointAddress, sampleRate);

  const int audioUrbCount = 4;
  const int audioPacketsPerUrb = 20;
  size_t urbStructBytes =
      sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * audioPacketsPerUrb;

  std::vector<usbdevfs_urb*> urbs(audioUrbCount, nullptr);
  std::vector<std::vector<uint8_t>> buffers(audioUrbCount);
  int submitted = 0;

  for (int urbIndex = 0; urbIndex < audioUrbCount; ++urbIndex) {
    buffers[urbIndex].assign(static_cast<size_t>(maxPacketSize * audioPacketsPerUrb), 0);
    auto* urb = static_cast<usbdevfs_urb*>(std::calloc(1, urbStructBytes));
    if (!urb) {
      break;
    }
    urb->type = USBDEVFS_URB_TYPE_ISO;
    urb->endpoint = static_cast<unsigned char>((endpointAddress & 0x7F) | 0x80);
    urb->flags = USBDEVFS_URB_ISO_ASAP;
    urb->buffer = buffers[urbIndex].data();
    urb->buffer_length = static_cast<int>(buffers[urbIndex].size());
    urb->number_of_packets = audioPacketsPerUrb;
    for (int pktIdx = 0; pktIdx < audioPacketsPerUrb; ++pktIdx) {
      urb->iso_frame_desc[pktIdx].length = static_cast<unsigned int>(maxPacketSize);
    }
    urbs[urbIndex] = urb;
    if (ioctl(usbFileDescriptor, USBDEVFS_SUBMITURB, urb) == 0) {
      submitted += 1;
    }
  }

  std::vector<uint8_t> recordedPcm;
  recordedPcm.reserve(static_cast<size_t>((sampleRate * 2 * durationMilliseconds) / 1000 + 4096));
  int64_t deadline = getMonotonicMilliseconds() + durationMilliseconds;

  while (submitted > 0 && getMonotonicMilliseconds() < deadline) {
    usbdevfs_urb* completedUrb = nullptr;
    if (ioctl(usbFileDescriptor, USBDEVFS_REAPURBNDELAY, &completedUrb) < 0 ||
        completedUrb == nullptr) {
      usleep(2000);
      continue;
    }
    auto* baseBuf = static_cast<uint8_t*>(completedUrb->buffer);
    int offset = 0;
    for (int pktIdx = 0; pktIdx < completedUrb->number_of_packets; ++pktIdx) {
      const auto& desc = completedUrb->iso_frame_desc[pktIdx];
      if (desc.status == 0 && desc.actual_length > 0) {
        recordedPcm.insert(
            recordedPcm.end(),
            baseBuf + offset,
            baseBuf + offset + desc.actual_length);
      }
      offset += static_cast<int>(desc.length);
      completedUrb->iso_frame_desc[pktIdx].actual_length = 0;
      completedUrb->iso_frame_desc[pktIdx].status = 0;
    }
    if (getMonotonicMilliseconds() < deadline) {
      ioctl(usbFileDescriptor, USBDEVFS_SUBMITURB, completedUrb);
    } else {
      submitted -= 1;
    }
  }

  for (int urbIndex = 0; urbIndex < audioUrbCount; ++urbIndex) {
    if (urbs[urbIndex] != nullptr) {
      ioctl(usbFileDescriptor, USBDEVFS_DISCARDURB, urbs[urbIndex]);
    }
  }
  void* remaining = nullptr;
  while (ioctl(usbFileDescriptor, USBDEVFS_REAPURBNDELAY, &remaining) == 0) {
  }
  for (int urbIndex = 0; urbIndex < audioUrbCount; ++urbIndex) {
    std::free(urbs[urbIndex]);
  }

  setUsbAlternateInterface(usbFileDescriptor, streamingInterfaceNumber, 0);
  releaseAndReconnectUsbInterface(usbFileDescriptor, streamingInterfaceNumber);

  if (recordedPcm.empty()) {
    return nullptr;
  }

  jbyteArray resultArray =
      jniEnvironment->NewByteArray(static_cast<jsize>(recordedPcm.size()));
  if (resultArray == nullptr) {
    return nullptr;
  }
  jniEnvironment->SetByteArrayRegion(
      resultArray,
      0,
      static_cast<jsize>(recordedPcm.size()),
      reinterpret_cast<const jbyte*>(recordedPcm.data()));
  return resultArray;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_anonymous_sunnys_PluggedDeviceModule_isUvcStreamRunning(
    JNIEnv* /* jniEnvironment */,
    jobject /* thiz */,
    jint usbFileDescriptor) {
  std::lock_guard<std::mutex> mapLock(streamsMapMutex);
  auto it = activeStreamsByFd.find(usbFileDescriptor);
  return (it != activeStreamsByFd.end() && it->second->keepRunning.load()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_anonymous_sunnys_PluggedDeviceModule_stopUvcIsochronousStream(
    JNIEnv* /* jniEnvironment */,
    jobject /* thiz */,
    jint usbFileDescriptor) {
  std::shared_ptr<PersistentUvcStream> streamToStop;
  {
    std::lock_guard<std::mutex> mapLock(streamsMapMutex);
    auto it = activeStreamsByFd.find(usbFileDescriptor);
    if (it != activeStreamsByFd.end()) {
      streamToStop = it->second;
      activeStreamsByFd.erase(it);
    }
  }
  stopStreamInternal(streamToStop);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_anonymous_sunnys_PluggedDeviceModule_captureUvcIsochronousFrame(
    JNIEnv* jniEnvironment,
    jobject /* thiz */,
    jint usbFileDescriptor,
    jint streamingInterfaceNumber,
    jintArray alternateSettingsArray,
    jintArray packetSizesArray,
    jint endpointAddress,
    jint expectedFrameBytes,
    jboolean isMjpegStream,
    jintArray diagnosticsArray) {
  if (usbFileDescriptor < 0 || alternateSettingsArray == nullptr || packetSizesArray == nullptr) {
    return nullptr;
  }

  jsize candidateCount = jniEnvironment->GetArrayLength(alternateSettingsArray);
  if (candidateCount <= 0 || jniEnvironment->GetArrayLength(packetSizesArray) < candidateCount) {
    return nullptr;
  }

  jint* alternateSettings = jniEnvironment->GetIntArrayElements(alternateSettingsArray, nullptr);
  jint* packetSizes = jniEnvironment->GetIntArrayElements(packetSizesArray, nullptr);
  std::vector<int> candidateAlts(alternateSettings, alternateSettings + candidateCount);
  std::vector<int> candidatePkts(packetSizes, packetSizes + candidateCount);
  jniEnvironment->ReleaseIntArrayElements(alternateSettingsArray, alternateSettings, JNI_ABORT);
  jniEnvironment->ReleaseIntArrayElements(packetSizesArray, packetSizes, JNI_ABORT);

  auto stream = getOrStartStream(
      usbFileDescriptor,
      streamingInterfaceNumber,
      candidateAlts,
      candidatePkts,
      endpointAddress,
      expectedFrameBytes,
      isMjpegStream == JNI_TRUE);

  if (!stream) {
    return nullptr;
  }

  // The first picture can take about a second to assemble.
  // After that, wait only 20 ms so a 30 frame-per-second poll is not blocked.
  int waitMilliseconds = stream->completedFrameCount.load() == 0 ? 1000 : 20;
  int64_t waitDeadline = getMonotonicMilliseconds() + waitMilliseconds;
  while (getMonotonicMilliseconds() < waitDeadline && stream->keepRunning.load()) {
    int currentCount = stream->completedFrameCount.load();
    if (currentCount > stream->lastDeliveredFrameCount) {
      break;
    }
    usleep(15000);
  }

  if (diagnosticsArray != nullptr && jniEnvironment->GetArrayLength(diagnosticsArray) >= 5) {
    jint diagnosticsValues[5] = {
        stream->chosenAlternateSetting,
        stream->chosenPacketSize,
        stream->reapedUrbCount.load(),
        stream->nonEmptyPacketCount.load(),
        stream->maxBytesCollected.load(),
    };
    jniEnvironment->SetIntArrayRegion(diagnosticsArray, 0, 5, diagnosticsValues);
  }

  std::vector<uint8_t> frameCopy;
  {
    std::lock_guard<std::mutex> lock(stream->frameMutex);
    int finishedFrameCount = stream->completedFrameCount.load();
    if (finishedFrameCount > stream->lastDeliveredFrameCount &&
        !stream->latestFrameBytes.empty()) {
      frameCopy = stream->latestFrameBytes;
      stream->lastDeliveredFrameCount = finishedFrameCount;
    }
  }

  if (frameCopy.empty()) {
    return nullptr;
  }

  jbyteArray resultArray =
      jniEnvironment->NewByteArray(static_cast<jsize>(frameCopy.size()));
  if (resultArray == nullptr) {
    return nullptr;
  }
  jniEnvironment->SetByteArrayRegion(
      resultArray,
      0,
      static_cast<jsize>(frameCopy.size()),
      reinterpret_cast<const jbyte*>(frameCopy.data()));
  return resultArray;
}
