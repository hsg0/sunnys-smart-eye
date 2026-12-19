/*
FILE: PluggedDeviceModule.kt
LOCATION: EXPO/sunnys/android/app/src/main/java/com/anonymous/sunnys/PluggedDeviceModule.kt
WHY: JavaScript cannot see or control the USB cameras, USB microphones, and external speakers plugged into the phone.
WHAT: Lists only plugged-in devices, turns them on, captures live USB camera frames, measures and records external microphone audio, and speaks or plays tones through external speakers.
HOW: UsbManager opens UVC cameras and calls our C++ JNI helper captureUvcIsochronousFrame to read video frames. Each camera overwrites one JPEG file at one stable address, so the image loader reuses one texture instead of piling up thousands. A frame is checked with its JPEG start and end markers, not decoded twice. AudioRecord and AudioTrack use setPreferredDevice so audio only comes from plugged-in microphones and only plays through plugged-in speakers. TextToSpeech synthesizes speech to a WAV file and routes it to the chosen speaker.
WHEN: Runs when the audioVideo screen or the private screen searches, turns on devices, captures camera frames, listens to microphones, or speaks through speakers.
WHERE: Registered by PluggedDevicePackage.kt and called from src/app/entry/audioVideo.jsx and src/app/entry/private/index.jsx.
*/
package com.anonymous.sunnys

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.WritableArray
import com.facebook.react.bridge.WritableMap
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class PluggedDeviceModule(reactContext: ReactApplicationContext) :
  ReactContextBaseJavaModule(reactContext) {

  private data class UvcFrameOption(
    val formatIndex: Int,
    val frameIndex: Int,
    val width: Int,
    val height: Int,
    val defaultInterval: Int,
    val isMjpeg: Boolean,
    val supportedIntervals: List<Int> = emptyList(),
  )

  private data class UvcAltEndpoint(
    val alternateSetting: Int,
    val endpointAddress: Int,
    val packetSize: Int,
    val isIsochronous: Boolean,
  )

  private data class UvcStreamConfig(
    val controlInterfaceNumber: Int,
    val streamingInterfaceNumber: Int,
    val frameOption: UvcFrameOption,
    val allFrameOptions: List<UvcFrameOption>,
    val altEndpoints: List<UvcAltEndpoint>,
  )

  private data class UsbAudioEndpointConfig(
    val streamingInterfaceNumber: Int,
    val alternateSetting: Int,
    val endpointAddress: Int,
    val sampleRate: Int,
    val channelCount: Int,
    val maxPacketSize: Int,
  )

  private val usbPermissionAction = "com.anonymous.sunnys.USB_PERMISSION"
  private val cameraLocks = mutableMapOf<String, Any>()
  private val negotiatedFramesByDevice = mutableMapOf<String, UvcFrameOption>()
  private val committedFramesPerSecondByDevice = mutableMapOf<String, Int>()
  private val frameNumberByDevice = mutableMapOf<String, Int>()
  private val micMonitorLock = Any()
  private var monitoringRecorder: AudioRecord? = null
  private var monitoringDeviceId: String = ""
  private var permissionPromise: Promise? = null
  private val openUsbConnections = mutableMapOf<String, UsbDeviceConnection>()
  private var textToSpeechEngine: TextToSpeech? = null
  @Volatile private var textToSpeechReady = false

  private external fun reattachUsbAudioDrivers(usbFileDescriptor: Int, interfaceCount: Int)

  private external fun playUsbAudioIsochronousOut(
    usbFileDescriptor: Int,
    streamingInterfaceNumber: Int,
    alternateSetting: Int,
    endpointAddress: Int,
    sampleRate: Int,
    channelCount: Int,
    maxPacketSize: Int,
    pcmBytesArray: ByteArray,
  ): Boolean

  private external fun captureUsbAudioIsochronousIn(
    usbFileDescriptor: Int,
    streamingInterfaceNumber: Int,
    alternateSetting: Int,
    endpointAddress: Int,
    sampleRate: Int,
    maxPacketSize: Int,
    durationMilliseconds: Int,
  ): ByteArray?

  private external fun isUvcStreamRunning(usbFileDescriptor: Int): Boolean

  private external fun stopUvcIsochronousStream(usbFileDescriptor: Int)

  private external fun captureUvcIsochronousFrame(
    usbFileDescriptor: Int,
    streamingInterfaceNumber: Int,
    alternateSettingsArray: IntArray,
    packetSizesArray: IntArray,
    endpointAddress: Int,
    expectedFrameBytes: Int,
    isMjpegStream: Boolean,
    diagnosticsArray: IntArray,
  ): ByteArray?

  private val usbPermissionReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (intent.action != usbPermissionAction) {
        return
      }
      val usbDevice = readUsbDevice(intent)
      val permissionGranted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
      val waitingPromise = permissionPromise
      permissionPromise = null
      if (waitingPromise == null || usbDevice == null) {
        return
      }
      if (!permissionGranted) {
        waitingPromise.resolve(turnOnResult(false, "USB permission was not allowed."))
        return
      }
      Thread {
        waitingPromise.resolve(openAndStart(usbDevice))
      }.start()
    }
  }

  init {
    val permissionFilter = IntentFilter(usbPermissionAction)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      reactContext.registerReceiver(
        usbPermissionReceiver,
        permissionFilter,
        Context.RECEIVER_NOT_EXPORTED,
      )
    } else {
      reactContext.registerReceiver(usbPermissionReceiver, permissionFilter)
    }

    textToSpeechEngine = TextToSpeech(reactContext.applicationContext) { initStatus ->
      if (initStatus == TextToSpeech.SUCCESS) {
        textToSpeechEngine?.language = Locale.US
        textToSpeechEngine?.setSpeechRate(0.92f)
        textToSpeechReady = true
      }
    }
  }

  override fun getName(): String = "PluggedDeviceModule"

  @ReactMethod
  fun search(promise: Promise) {
    try {
      val devices = Arguments.createArray()
      val context = reactApplicationContext
      val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
      val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      val usbDevices = usbManager?.deviceList?.values?.sortedBy { it.deviceName }.orEmpty()
      val pluggedAudioDevices = audioManager
        ?.getDevices(AudioManager.GET_DEVICES_ALL)
        ?.filter { isExternalAudioDevice(it.type) }
        .orEmpty()
      val matchedAudioIds = mutableSetOf<Int>()
      val nameTotals = usbDevices.groupingBy { usbProductName(it) }.eachCount()
      val nameSeen = mutableMapOf<String, Int>()

      for (usbDevice in usbDevices) {
        val baseName = usbProductName(usbDevice)
        val displayName = numberedName(baseName, nameTotals[baseName] ?: 1, nameSeen)
        val matchedAudio = pluggedAudioDevices.filter { audioMatchesUsb(it, usbDevice) }
        matchedAudio.forEach { matchedAudioIds.add(it.id) }
        addDevice(
          devices,
          usbDevice.deviceName,
          deviceKind(usbDevice),
          displayName,
          deviceDetail(usbDevice),
          hasVideo(usbDevice),
          hasAudioIn(usbDevice),
          hasAudioOut(usbDevice),
        )
      }

      for (audioDevice in pluggedAudioDevices) {
        if (matchedAudioIds.contains(audioDevice.id)) {
          continue
        }
        val name = externalAudioDisplayName(audioDevice)
        val hasMic = audioDevice.isSource
        val hasSpeaker = audioDevice.isSink
        val kind = when {
          hasSpeaker && !hasMic -> "speaker"
          hasMic && !hasSpeaker -> "microphone"
          else -> "speaker"
        }
        val detail = when {
          hasSpeaker && hasMic -> "Speaker and microphone"
          hasSpeaker -> "Speaker"
          else -> "Microphone"
        }
        addDevice(
          devices,
          "audio:${audioDevice.id}",
          kind,
          name,
          detail,
          false,
          hasMic,
          hasSpeaker,
        )
      }

      promise.resolve(devices)
    } catch (searchError: Exception) {
      promise.reject("PLUGGED_DEVICE_SEARCH_FAILED", searchError.message, searchError)
    }
  }

  @ReactMethod
  fun turnOn(deviceId: String, promise: Promise) {
    Thread {
      try {
        if (deviceId.startsWith("audio:")) {
          promise.resolve(turnOnAudioOnly(deviceId.removePrefix("audio:")))
          return@Thread
        }
        val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
        val usbDevice = usbManager?.deviceList?.values?.firstOrNull { it.deviceName == deviceId }
        if (usbManager == null || usbDevice == null) {
          promise.resolve(turnOnResult(false, "That device is no longer plugged in."))
          return@Thread
        }
        if (!usbManager.hasPermission(usbDevice)) {
          requestUsbPermission(usbManager, usbDevice, promise)
          return@Thread
        }
        promise.resolve(openAndStart(usbDevice))
      } catch (turnOnError: Exception) {
        promise.reject("PLUGGED_DEVICE_TURN_ON_FAILED", turnOnError.message, turnOnError)
      }
    }.start()
  }

  @ReactMethod
  fun captureCameraFrame(deviceId: String, targetFramesPerSecond: Int, promise: Promise) {
    Thread {
      try {
        val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
        val usbDevice = usbManager?.deviceList?.values?.firstOrNull { it.deviceName == deviceId }
        if (usbManager == null || usbDevice == null) {
          promise.resolve(frameErrorResult("That USB camera is not plugged in."))
          return@Thread
        }
        if (!usbManager.hasPermission(usbDevice)) {
          promise.resolve(
            frameErrorResult("Turn on ${usbProductName(usbDevice)} first to allow USB access."),
          )
          return@Thread
        }

        val deviceLock = synchronized(cameraLocks) {
          cameraLocks.getOrPut(deviceId) { Any() }
        }

        synchronized(deviceLock) {
          val connection = getOrOpenUsbConnection(usbManager, usbDevice)
            ?: run {
              promise.resolve(frameErrorResult("The phone could not open this USB camera."))
              return@Thread
            }
          val streamConfig = parseUvcStreamConfig(connection.rawDescriptors)
            ?: run {
              promise.resolve(frameErrorResult("No UVC video stream was found on this USB camera."))
              return@Thread
            }

          val safeFramesPerSecond = targetFramesPerSecond.coerceIn(1, 30)
          val alreadyStreaming = isUvcStreamRunning(connection.fileDescriptor)
          val committedFramesPerSecond = committedFramesPerSecondByDevice[deviceId]
          val rateAlreadyCommitted =
            alreadyStreaming &&
              committedFramesPerSecond == safeFramesPerSecond &&
              negotiatedFramesByDevice.containsKey(deviceId)
          val negotiatedFrame = if (rateAlreadyCommitted) {
            negotiatedFramesByDevice.getValue(deviceId)
          } else {
            if (alreadyStreaming) {
              stopUvcIsochronousStream(connection.fileDescriptor)
              negotiatedFramesByDevice.remove(deviceId)
            }
            val claimError = claimUvcInterfaces(usbDevice, connection, streamConfig)
            if (claimError != null) {
              promise.resolve(frameErrorResult(claimError))
              return@Thread
            }
            val negotiated = negotiateUvcProbeCommit(connection, streamConfig, safeFramesPerSecond)
              ?: run {
                promise.resolve(
                  frameErrorResult(
                    "UVC Probe/Commit was rejected by ${usbProductName(usbDevice)}.",
                  ),
                )
                return@Thread
              }
            negotiatedFramesByDevice[deviceId] = negotiated
            committedFramesPerSecondByDevice[deviceId] = safeFramesPerSecond
            negotiated
          }

          val diagnostics = IntArray(5)
          val rawFrameBytes =
            readUvcFrameBytes(usbDevice, connection, streamConfig, negotiatedFrame, diagnostics)
          if (rawFrameBytes == null || rawFrameBytes.isEmpty()) {
            val diagSummary =
              "alt=${diagnostics[0]} pkt=${diagnostics[1]} urbs=${diagnostics[2]} dataPkts=${diagnostics[3]} bytes=${diagnostics[4]}"
            promise.resolve(
              frameErrorResult(
                "${usbProductName(usbDevice)} (${negotiatedFrame.width}x${negotiatedFrame.height} ${if (negotiatedFrame.isMjpeg) "MJPEG" else "YUY2"}) warming up [$diagSummary]",
              ),
            )
            return@Thread
          }

          val jpegBytes = extractOrConvertToJpeg(
            rawFrameBytes,
            negotiatedFrame.width,
            negotiatedFrame.height,
          )

          if (jpegBytes == null || jpegBytes.size < 128) {
            promise.resolve(frameErrorResult("Camera frame was incomplete, trying again..."))
            return@Thread
          }

          val frameNumber = (frameNumberByDevice[deviceId] ?: 0) + 1
          frameNumberByDevice[deviceId] = frameNumber

          // Hand the raw JPEG to the screen. The native LiveCameraView decodes
          // it into one reusable bitmap and draws it in place, so there is no
          // file cache, no image-loader texture churn, and no blank between frames.
          val base64Jpeg = android.util.Base64.encodeToString(jpegBytes, android.util.Base64.NO_WRAP)

          val result = Arguments.createMap()
          result.putBoolean("ok", true)
          result.putString("frameJpeg", base64Jpeg)
          result.putInt("frameNumber", frameNumber)
          result.putInt("width", negotiatedFrame.width)
          result.putInt("height", negotiatedFrame.height)
          result.putString("format", if (negotiatedFrame.isMjpeg) "MJPEG" else "YUY2")
          result.putInt("byteLength", jpegBytes.size)
          result.putString(
            "message",
            "Live ${negotiatedFrame.width}x${negotiatedFrame.height} frame $frameNumber pkt=${diagnostics[1]} (${if (negotiatedFrame.isMjpeg) "MJPEG" else "YUY2"})",
          )
          promise.resolve(result)
        }
      } catch (captureError: Exception) {
        promise.resolve(frameErrorResult("Camera capture error: ${captureError.message}"))
      }
    }.start()
  }

  @ReactMethod
  fun sampleMicrophone(deviceId: String, durationMilliseconds: Int, promise: Promise) {
    Thread {
      try {
        val microphoneAllowed = reactApplicationContext.checkSelfPermission(
          android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!microphoneAllowed) {
          promise.resolve(microphoneErrorResult("Microphone permission is not allowed."))
          return@Thread
        }

        val targetMic = resolveExternalAudioDevice(deviceId, wantSink = false)
        if (targetMic == null) {
          val directUsbSample = sampleUsbMicrophoneDirectly(deviceId, durationMilliseconds)
          if (directUsbSample != null) {
            promise.resolve(directUsbSample)
            return@Thread
          }
          promise.resolve(
            microphoneErrorResult(
              "Turn on USB permission for this microphone first.",
            ),
          )
          return@Thread
        }

        synchronized(micMonitorLock) {
          val sampleRate = 16000
          val safeDurationMs = durationMilliseconds.coerceIn(150, 1000)
          val totalSamples = (sampleRate * safeDurationMs) / 1000
          val minBufferBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
          )

          var recorder = monitoringRecorder
          if (recorder == null || monitoringDeviceId != deviceId || recorder.state != AudioRecord.STATE_INITIALIZED) {
            try {
              recorder?.stop()
            } catch (_: Exception) {
            }
            recorder?.release()
            recorder = AudioRecord.Builder()
              .setAudioSource(MediaRecorder.AudioSource.MIC)
              .setAudioFormat(
                AudioFormat.Builder()
                  .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                  .setSampleRate(sampleRate)
                  .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                  .build(),
              )
              .setBufferSizeInBytes(maxOf(minBufferBytes * 2, totalSamples * 2))
              .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
              recorder.release()
              monitoringRecorder = null
              monitoringDeviceId = ""
              promise.resolve(microphoneErrorResult("The plugged-in microphone is busy."))
              return@Thread
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
              recorder.setPreferredDevice(targetMic)
            }
            recorder.startRecording()
            monitoringRecorder = recorder
            monitoringDeviceId = deviceId
          }

          val pcmBuffer = ShortArray(totalSamples)
          var samplesRead = 0
          while (samplesRead < totalSamples) {
            val readCount = recorder.read(pcmBuffer, samplesRead, totalSamples - samplesRead)
            if (readCount <= 0) {
              break
            }
            samplesRead += readCount
          }
          val routedMic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            recorder.routedDevice
          } else {
            targetMic
          }

          if (routedMic != null && routedMic.id != targetMic.id && !deviceId.startsWith("audio:")) {
            val directUsbSample = sampleUsbMicrophoneDirectly(deviceId, safeDurationMs)
            if (directUsbSample != null) {
              promise.resolve(directUsbSample)
              return@Thread
            }
          }

          var peakAmplitude = 0
          var sumSquares = 0.0
          for (sampleIndex in 0 until samplesRead) {
            val sampleAbs = abs(pcmBuffer[sampleIndex].toInt())
            if (sampleAbs > peakAmplitude) {
              peakAmplitude = sampleAbs
            }
            sumSquares += sampleAbs.toDouble() * sampleAbs.toDouble()
          }
          val rmsAmplitude = if (samplesRead > 0) sqrt(sumSquares / samplesRead) else 0.0
          val levelPercent = min(100, ((rmsAmplitude / 2200.0) * 100.0).roundToInt())
          val soundDescription = when {
            levelPercent >= 65 -> "Loud sound or close voice heard"
            levelPercent >= 25 -> "Clear voice or sound heard"
            levelPercent >= 8 -> "Soft background sound heard"
            else -> "Quiet — speak near the plugged-in mic"
          }

          val routedName =
            routedMic?.productName?.toString()?.trim().takeUnless { it.isNullOrEmpty() }
              ?: externalAudioDisplayName(targetMic)
          val selectedName = externalAudioDisplayName(targetMic)
          val micStatusName = if (routedMic != null && routedMic.id != targetMic.id) {
            "$routedName (Android routed away from $selectedName)"
          } else {
            routedName
          }

          val result = Arguments.createMap()
          result.putBoolean("ok", true)
          result.putInt("levelPercent", levelPercent)
          result.putInt("peakAmplitude", peakAmplitude)
          result.putString("soundDescription", soundDescription)
          result.putString("microphoneName", micStatusName)
          promise.resolve(result)
        }
      } catch (micError: Exception) {
        promise.resolve(microphoneErrorResult("Microphone read failed: ${micError.message}"))
      }
    }.start()
  }

  @ReactMethod
  fun recordAndPlayBack(
    microphoneDeviceId: String,
    speakerDeviceId: String,
    durationMilliseconds: Int,
    promise: Promise,
  ) {
    Thread {
      try {
        val microphoneAllowed = reactApplicationContext.checkSelfPermission(
          android.Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!microphoneAllowed) {
          promise.resolve(turnOnResult(false, "Microphone permission is not allowed."))
          return@Thread
        }

        synchronized(micMonitorLock) {
          try {
            monitoringRecorder?.stop()
          } catch (_: Exception) {
          }
          monitoringRecorder?.release()
          monitoringRecorder = null
          monitoringDeviceId = ""
        }

        val safeDurationMs = durationMilliseconds.coerceIn(1000, 5000)
        val targetMic = resolveExternalAudioDevice(microphoneDeviceId, wantSink = false)
        val recordedResult = if (targetMic != null) {
          recordFromAudioRecord(targetMic, safeDurationMs)
        } else {
          null
        } ?: recordFromUsbAudioDirectly(microphoneDeviceId, safeDurationMs)
          ?: run {
            promise.resolve(turnOnResult(false, "Could not read audio from the plugged-in microphone."))
            return@Thread
          }

        val (pcmBytes, sampleRate, peakAmplitude, micLabel) = recordedResult
        val speakerLabel = playPcmOnSpeakerTarget(
          speakerDeviceId,
          pcmBytes,
          sampleRate,
          1,
        ) ?: run {
          promise.resolve(turnOnResult(false, "Could not play audio to the plugged-in speaker."))
          return@Thread
        }

        val levelPercent = min(100, ((peakAmplitude / 12000.0) * 100.0).roundToInt())
        val result = Arguments.createMap()
        result.putBoolean("turnedOn", true)
        result.putInt("levelPercent", levelPercent)
        result.putString(
          "message",
          "Recorded ${safeDurationMs / 1000}s from $micLabel (peak $levelPercent%) and played it on $speakerLabel.",
        )
        promise.resolve(result)
      } catch (recordError: Exception) {
        promise.resolve(
          turnOnResult(false, "Recording and playback failed: ${recordError.message}"),
        )
      }
    }.start()
  }

  @ReactMethod
  fun speakThroughSpeaker(speakerDeviceId: String, speechText: String, promise: Promise) {
    Thread {
      try {
        val cleanText = speechText.trim()
        if (cleanText.isEmpty()) {
          promise.resolve(turnOnResult(false, "Type or choose a message for the speaker to say."))
          return@Thread
        }

        val engine = textToSpeechEngine
        if (engine == null || !textToSpeechReady) {
          val toneBytes = generateSineWavePcm(44100, 350, 523.25)
          val playedOn = playPcmOnSpeakerTarget(speakerDeviceId, toneBytes, 44100, 1)
            ?: run {
              promise.resolve(turnOnResult(false, "No plugged-in speaker was found."))
              return@Thread
            }
          promise.resolve(
            turnOnResult(true, "Speech engine is warming up; played tone on $playedOn."),
          )
          return@Thread
        }

        val wavFile = File(reactApplicationContext.cacheDir, "sunnys_speaker_tts.wav")
        if (wavFile.exists()) {
          wavFile.delete()
        }
        val synthesisLatch = CountDownLatch(1)
        val utteranceId = "sunnys_${System.currentTimeMillis()}"
        engine.setOnUtteranceProgressListener(
          object : UtteranceProgressListener() {
            override fun onStart(activeUtteranceId: String?) {}
            override fun onDone(completedUtteranceId: String?) {
              synthesisLatch.countDown()
            }
            @Deprecated("Deprecated in Java")
            override fun onError(failedUtteranceId: String?) {
              synthesisLatch.countDown()
            }
            override fun onError(failedUtteranceId: String?, errorCode: Int) {
              synthesisLatch.countDown()
            }
          },
        )

        val synthesisStatus = engine.synthesizeToFile(cleanText, Bundle(), wavFile, utteranceId)
        if (synthesisStatus != TextToSpeech.SUCCESS) {
          promise.resolve(turnOnResult(false, "Could not synthesize speech for the speaker."))
          return@Thread
        }

        synthesisLatch.await(8, TimeUnit.SECONDS)
        if (!wavFile.exists() || wavFile.length() <= 44L) {
          promise.resolve(turnOnResult(false, "Speech audio file was empty."))
          return@Thread
        }

        val wavBytes = wavFile.readBytes()
        val sampleRate = readWavSampleRate(wavBytes)
        val channelCount = readWavChannelCount(wavBytes)
        val pcmStartOffset = findWavDataOffset(wavBytes)
        val pcmBytes = wavBytes.copyOfRange(pcmStartOffset, wavBytes.size)

        val speakerNames = playPcmOnSpeakerTarget(
          speakerDeviceId,
          pcmBytes,
          sampleRate,
          channelCount,
        ) ?: run {
          promise.resolve(turnOnResult(false, "No plugged-in speaker was found."))
          return@Thread
        }

        promise.resolve(
          turnOnResult(true, "Spoke \"$cleanText\" through $speakerNames."),
        )
      } catch (speechError: Exception) {
        promise.resolve(
          turnOnResult(false, "Speaker speech failed: ${speechError.message}"),
        )
      }
    }.start()
  }

  @ReactMethod
  fun playSpeakerToneById(speakerDeviceId: String, promise: Promise) {
    Thread {
      try {
        val toneBytes = generateSineWavePcm(44100, 400, 523.25)
        val speakerNames = playPcmOnSpeakerTarget(speakerDeviceId, toneBytes, 44100, 1)
          ?: run {
            promise.resolve(turnOnResult(false, "No plugged-in speaker was found."))
            return@Thread
          }
        promise.resolve(turnOnResult(true, "Played test tone on $speakerNames."))
      } catch (toneError: Exception) {
        promise.resolve(turnOnResult(false, "Speaker tone failed: ${toneError.message}"))
      }
    }.start()
  }

  private fun requestUsbPermission(usbManager: UsbManager, usbDevice: UsbDevice, promise: Promise) {
    permissionPromise?.resolve(turnOnResult(false, "Another USB permission request is already open."))
    permissionPromise = promise
    // Android 14 requires a mutable PendingIntent to use an explicit Intent with our package name.
    val explicitPermissionIntent = Intent(usbPermissionAction).apply {
      setPackage(reactApplicationContext.packageName)
    }
    val permissionFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
    } else {
      PendingIntent.FLAG_UPDATE_CURRENT
    }
    val permissionIntent = PendingIntent.getBroadcast(
      reactApplicationContext,
      usbDevice.deviceId,
      explicitPermissionIntent,
      permissionFlags,
    )
    usbManager.requestPermission(usbDevice, permissionIntent)
  }

  private fun openAndStart(usbDevice: UsbDevice): WritableMap {
    val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as UsbManager
    val connection = getOrOpenUsbConnection(usbManager, usbDevice)
      ?: return turnOnResult(false, "The phone could not open this device.")

    // Keep Android's USB audio driver attached so AudioTrack and AudioRecord can use the speaker and mic.
    for (interfaceIndex in 0 until usbDevice.interfaceCount) {
      val usbInterface = usbDevice.getInterface(interfaceIndex)
      if (usbInterface.interfaceClass != UsbConstants.USB_CLASS_AUDIO) {
        connection.claimInterface(usbInterface, false)
      }
    }

    val kind = deviceKind(usbDevice)
    if (kind == "speaker") {
      reattachUsbAudioDrivers(connection.fileDescriptor, usbDevice.interfaceCount)
      val toneBytes = generateSineWavePcm(44100, 350, 523.25)
      playPcmOnSpeakerTarget(usbDevice.deviceName, toneBytes, 44100, 1)
      return turnOnResult(true, "Speaker and microphone are on.")
    }
    if (kind == "camera") {
      return turnOnResult(true, "Camera and microphone are on.")
    }
    if (kind == "microphone") {
      reattachUsbAudioDrivers(connection.fileDescriptor, usbDevice.interfaceCount)
      return turnOnResult(true, "Microphone is on.")
    }
    return turnOnResult(true, "Device is on.")
  }

  private fun getOrOpenUsbConnection(
    usbManager: UsbManager,
    usbDevice: UsbDevice,
  ): UsbDeviceConnection? {
    val existing = openUsbConnections[usbDevice.deviceName]
    if (existing != null && existing.fileDescriptor >= 0) {
      return existing
    }
    val opened = usbManager.openDevice(usbDevice) ?: return null
    openUsbConnections[usbDevice.deviceName] = opened
    return opened
  }

  private fun parseUvcStreamConfig(rawDescriptors: ByteArray?): UvcStreamConfig? {
    if (rawDescriptors == null || rawDescriptors.size < 18) {
      return null
    }
    var controlInterfaceNumber = 0
    var streamingInterfaceNumber = -1
    var currentInterfaceNumber = -1
    var currentAltSetting = 0
    var currentInterfaceClass = -1
    var currentInterfaceSubClass = -1
    var currentFormatIndex = 1
    var currentFormatIsMjpeg = true
    val frameOptions = mutableListOf<UvcFrameOption>()
    val altEndpoints = mutableListOf<UvcAltEndpoint>()

    var offset = 0
    while (offset + 2 <= rawDescriptors.size) {
      val length = rawDescriptors[offset].toInt() and 0xFF
      if (length <= 0 || offset + length > rawDescriptors.size) {
        break
      }
      val descriptorType = rawDescriptors[offset + 1].toInt() and 0xFF

      if (descriptorType == 0x04 && length >= 9) {
        currentInterfaceNumber = rawDescriptors[offset + 2].toInt() and 0xFF
        currentAltSetting = rawDescriptors[offset + 3].toInt() and 0xFF
        currentInterfaceClass = rawDescriptors[offset + 5].toInt() and 0xFF
        currentInterfaceSubClass = rawDescriptors[offset + 6].toInt() and 0xFF
        if (currentInterfaceClass == UsbConstants.USB_CLASS_VIDEO && currentInterfaceSubClass == 0x01) {
          controlInterfaceNumber = currentInterfaceNumber
        } else if (
          currentInterfaceClass == UsbConstants.USB_CLASS_VIDEO &&
          currentInterfaceSubClass == 0x02 &&
          streamingInterfaceNumber == -1
        ) {
          streamingInterfaceNumber = currentInterfaceNumber
        }
      } else if (
        descriptorType == 0x24 &&
        currentInterfaceClass == UsbConstants.USB_CLASS_VIDEO &&
        currentInterfaceSubClass == 0x02 &&
        length >= 4
      ) {
        val descriptorSubtype = rawDescriptors[offset + 2].toInt() and 0xFF
        if (descriptorSubtype == 0x06) {
          currentFormatIndex = rawDescriptors[offset + 3].toInt() and 0xFF
          currentFormatIsMjpeg = true
        } else if (descriptorSubtype == 0x04) {
          currentFormatIndex = rawDescriptors[offset + 3].toInt() and 0xFF
          currentFormatIsMjpeg = false
        } else if ((descriptorSubtype == 0x07 || descriptorSubtype == 0x05) && length >= 25) {
          val frameIndex = rawDescriptors[offset + 3].toInt() and 0xFF
          val width = readUnsigned16(rawDescriptors, offset + 5)
          val height = readUnsigned16(rawDescriptors, offset + 7)
          val supportedIntervals = readSupportedUvcFrameIntervals(rawDescriptors, offset, length)
          val defaultInterval = supportedIntervals.maxOrNull() ?: 666666
          if (width in 120..1920 && height in 90..1080) {
            frameOptions.add(
              UvcFrameOption(
                formatIndex = currentFormatIndex,
                frameIndex = frameIndex,
                width = width,
                height = height,
                defaultInterval = defaultInterval,
                isMjpeg = descriptorSubtype == 0x07 || currentFormatIsMjpeg,
                supportedIntervals = supportedIntervals,
              ),
            )
          }
        }
      } else if (
        descriptorType == 0x05 &&
        currentInterfaceClass == UsbConstants.USB_CLASS_VIDEO &&
        currentInterfaceSubClass == 0x02 &&
        currentInterfaceNumber == streamingInterfaceNumber &&
        length >= 7
      ) {
        val endpointAddress = rawDescriptors[offset + 2].toInt() and 0xFF
        val attributes = rawDescriptors[offset + 3].toInt() and 0x03
        val rawMaxPacket = readUnsigned16(rawDescriptors, offset + 4)
        val packetSize = (rawMaxPacket and 0x07FF) * (((rawMaxPacket shr 11) and 0x03) + 1)
        if ((endpointAddress and 0x80) != 0 && packetSize > 0) {
          altEndpoints.add(
            UvcAltEndpoint(
              alternateSetting = currentAltSetting,
              endpointAddress = endpointAddress,
              packetSize = packetSize,
              isIsochronous = attributes == 0x01,
            ),
          )
        }
      }

      offset += length
    }

    if (streamingInterfaceNumber == -1 || altEndpoints.isEmpty()) {
      return null
    }

    val chosenFrame = chooseBestUvcFrameOption(frameOptions)
    return UvcStreamConfig(
      controlInterfaceNumber = controlInterfaceNumber,
      streamingInterfaceNumber = streamingInterfaceNumber,
      frameOption = chosenFrame,
      allFrameOptions = frameOptions,
      altEndpoints = altEndpoints,
    )
  }

  private fun readSupportedUvcFrameIntervals(
    rawDescriptors: ByteArray,
    descriptorOffset: Int,
    descriptorLength: Int,
  ): List<Int> {
    val intervals = mutableListOf<Int>()
    val defaultInterval = readUnsigned32(rawDescriptors, descriptorOffset + 21).let {
      if (it in 100000..5000000) it else 666666
    }
    intervals.add(defaultInterval)
    if (descriptorLength < 30) {
      return intervals
    }
    val intervalType = rawDescriptors[descriptorOffset + 25].toInt() and 0xFF
    if (intervalType == 0 && descriptorLength >= 34) {
      val minimumInterval = readUnsigned32(rawDescriptors, descriptorOffset + 26)
      val maximumInterval = readUnsigned32(rawDescriptors, descriptorOffset + 30)
      if (minimumInterval in 100000..5000000) {
        intervals.add(minimumInterval)
      }
      if (maximumInterval in 200000..5000000) {
        intervals.add(maximumInterval)
      }
      return intervals.distinct()
    }
    for (intervalIndex in 0 until intervalType) {
      val position = descriptorOffset + 26 + intervalIndex * 4
      if (position + 4 <= descriptorOffset + descriptorLength) {
        val candidateInterval = readUnsigned32(rawDescriptors, position)
        if (candidateInterval in 200000..5000000) {
          intervals.add(candidateInterval)
        }
      }
    }
    return intervals.distinct()
  }

  private fun intervalForTargetFramesPerSecond(option: UvcFrameOption, framesPerSecond: Int): Int {
    val targetInterval = 10_000_000 / framesPerSecond.coerceIn(1, 30)
    val choices = option.supportedIntervals.filter { it in 100000..5000000 }
    if (choices.isEmpty()) {
      return if (framesPerSecond >= 10) 666666 else option.defaultInterval
    }
    val notFasterThanTarget = choices.filter { it >= targetInterval }
    if (notFasterThanTarget.isNotEmpty()) {
      return notFasterThanTarget.min()
    }
    return choices.max()
  }

  private fun chooseBestUvcFrameOption(options: List<UvcFrameOption>): UvcFrameOption {
    val mjpegOptions = options.filter { it.isMjpeg }
    val pool = mjpegOptions.ifEmpty { options }
    if (pool.isEmpty()) {
      return UvcFrameOption(
        formatIndex = 1,
        frameIndex = 1,
        width = 640,
        height = 480,
        defaultInterval = 666666,
        isMjpeg = true,
      )
    }
    return pool.minByOrNull { option ->
      // 640x360 leaves USB bandwidth for audio going to the speakers
      // over the same wire at the same time.
      val targetPixels = 640 * 360
      abs(option.width * option.height - targetPixels)
    } ?: pool.first()
  }

  private fun claimUvcInterfaces(
    usbDevice: UsbDevice,
    connection: UsbDeviceConnection,
    streamConfig: UvcStreamConfig,
  ): String? {
    var claimedControl = false
    var claimedStreaming = false
    for (interfaceIndex in 0 until usbDevice.interfaceCount) {
      val usbInterface = usbDevice.getInterface(interfaceIndex)
      if (usbInterface.id == streamConfig.controlInterfaceNumber && usbInterface.alternateSetting == 0) {
        if (connection.claimInterface(usbInterface, true)) {
          claimedControl = true
        }
      } else if (
        usbInterface.id == streamConfig.streamingInterfaceNumber &&
        usbInterface.alternateSetting == 0
      ) {
        if (connection.claimInterface(usbInterface, true)) {
          claimedStreaming = true
          try {
            connection.setInterface(usbInterface)
          } catch (_: Exception) {
          }
        }
      }
    }
    if (!claimedStreaming) {
      return "Could not claim USB video streaming interface ${streamConfig.streamingInterfaceNumber} on ${usbProductName(usbDevice)}."
    }
    if (!claimedControl) {
      return "Could not claim USB video control interface ${streamConfig.controlInterfaceNumber} on ${usbProductName(usbDevice)}."
    }
    return null
  }

  private fun negotiateUvcProbeCommit(
    connection: UsbDeviceConnection,
    streamConfig: UvcStreamConfig,
    targetFramesPerSecond: Int,
  ): UvcFrameOption? {
    val candidateOptions = listOf(streamConfig.frameOption) +
      streamConfig.allFrameOptions.filter { it != streamConfig.frameOption }

    for (candidate in candidateOptions) {
      val probeBuffer = ByteArray(34)
      val getDefLength = connection.controlTransfer(
        0xA1,
        0x87,
        0x0100,
        streamConfig.streamingInterfaceNumber,
        probeBuffer,
        34,
        500,
      )
      val getCurInitialLength = if (getDefLength >= 26) {
        getDefLength
      } else {
        connection.controlTransfer(
          0xA1,
          0x81,
          0x0100,
          streamConfig.streamingInterfaceNumber,
          probeBuffer,
          34,
          500,
        )
      }
      val probeLength = if (getCurInitialLength in 26..34) getCurInitialLength else 26

      probeBuffer[0] = 0x01
      probeBuffer[1] = 0x00
      probeBuffer[2] = candidate.formatIndex.toByte()
      probeBuffer[3] = candidate.frameIndex.toByte()
      writeUnsigned32(
        probeBuffer,
        4,
        intervalForTargetFramesPerSecond(candidate, targetFramesPerSecond),
      )

      val setProbeResult = connection.controlTransfer(
        0x21,
        0x01,
        0x0100,
        streamConfig.streamingInterfaceNumber,
        probeBuffer,
        probeLength,
        1000,
      )
      if (setProbeResult < 0) {
        continue
      }

      val negotiatedLength = connection.controlTransfer(
        0xA1,
        0x81,
        0x0100,
        streamConfig.streamingInterfaceNumber,
        probeBuffer,
        probeLength,
        1000,
      )
      if (negotiatedLength < 26) {
        continue
      }

      val commitResult = connection.controlTransfer(
        0x21,
        0x01,
        0x0200,
        streamConfig.streamingInterfaceNumber,
        probeBuffer,
        negotiatedLength,
        1000,
      )
      if (commitResult < 0) {
        continue
      }

      val negotiatedFormatIndex = probeBuffer[2].toInt() and 0xFF
      val negotiatedFrameIndex = probeBuffer[3].toInt() and 0xFF
      val matchedOption = streamConfig.allFrameOptions.firstOrNull {
        it.formatIndex == negotiatedFormatIndex && it.frameIndex == negotiatedFrameIndex
      }
      return matchedOption ?: candidate
    }
    return null
  }

  private fun readUvcFrameBytes(
    usbDevice: UsbDevice,
    connection: UsbDeviceConnection,
    streamConfig: UvcStreamConfig,
    frameOption: UvcFrameOption,
    diagnostics: IntArray,
  ): ByteArray? {
    val isoEndpoints = streamConfig.altEndpoints.filter { it.isIsochronous && it.alternateSetting > 0 }
    if (isoEndpoints.isNotEmpty()) {
      // Medium packets can finish a JPEG. The tiniest packets were leaving both
      // cameras on "warming up", and the largest packets froze camera 1.
      val sortedIso = isoEndpoints.sortedWith(
        compareBy<UvcAltEndpoint> {
          when {
            it.packetSize in 512..1024 -> 0
            it.packetSize in 1025..2048 -> 1
            else -> 2
          }
        }.thenBy { it.packetSize },
      )
      val altSettingsArray = sortedIso.map { it.alternateSetting }.toIntArray()
      val packetSizesArray = sortedIso.map { it.packetSize }.toIntArray()
      val endpointAddress = sortedIso.first().endpointAddress
      val expectedBytes = if (frameOption.isMjpeg) 0 else frameOption.width * frameOption.height * 2
      return captureUvcIsochronousFrame(
        connection.fileDescriptor,
        streamConfig.streamingInterfaceNumber,
        altSettingsArray,
        packetSizesArray,
        endpointAddress,
        expectedBytes,
        frameOption.isMjpeg,
        diagnostics,
      )
    }

    val bulkEndpoint = findBulkVideoEndpoint(usbDevice, streamConfig.streamingInterfaceNumber)
      ?: return null
    return captureUvcBulkFrame(connection, bulkEndpoint, frameOption)
  }

  private fun findBulkVideoEndpoint(usbDevice: UsbDevice, streamingInterfaceNumber: Int): UsbEndpoint? {
    for (interfaceIndex in 0 until usbDevice.interfaceCount) {
      val usbInterface: UsbInterface = usbDevice.getInterface(interfaceIndex)
      if (usbInterface.id != streamingInterfaceNumber) {
        continue
      }
      for (endpointIndex in 0 until usbInterface.endpointCount) {
        val endpoint = usbInterface.getEndpoint(endpointIndex)
        if (
          endpoint.direction == UsbConstants.USB_DIR_IN &&
          endpoint.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        ) {
          return endpoint
        }
      }
    }
    return null
  }

  private fun captureUvcBulkFrame(
    connection: UsbDeviceConnection,
    bulkEndpoint: UsbEndpoint,
    frameOption: UvcFrameOption,
  ): ByteArray? {
    val packetBuffer = ByteArray(maxOf(bulkEndpoint.maxPacketSize, 16384))
    val frameStream = ByteArrayOutputStream(128 * 1024)
    for (attempt in 0 until 40) {
      val bytesRead = connection.bulkTransfer(bulkEndpoint, packetBuffer, packetBuffer.size, 200)
      if (bytesRead <= 2) {
        continue
      }
      val headerLength = packetBuffer[0].toInt() and 0xFF
      val headerFlags = packetBuffer[1].toInt() and 0xFF
      if (headerLength in 2..12 && bytesRead > headerLength) {
        frameStream.write(packetBuffer, headerLength, bytesRead - headerLength)
      }
      if ((headerFlags and 0x02) != 0 && frameStream.size() > 512) {
        return frameStream.toByteArray()
      }
      if (!frameOption.isMjpeg && frameStream.size() >= frameOption.width * frameOption.height * 2) {
        return frameStream.toByteArray()
      }
    }
    return null
  }

  private fun extractOrConvertToJpeg(rawBytes: ByteArray, width: Int, height: Int): ByteArray? {
    var soiIndex = -1
    var eoiIndex = -1
    var index = 0
    while (index + 1 < rawBytes.size) {
      if (rawBytes[index] == 0xFF.toByte() && rawBytes[index + 1] == 0xD8.toByte()) {
        soiIndex = index
        break
      }
      index += 1
    }
    if (soiIndex >= 0) {
      var tail = rawBytes.size - 2
      while (tail > soiIndex + 2) {
        if (rawBytes[tail] == 0xFF.toByte() && rawBytes[tail + 1] == 0xD9.toByte()) {
          eoiIndex = tail + 2
          break
        }
        tail -= 1
      }
      if (eoiIndex > soiIndex + 256) {
        // The JPEG has a start marker (FF D8) and an end marker (FF D9).
        // That is enough to know it is complete. Decoding it here would use
        // memory a second time before the screen decodes it again to draw.
        return rawBytes.copyOfRange(soiIndex, eoiIndex)
      }
    }
    return convertYuy2ToJpeg(rawBytes, width, height)
  }

  private fun convertYuy2ToJpeg(yuy2Bytes: ByteArray, width: Int, height: Int): ByteArray? {
    val expectedSize = width * height * 2
    if (yuy2Bytes.size < expectedSize) {
      return null
    }
    val safeInput = if (yuy2Bytes.size == expectedSize) {
      yuy2Bytes
    } else {
      yuy2Bytes.copyOfRange(0, expectedSize)
    }
    val outputStream = ByteArrayOutputStream()
    val yuvImage = YuvImage(safeInput, ImageFormat.YUY2, width, height, null)
    yuvImage.compressToJpeg(Rect(0, 0, width, height), 82, outputStream)
    return outputStream.toByteArray()
  }

  private data class RecordedMicAudio(
    val pcmBytes: ByteArray,
    val sampleRate: Int,
    val peakAmplitude: Int,
    val micLabel: String,
  )

  private fun generateSineWavePcm(
    sampleRate: Int,
    durationMilliseconds: Int,
    frequencyHz: Double,
  ): ByteArray {
    val sampleCount = (sampleRate * durationMilliseconds) / 1000
    val samples = ByteArray(sampleCount * 2)
    var byteIndex = 0
    for (sampleIndex in 0 until sampleCount) {
      val wave = sin(2.0 * PI * frequencyHz * sampleIndex / sampleRate)
      val sampleValue = (wave * 11000).toInt().toShort()
      samples[byteIndex] = (sampleValue.toInt() and 0xFF).toByte()
      samples[byteIndex + 1] = ((sampleValue.toInt() shr 8) and 0xFF).toByte()
      byteIndex += 2
    }
    return samples
  }

  private fun playPcmOnSpeakerTarget(
    speakerTargetId: String,
    pcmBytes: ByteArray,
    inputSampleRate: Int,
    inputChannels: Int,
  ): String? {
    val rawTarget = speakerTargetId.trim().ifEmpty { "all" }
    val panMode = when {
      rawTarget.endsWith("#left") || rawTarget.equals("left", ignoreCase = true) -> "left"
      rawTarget.endsWith("#right") || rawTarget.equals("right", ignoreCase = true) -> "right"
      else -> "both"
    }
    val baseDeviceId = rawTarget
      .removeSuffix("#left")
      .removeSuffix("#right")
      .let { if (it == "left" || it == "right" || it == "both") "all" else it }

    val panLabel = when (panMode) {
      "left" -> "Left speaker (VOLP/VOLN)"
      "right" -> "Right speaker (VORN/VORP)"
      else -> "Both speakers (Left VOL + Right VOR)"
    }

    val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    val usbSpeakerDevices = usbManager?.deviceList?.values
      ?.filter { hasAudioOut(it) }
      ?.sortedBy { it.deviceName }
      .orEmpty()
    val targetUsbSpeaker = if (baseDeviceId == "all") {
      usbSpeakerDevices.firstOrNull()
    } else {
      usbSpeakerDevices.firstOrNull { it.deviceName == baseDeviceId }
        ?: usbSpeakerDevices.firstOrNull()
    }

    if (usbManager != null && targetUsbSpeaker != null && usbManager.hasPermission(targetUsbSpeaker)) {
      val conn = getOrOpenUsbConnection(usbManager, targetUsbSpeaker)
      if (conn != null) {
        reattachUsbAudioDrivers(conn.fileDescriptor, targetUsbSpeaker.interfaceCount)
      }
    }

    val audioManagerSpeakers = if (baseDeviceId == "all") {
      allExternalSpeakers()
    } else {
      listOfNotNull(resolveExternalAudioDevice(baseDeviceId, wantSink = true))
    }

    if (audioManagerSpeakers.isNotEmpty()) {
      val stereoPcm = formatPcmForTarget(
        pcmBytes,
        inputSampleRate,
        inputChannels,
        inputSampleRate,
        2,
        panMode,
      )
      for (speakerDevice in audioManagerSpeakers) {
        playPcmBytesOnSpeaker(
          speakerDevice,
          inputSampleRate,
          AudioFormat.CHANNEL_OUT_STEREO,
          stereoPcm,
        )
      }
      val names = audioManagerSpeakers.joinToString(", ") { externalAudioDisplayName(it) }
      return "$names — $panLabel"
    }

    if (usbManager != null && targetUsbSpeaker != null && usbManager.hasPermission(targetUsbSpeaker)) {
      val connection = getOrOpenUsbConnection(usbManager, targetUsbSpeaker)
      if (connection != null) {
        val uacOutConfig = parseUsbAudioEndpointConfig(connection.rawDescriptors, wantOutput = true)
        if (uacOutConfig != null) {
          val usbFormattedPcm = formatPcmForTarget(
            pcmBytes,
            inputSampleRate,
            inputChannels,
            uacOutConfig.sampleRate,
            uacOutConfig.channelCount,
            panMode,
          )
          val played = playUsbAudioIsochronousOut(
            connection.fileDescriptor,
            uacOutConfig.streamingInterfaceNumber,
            uacOutConfig.alternateSetting,
            uacOutConfig.endpointAddress,
            uacOutConfig.sampleRate,
            uacOutConfig.channelCount,
            uacOutConfig.maxPacketSize,
            usbFormattedPcm,
          )
          if (played) {
            return "${usbProductName(targetUsbSpeaker)} — $panLabel"
          }
        }
      }
    }

    return null
  }

  private fun formatPcmForTarget(
    inputBytes: ByteArray,
    inputSampleRate: Int,
    inputChannels: Int,
    outputSampleRate: Int,
    outputChannels: Int,
    panMode: String,
  ): ByteArray {
    val safeInChannels = inputChannels.coerceIn(1, 2)
    val safeOutChannels = outputChannels.coerceIn(1, 2)
    val inputFrameBytes = safeInChannels * 2
    val inputFrameCount = inputBytes.size / inputFrameBytes
    if (inputFrameCount <= 0) {
      return ByteArray(0)
    }

    val monoSamples = ShortArray(inputFrameCount)
    for (frameIdx in 0 until inputFrameCount) {
      val base = frameIdx * inputFrameBytes
      val left =
        ((inputBytes[base].toInt() and 0xFF) or (inputBytes[base + 1].toInt() shl 8)).toShort()
      if (safeInChannels == 2 && base + 3 < inputBytes.size) {
        val right =
          ((inputBytes[base + 2].toInt() and 0xFF) or (inputBytes[base + 3].toInt() shl 8)).toShort()
        monoSamples[frameIdx] = ((left.toInt() + right.toInt()) / 2).toShort()
      } else {
        monoSamples[frameIdx] = left
      }
    }

    val outputFrameCount =
      maxOf(1, ((inputFrameCount.toLong() * outputSampleRate) / maxOf(1, inputSampleRate)).toInt())
    val outputBytes = ByteArray(outputFrameCount * safeOutChannels * 2)
    var outOffset = 0

    for (outIdx in 0 until outputFrameCount) {
      val srcIdx = ((outIdx.toLong() * inputFrameCount) / outputFrameCount)
        .toInt()
        .coerceIn(0, inputFrameCount - 1)
      val sample = monoSamples[srcIdx].toInt()
      if (safeOutChannels == 1) {
        outputBytes[outOffset] = (sample and 0xFF).toByte()
        outputBytes[outOffset + 1] = ((sample shr 8) and 0xFF).toByte()
        outOffset += 2
      } else {
        val leftSample = if (panMode == "right") 0 else sample
        val rightSample = if (panMode == "left") 0 else sample
        outputBytes[outOffset] = (leftSample and 0xFF).toByte()
        outputBytes[outOffset + 1] = ((leftSample shr 8) and 0xFF).toByte()
        outputBytes[outOffset + 2] = (rightSample and 0xFF).toByte()
        outputBytes[outOffset + 3] = ((rightSample shr 8) and 0xFF).toByte()
        outOffset += 4
      }
    }
    return outputBytes
  }

  private fun parseUsbAudioEndpointConfig(
    rawDescriptors: ByteArray?,
    wantOutput: Boolean,
  ): UsbAudioEndpointConfig? {
    if (rawDescriptors == null || rawDescriptors.size < 18) {
      return null
    }
    var currentInterfaceNumber = -1
    var currentAltSetting = 0
    var currentInterfaceClass = -1
    var currentInterfaceSubClass = -1
    var currentChannels = 2
    var currentSampleRate = 48000

    var offset = 0
    while (offset + 2 <= rawDescriptors.size) {
      val length = rawDescriptors[offset].toInt() and 0xFF
      if (length <= 0 || offset + length > rawDescriptors.size) {
        break
      }
      val descriptorType = rawDescriptors[offset + 1].toInt() and 0xFF

      if (descriptorType == 0x04 && length >= 9) {
        currentInterfaceNumber = rawDescriptors[offset + 2].toInt() and 0xFF
        currentAltSetting = rawDescriptors[offset + 3].toInt() and 0xFF
        currentInterfaceClass = rawDescriptors[offset + 5].toInt() and 0xFF
        currentInterfaceSubClass = rawDescriptors[offset + 6].toInt() and 0xFF
      } else if (
        descriptorType == 0x24 &&
        currentInterfaceClass == UsbConstants.USB_CLASS_AUDIO &&
        currentInterfaceSubClass == 0x02 &&
        length >= 8
      ) {
        val subtype = rawDescriptors[offset + 2].toInt() and 0xFF
        if (subtype == 0x02) {
          val channels = rawDescriptors[offset + 4].toInt() and 0xFF
          if (channels in 1..2) {
            currentChannels = channels
          }
          val samFreqType = rawDescriptors[offset + 7].toInt() and 0xFF
          if (samFreqType == 0 && length >= 14) {
            val maxFreq = readUnsigned24(rawDescriptors, offset + 11)
            if (maxFreq in 8000..48000) {
              currentSampleRate = maxFreq
            }
          } else if (samFreqType >= 1 && length >= 11) {
            val firstFreq = readUnsigned24(rawDescriptors, offset + 8)
            if (firstFreq in 8000..48000) {
              currentSampleRate = firstFreq
            }
          }
        }
      } else if (
        descriptorType == 0x05 &&
        currentInterfaceClass == UsbConstants.USB_CLASS_AUDIO &&
        currentInterfaceSubClass == 0x02 &&
        currentAltSetting > 0 &&
        length >= 7
      ) {
        val endpointAddress = rawDescriptors[offset + 2].toInt() and 0xFF
        val isInputEndpoint = (endpointAddress and 0x80) != 0
        val maxPacketSize = readUnsigned16(rawDescriptors, offset + 4) and 0x07FF
        if (maxPacketSize > 0 && isInputEndpoint == !wantOutput) {
          return UsbAudioEndpointConfig(
            streamingInterfaceNumber = currentInterfaceNumber,
            alternateSetting = currentAltSetting,
            endpointAddress = endpointAddress,
            sampleRate = currentSampleRate,
            channelCount = currentChannels,
            maxPacketSize = maxPacketSize,
          )
        }
      }
      offset += length
    }
    return null
  }

  private fun sampleUsbMicrophoneDirectly(
    deviceId: String,
    durationMilliseconds: Int,
  ): WritableMap? {
    val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
      ?: return null
    val usbDevice = usbManager.deviceList.values.firstOrNull { it.deviceName == deviceId }
      ?: usbManager.deviceList.values.firstOrNull { hasAudioIn(it) }
      ?: return null
    if (!usbManager.hasPermission(usbDevice)) {
      return null
    }
    val connection = getOrOpenUsbConnection(usbManager, usbDevice) ?: return null
    val uacInConfig = parseUsbAudioEndpointConfig(connection.rawDescriptors, wantOutput = false)
      ?: return null

    val safeDurationMs = durationMilliseconds.coerceIn(150, 800)
    val pcmBytes = captureUsbAudioIsochronousIn(
      connection.fileDescriptor,
      uacInConfig.streamingInterfaceNumber,
      uacInConfig.alternateSetting,
      uacInConfig.endpointAddress,
      uacInConfig.sampleRate,
      uacInConfig.maxPacketSize,
      safeDurationMs,
    ) ?: return null

    val sampleCount = pcmBytes.size / 2
    if (sampleCount <= 0) {
      return null
    }
    var peakAmplitude = 0
    var sumSquares = 0.0
    for (sampleIdx in 0 until sampleCount) {
      val base = sampleIdx * 2
      val sample =
        ((pcmBytes[base].toInt() and 0xFF) or (pcmBytes[base + 1].toInt() shl 8)).toShort().toInt()
      val sampleAbs = abs(sample)
      if (sampleAbs > peakAmplitude) {
        peakAmplitude = sampleAbs
      }
      sumSquares += sampleAbs.toDouble() * sampleAbs.toDouble()
    }
    val rmsAmplitude = sqrt(sumSquares / sampleCount)
    val levelPercent = min(100, ((rmsAmplitude / 2200.0) * 100.0).roundToInt())
    val soundDescription = when {
      levelPercent >= 65 -> "Loud sound or close voice heard"
      levelPercent >= 25 -> "Clear voice or sound heard"
      levelPercent >= 8 -> "Soft background sound heard"
      else -> "Quiet — speak near ${usbProductName(usbDevice)}"
    }

    val result = Arguments.createMap()
    result.putBoolean("ok", true)
    result.putInt("levelPercent", levelPercent)
    result.putInt("peakAmplitude", peakAmplitude)
    result.putString("soundDescription", soundDescription)
    result.putString("microphoneName", "${usbProductName(usbDevice)} (Direct USB Mic)")
    return result
  }

  private fun recordFromAudioRecord(
    targetMic: AudioDeviceInfo,
    durationMilliseconds: Int,
  ): RecordedMicAudio? {
    val sampleRate = 16000
    val totalSamples = (sampleRate * durationMilliseconds) / 1000
    val minBufferBytes = AudioRecord.getMinBufferSize(
      sampleRate,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
    )
    val recorder = AudioRecord.Builder()
      .setAudioSource(MediaRecorder.AudioSource.MIC)
      .setAudioFormat(
        AudioFormat.Builder()
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setSampleRate(sampleRate)
          .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
          .build(),
      )
      .setBufferSizeInBytes(maxOf(minBufferBytes * 2, totalSamples * 2))
      .build()

    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
      recorder.release()
      return null
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
      recorder.setPreferredDevice(targetMic)
    }

    val recordedShorts = ShortArray(totalSamples)
    recorder.startRecording()
    var samplesRead = 0
    while (samplesRead < totalSamples) {
      val readCount = recorder.read(recordedShorts, samplesRead, totalSamples - samplesRead)
      if (readCount <= 0) {
        break
      }
      samplesRead += readCount
    }
    recorder.stop()
    recorder.release()
    if (samplesRead <= 0) {
      return null
    }

    var peakAmplitude = 0
    val playbackBytes = ByteArray(samplesRead * 2)
    var byteOffset = 0
    for (sampleIndex in 0 until samplesRead) {
      val rawSample = recordedShorts[sampleIndex].toInt()
      val absSample = abs(rawSample)
      if (absSample > peakAmplitude) {
        peakAmplitude = absSample
      }
      val boostedSample = (rawSample * 2).coerceIn(-32768, 32767).toShort().toInt()
      playbackBytes[byteOffset] = (boostedSample and 0xFF).toByte()
      playbackBytes[byteOffset + 1] = ((boostedSample shr 8) and 0xFF).toByte()
      byteOffset += 2
    }
    return RecordedMicAudio(
      pcmBytes = playbackBytes,
      sampleRate = sampleRate,
      peakAmplitude = peakAmplitude,
      micLabel = externalAudioDisplayName(targetMic),
    )
  }

  private fun recordFromUsbAudioDirectly(
    deviceId: String,
    durationMilliseconds: Int,
  ): RecordedMicAudio? {
    val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
      ?: return null
    val usbDevice = usbManager.deviceList.values.firstOrNull { it.deviceName == deviceId }
      ?: usbManager.deviceList.values.firstOrNull { hasAudioIn(it) }
      ?: return null
    if (!usbManager.hasPermission(usbDevice)) {
      return null
    }
    val connection = getOrOpenUsbConnection(usbManager, usbDevice) ?: return null
    val uacInConfig = parseUsbAudioEndpointConfig(connection.rawDescriptors, wantOutput = false)
      ?: return null
    val rawBytes = captureUsbAudioIsochronousIn(
      connection.fileDescriptor,
      uacInConfig.streamingInterfaceNumber,
      uacInConfig.alternateSetting,
      uacInConfig.endpointAddress,
      uacInConfig.sampleRate,
      uacInConfig.maxPacketSize,
      durationMilliseconds,
    ) ?: return null

    val frameBytes = uacInConfig.channelCount.coerceIn(1, 2) * 2
    val frameCount = rawBytes.size / frameBytes
    if (frameCount <= 0) {
      return null
    }
    var peakAmplitude = 0
    val monoBytes = ByteArray(frameCount * 2)
    for (frameIdx in 0 until frameCount) {
      val base = frameIdx * frameBytes
      val sample =
        ((rawBytes[base].toInt() and 0xFF) or (rawBytes[base + 1].toInt() shl 8)).toShort().toInt()
      val absSample = abs(sample)
      if (absSample > peakAmplitude) {
        peakAmplitude = absSample
      }
      val boosted = (sample * 2).coerceIn(-32768, 32767).toShort().toInt()
      monoBytes[frameIdx * 2] = (boosted and 0xFF).toByte()
      monoBytes[frameIdx * 2 + 1] = ((boosted shr 8) and 0xFF).toByte()
    }
    return RecordedMicAudio(
      pcmBytes = monoBytes,
      sampleRate = uacInConfig.sampleRate,
      peakAmplitude = peakAmplitude,
      micLabel = "${usbProductName(usbDevice)} (Direct USB Mic)",
    )
  }

  private fun readUnsigned24(bytes: ByteArray, offset: Int): Int {
    if (offset + 3 > bytes.size) {
      return 0
    }
    return (bytes[offset].toInt() and 0xFF) or
      ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
      ((bytes[offset + 2].toInt() and 0xFF) shl 16)
  }

  private fun turnOnAudioOnly(audioDeviceId: String): WritableMap {
    val audioDevice = findAudioDevice(audioDeviceId.toIntOrNull())
      ?: return turnOnResult(false, "That audio device is no longer plugged in.")
    if (audioDevice.isSink) {
      playTone(audioDevice)
      return turnOnResult(true, "Speaker is on.")
    }
    return turnOnResult(true, "Microphone is on.")
  }

  private fun playSpeakerTone(usbDevice: UsbDevice) {
    val audioDevice = findMatchingAudio(usbDevice, wantSink = true)
    playTone(audioDevice)
  }

  private fun playTone(audioDevice: AudioDeviceInfo?) {
    val sampleRate = 44100
    val sampleCount = (sampleRate * 0.35).toInt()
    val samples = ByteArray(sampleCount * 2)
    var byteIndex = 0
    for (sampleIndex in 0 until sampleCount) {
      val wave = sin(2.0 * PI * 523.25 * sampleIndex / sampleRate)
      val sampleValue = (wave * 10000).toInt().toShort()
      samples[byteIndex] = (sampleValue.toInt() and 0xff).toByte()
      samples[byteIndex + 1] = ((sampleValue.toInt() shr 8) and 0xff).toByte()
      byteIndex += 2
    }
    playPcmBytesOnSpeaker(audioDevice, sampleRate, AudioFormat.CHANNEL_OUT_MONO, samples)
  }

  private fun playPcmBytesOnSpeaker(
    audioDevice: AudioDeviceInfo?,
    sampleRate: Int,
    channelMask: Int,
    pcmBytes: ByteArray,
  ) {
    val minBufferSize = AudioTrack.getMinBufferSize(
      sampleRate,
      channelMask,
      AudioFormat.ENCODING_PCM_16BIT,
    )
    val speakerTrack = AudioTrack.Builder()
      .setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_MEDIA)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build(),
      )
      .setAudioFormat(
        AudioFormat.Builder()
          .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
          .setSampleRate(sampleRate)
          .setChannelMask(channelMask)
          .build(),
      )
      .setTransferMode(AudioTrack.MODE_STREAM)
      .setBufferSizeInBytes(maxOf(minBufferSize * 2, 8192))
      .build()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && audioDevice != null) {
      speakerTrack.setPreferredDevice(audioDevice)
    }
    speakerTrack.play()
    var offset = 0
    while (offset < pcmBytes.size) {
      val chunkSize = min(8192, pcmBytes.size - offset)
      val written = speakerTrack.write(pcmBytes, offset, chunkSize)
      if (written <= 0) {
        break
      }
      offset += written
    }
    speakerTrack.stop()
    speakerTrack.release()
  }

  private fun resolveExternalAudioDevice(deviceId: String, wantSink: Boolean): AudioDeviceInfo? {
    if (deviceId.startsWith("audio:")) {
      val audioId = deviceId.removePrefix("audio:").toIntOrNull()
      val matched = findAudioDevice(audioId)
      if (matched != null && (if (wantSink) matched.isSink else matched.isSource)) {
        return matched
      }
    }
    val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    val usbDevice = usbManager?.deviceList?.values?.firstOrNull { it.deviceName == deviceId }
    if (usbDevice != null) {
      return findMatchingAudio(usbDevice, wantSink = wantSink)
    }
    val audioManager = reactApplicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      ?: return null
    return audioManager.getDevices(AudioManager.GET_DEVICES_ALL).firstOrNull { audioDevice ->
      isExternalAudioDevice(audioDevice.type) && if (wantSink) audioDevice.isSink else audioDevice.isSource
    }
  }

  private fun allExternalSpeakers(): List<AudioDeviceInfo> {
    val audioManager = reactApplicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      ?: return emptyList()
    return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { audioDevice ->
      isExternalAudioDevice(audioDevice.type) && audioDevice.isSink
    }
  }

  private fun findMatchingAudio(usbDevice: UsbDevice, wantSink: Boolean): AudioDeviceInfo? {
    val audioManager = reactApplicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      ?: return null
    val externalAudioDevices = audioManager.getDevices(AudioManager.GET_DEVICES_ALL).filter { audioDevice ->
      isExternalAudioDevice(audioDevice.type) && if (wantSink) audioDevice.isSink else audioDevice.isSource
    }
    val matchingByName = externalAudioDevices.filter { audioDevice ->
      audioMatchesUsb(audioDevice, usbDevice)
    }
    if (matchingByName.isEmpty()) {
      return if (wantSink) externalAudioDevices.firstOrNull() else null
    }
    val usbManager = reactApplicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
    val sameProductUsbDevices = usbManager?.deviceList?.values
      ?.filter { usbProductName(it).equals(usbProductName(usbDevice), ignoreCase = true) }
      ?.sortedBy { it.deviceName }
      .orEmpty()
    val usbOrdinal = sameProductUsbDevices.indexOfFirst { it.deviceName == usbDevice.deviceName }
    if (usbOrdinal >= 0 && usbOrdinal < matchingByName.size) {
      return matchingByName[usbOrdinal]
    }
    return matchingByName.firstOrNull()
  }

  private fun findAudioDevice(audioDeviceId: Int?): AudioDeviceInfo? {
    if (audioDeviceId == null) {
      return null
    }
    val audioManager = reactApplicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
      ?: return null
    return audioManager.getDevices(AudioManager.GET_DEVICES_ALL).firstOrNull {
      it.id == audioDeviceId && isExternalAudioDevice(it.type)
    }
  }

  private fun audioMatchesUsb(audioDevice: AudioDeviceInfo, usbDevice: UsbDevice): Boolean {
    val audioName = audioDevice.productName?.toString()?.lowercase().orEmpty()
    val usbName = usbProductName(usbDevice).lowercase()
    return audioName.contains(usbName) || usbName.contains(audioName)
  }

  private fun deviceKind(usbDevice: UsbDevice): String {
    if (hasVideo(usbDevice)) {
      return "camera"
    }
    if (hasAudioOut(usbDevice)) {
      return "speaker"
    }
    if (hasAudioIn(usbDevice)) {
      return "microphone"
    }
    return "usb"
  }

  private fun deviceDetail(usbDevice: UsbDevice): String {
    val camera = hasVideo(usbDevice)
    val microphone = hasAudioIn(usbDevice)
    val speaker = hasAudioOut(usbDevice)
    if (camera && microphone) {
      return "Camera and microphone"
    }
    if (camera) {
      return "Camera"
    }
    if (speaker && microphone) {
      return "Speaker and microphone"
    }
    if (speaker) {
      return "Speaker"
    }
    if (microphone) {
      return "Microphone"
    }
    return "USB device"
  }

  private fun hasVideo(usbDevice: UsbDevice): Boolean =
    hasInterfaceClass(usbDevice, UsbConstants.USB_CLASS_VIDEO)

  private fun hasAudioIn(usbDevice: UsbDevice): Boolean =
    hasAudioDirection(usbDevice, UsbConstants.USB_DIR_IN)

  private fun hasAudioOut(usbDevice: UsbDevice): Boolean =
    hasAudioDirection(usbDevice, UsbConstants.USB_DIR_OUT)

  private fun hasInterfaceClass(usbDevice: UsbDevice, interfaceClass: Int): Boolean {
    for (interfaceIndex in 0 until usbDevice.interfaceCount) {
      if (usbDevice.getInterface(interfaceIndex).interfaceClass == interfaceClass) {
        return true
      }
    }
    return false
  }

  private fun hasAudioDirection(usbDevice: UsbDevice, direction: Int): Boolean {
    for (interfaceIndex in 0 until usbDevice.interfaceCount) {
      val usbInterface = usbDevice.getInterface(interfaceIndex)
      if (
        usbInterface.interfaceClass != UsbConstants.USB_CLASS_AUDIO &&
        usbInterface.interfaceClass != UsbConstants.USB_CLASS_VIDEO
      ) {
        continue
      }
      for (endpointIndex in 0 until usbInterface.endpointCount) {
        if (usbInterface.getEndpoint(endpointIndex).direction == direction) {
          return true
        }
      }
    }
    return false
  }

  private fun isExternalAudioDevice(deviceType: Int): Boolean {
    if (
      deviceType == AudioDeviceInfo.TYPE_USB_DEVICE ||
      deviceType == AudioDeviceInfo.TYPE_USB_HEADSET ||
      deviceType == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
      deviceType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
      deviceType == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
      deviceType == AudioDeviceInfo.TYPE_LINE_ANALOG ||
      deviceType == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
      deviceType == AudioDeviceInfo.TYPE_AUX_LINE ||
      deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
      deviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
    ) {
      return true
    }
    if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
      (deviceType == AudioDeviceInfo.TYPE_BLE_HEADSET || deviceType == AudioDeviceInfo.TYPE_BLE_SPEAKER)
    ) {
      return true
    }
    return false
  }

  private fun externalAudioDisplayName(audioDevice: AudioDeviceInfo): String {
    val rawName = audioDevice.productName?.toString()?.trim().orEmpty()
    val phoneModel = Build.MODEL?.trim().orEmpty()
    if (rawName.isNotEmpty() && !rawName.equals(phoneModel, ignoreCase = true)) {
      return rawName
    }
    return when (audioDevice.type) {
      AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired speaker / headphones"
      AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired speaker and microphone"
      AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_AUX_LINE -> "Aux speaker"
      AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB audio device"
      AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth speaker"
      else -> "External speaker"
    }
  }

  private fun usbProductName(usbDevice: UsbDevice): String {
    val productName = usbDevice.productName?.trim().orEmpty()
    return if (productName.isNotEmpty()) productName else "USB device"
  }

  private fun numberedName(baseName: String, total: Int, nameSeen: MutableMap<String, Int>): String {
    if (total < 2) {
      return baseName
    }
    val nextNumber = (nameSeen[baseName] ?: 0) + 1
    nameSeen[baseName] = nextNumber
    return "$baseName $nextNumber"
  }

  private fun addDevice(
    devices: WritableArray,
    deviceId: String,
    kind: String,
    name: String,
    detail: String,
    hasCamera: Boolean,
    hasMicrophone: Boolean,
    hasSpeaker: Boolean,
  ) {
    val device = Arguments.createMap()
    device.putString("id", deviceId)
    device.putString("kind", kind)
    device.putString("name", name)
    device.putString("detail", detail)
    device.putBoolean("hasCamera", hasCamera)
    device.putBoolean("hasMicrophone", hasMicrophone)
    device.putBoolean("hasSpeaker", hasSpeaker)
    devices.pushMap(device)
  }

  private fun turnOnResult(turnedOn: Boolean, message: String): WritableMap {
    val result = Arguments.createMap()
    result.putBoolean("turnedOn", turnedOn)
    result.putString("message", message)
    return result
  }

  private fun frameErrorResult(message: String): WritableMap {
    val result = Arguments.createMap()
    result.putBoolean("ok", false)
    result.putString("message", message)
    return result
  }

  private fun microphoneErrorResult(message: String): WritableMap {
    val result = Arguments.createMap()
    result.putBoolean("ok", false)
    result.putInt("levelPercent", 0)
    result.putString("soundDescription", message)
    return result
  }

  private fun readUnsigned16(bytes: ByteArray, offset: Int): Int {
    if (offset + 2 > bytes.size) {
      return 0
    }
    return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
  }

  private fun readUnsigned32(bytes: ByteArray, offset: Int): Int {
    if (offset + 4 > bytes.size) {
      return 0
    }
    return ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
  }

  private fun writeUnsigned32(bytes: ByteArray, offset: Int, value: Int) {
    ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(value)
  }

  private fun readWavSampleRate(wavBytes: ByteArray): Int {
    if (wavBytes.size < 28) {
      return 22050
    }
    val rate = readUnsigned32(wavBytes, 24)
    return if (rate in 8000..96000) rate else 22050
  }

  private fun readWavChannelCount(wavBytes: ByteArray): Int {
    if (wavBytes.size < 24) {
      return 1
    }
    val channels = readUnsigned16(wavBytes, 22)
    return if (channels in 1..2) channels else 1
  }

  private fun findWavDataOffset(wavBytes: ByteArray): Int {
    var index = 12
    while (index + 8 < wavBytes.size) {
      if (
        wavBytes[index] == 'd'.code.toByte() &&
        wavBytes[index + 1] == 'a'.code.toByte() &&
        wavBytes[index + 2] == 't'.code.toByte() &&
        wavBytes[index + 3] == 'a'.code.toByte()
      ) {
        return index + 8
      }
      index += 1
    }
    return 44.coerceAtMost(wavBytes.size)
  }

  private fun readUsbDevice(intent: Intent): UsbDevice? {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    } else {
      @Suppress("DEPRECATION")
      intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }
  }
}
