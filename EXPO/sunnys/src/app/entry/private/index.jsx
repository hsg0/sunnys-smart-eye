/*
FILE: index.jsx
LOCATION: EXPO/sunnys/src/app/entry/private/index.jsx
WHY: The person needs one private screen to see live images from the plugged-in USB cameras, see and hear the audio from the plugged-in microphones, and hear what the plugged-in speakers can say.
WHAT: Displays live frames from connected USB cameras, shows a live microphone level meter with 3-second record-and-playback, and speaks custom or preset phrases through the connected speakers.
HOW: Calls PluggedDeviceModule methods (search, turnOn, captureCameraFrame, sampleMicrophone, recordAndPlayBack, speakThroughSpeaker, and playSpeakerToneById). Camera 1 and camera 2 are each asked for 30 frames per second at 640x360. Camera 2 starts about 17 milliseconds after camera 1 so they do not capture at the same time. 640x360 at 30 fps leaves USB bandwidth for audio going to the speakers over the same wire. Each frame arrives as a base64 data URI, so the image loader decodes it fresh and swaps it in place with no blank between frames. Built-in phone cameras, microphones, and speakers are excluded.
WHEN: Runs when the person opens /entry/private from the plugged-in devices screen.
WHERE: Shown by src/app/entry/private/_layout.jsx and backed by PluggedDeviceModule.kt and uvcCameraCapture.cpp.
*/

import { useFocusEffect, useRouter } from "expo-router";
import { useCallback, useEffect, useRef, useState } from "react";
import {
  Button,
  NativeModules,
  Platform,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
  requireNativeComponent,
} from "react-native";

// Native view that draws each camera frame into one reusable bitmap.
// This avoids the image-loader cache, so there is no freeze, flash, or GPU crash.
const LiveCameraView = requireNativeComponent("LiveCameraView");

const speakerPresetPhrases = [
  "Smart Eye can see through the cameras and hear through the microphones.",
  "Testing plugged-in speaker one and speaker two.",
  "Camera one and camera two are online and ready.",
];

function getPluggedDeviceModule() {
  return NativeModules.PluggedDeviceModule;
}

function isPhoneBuiltInDevice(device) {
  const detail = String(device?.detail || "").toLowerCase();
  const name = String(device?.name || "").toLowerCase();
  return (
    detail.includes("built-in") ||
    name === "phone microphone" ||
    name === "phone speaker" ||
    name === "sm-a075m"
  );
}

function deviceHasCamera(device) {
  if (typeof device?.hasCamera === "boolean") {
    return device.hasCamera;
  }
  const detail = String(device?.detail || "").toLowerCase();
  return device?.kind === "camera" || detail.includes("camera");
}

function deviceHasMicrophone(device) {
  if (typeof device?.hasMicrophone === "boolean") {
    return device.hasMicrophone;
  }
  const detail = String(device?.detail || "").toLowerCase();
  return device?.kind === "microphone" || detail.includes("microphone");
}

function deviceHasSpeaker(device) {
  if (typeof device?.hasSpeaker === "boolean") {
    return device.hasSpeaker;
  }
  const detail = String(device?.detail || "").toLowerCase();
  return device?.kind === "speaker" || detail.includes("speaker");
}

export default function PrivateScreen() {
  const router = useRouter();

  const [cameraDevices, setCameraDevices] = useState([]);
  const [microphoneDevices, setMicrophoneDevices] = useState([]);
  const [speakerDevices, setSpeakerDevices] = useState([]);
  const [statusMessage, setStatusMessage] = useState(
    "Checking plugged-in cameras, microphones, and speakers...",
  );

  const [selectedCameraId, setSelectedCameraId] = useState("all");
  const [isCameraStreaming, setIsCameraStreaming] = useState(true);
  const [cameraFramesById, setCameraFramesById] = useState({});
  const [cameraStatusById, setCameraStatusById] = useState({});

  const [selectedMicrophoneId, setSelectedMicrophoneId] = useState("");
  const [isMicListening, setIsMicListening] = useState(true);
  const [micLevelPercent, setMicLevelPercent] = useState(0);
  const [micSoundDescription, setMicSoundDescription] = useState(
    "Waiting for plugged-in microphone...",
  );
  const [activeMicrophoneName, setActiveMicrophoneName] = useState("");
  const [isRecordingPlayback, setIsRecordingPlayback] = useState(false);

  const [selectedSpeakerId, setSelectedSpeakerId] = useState("all");
  const [speakerText, setSpeakerText] = useState(
    "Hello from sunnys Smart Eye. Your plugged-in speakers are working.",
  );
  const [isSpeakerBusy, setIsSpeakerBusy] = useState(false);
  const [speakerFeedback, setSpeakerFeedback] = useState("");

  const cameraLoopActiveRef = useRef(false);
  const micLoopActiveRef = useRef(false);
  const isCapturingFrameRef = useRef(false);

  const loadConnectedDevices = useCallback(async () => {
    if (Platform.OS !== "android") {
      setStatusMessage("Plugged-in USB hardware requires the Android app.");
      return;
    }

    const deviceModule = getPluggedDeviceModule();
    if (!deviceModule || typeof deviceModule.search !== "function") {
      setStatusMessage("Rebuild the Android app so PluggedDeviceModule is available.");
      return;
    }

    try {
      const rawDevices = await deviceModule.search();
      const externalDevices = (Array.isArray(rawDevices) ? rawDevices : []).filter(
        (device) => !isPhoneBuiltInDevice(device),
      );

      const cameras = externalDevices.filter(deviceHasCamera);
      const microphones = externalDevices.filter(deviceHasMicrophone);
      const speakers = externalDevices.filter(deviceHasSpeaker);

      setCameraDevices(cameras);
      setMicrophoneDevices(microphones);
      setSpeakerDevices(speakers);

      if (microphones.length > 0) {
        setSelectedMicrophoneId((previousId) =>
          microphones.some((item) => item.id === previousId) ? previousId : microphones[0].id,
        );
      }

      for (const externalDevice of externalDevices) {
        if (externalDevice?.id && typeof deviceModule.turnOn === "function") {
          try {
            await deviceModule.turnOn(externalDevice.id);
          } catch (turnOnError) {
            console.log("Auto turn-on skipped for", externalDevice.name, turnOnError);
          }
        }
      }

      setStatusMessage(
        `Connected: ${cameras.length} camera(s), ${microphones.length} mic(s), ${speakers.length} speaker(s). Phone built-in devices are excluded.`,
      );
    } catch (searchError) {
      setStatusMessage("Could not load plugged-in devices. Rebuild the Android app.");
      console.log("PrivateScreen device search failed", searchError);
    }
  }, []);

  const captureSingleCameraFrame = useCallback(async (cameraDevice, framesPerSecond = 2) => {
    const deviceModule = getPluggedDeviceModule();
    if (
      !cameraDevice?.id ||
      !deviceModule ||
      typeof deviceModule.captureCameraFrame !== "function" ||
      isCapturingFrameRef.current
    ) {
      return;
    }

    isCapturingFrameRef.current = true;
    try {
      const frameResult = await deviceModule.captureCameraFrame(
        cameraDevice.id,
        framesPerSecond,
      );
      if (frameResult?.ok && frameResult?.frameJpeg) {
        const frameUpdatedAt = new Date().toLocaleTimeString();
        setCameraFramesById((previousFrames) => ({
          ...previousFrames,
          [cameraDevice.id]: {
            frameJpeg: frameResult.frameJpeg,
            width: frameResult.width,
            height: frameResult.height,
            format: frameResult.format,
            frameNumber: frameResult.frameNumber,
            updatedAt: frameUpdatedAt,
          },
        }));
        setCameraStatusById((previousStatus) => ({
          ...previousStatus,
          [cameraDevice.id]: `${frameResult.message || "Live frame"} at ${frameUpdatedAt}`,
        }));
      } else {
        setCameraStatusById((previousStatus) => ({
          ...previousStatus,
          [cameraDevice.id]:
            frameResult?.message || "Waiting for USB camera frame...",
        }));
      }
    } catch (frameError) {
      setCameraStatusById((previousStatus) => ({
        ...previousStatus,
        [cameraDevice.id]: "Could not read frame from this USB camera.",
      }));
      console.log("USB camera frame error", frameError);
    } finally {
      isCapturingFrameRef.current = false;
    }
  }, []);

  useFocusEffect(
    useCallback(() => {
      loadConnectedDevices();
    }, [loadConnectedDevices]),
  );

  useEffect(() => {
    if (!isCameraStreaming || cameraDevices.length === 0) {
      cameraLoopActiveRef.current = false;
      return undefined;
    }

    let isCancelled = false;
    cameraLoopActiveRef.current = true;

    const framesPerSecond = 60;
    const intervalMilliseconds = Math.round(1000 / framesPerSecond);
    const cameraOneId = cameraDevices[0]?.id;

    const watchOneCamera = async (cameraDevice) => {
      // Camera 2 starts half a frame later so it does not grab the USB bus with camera 1.
      if (cameraDevice.id !== cameraOneId) {
        await new Promise((resolve) => setTimeout(resolve, Math.round(intervalMilliseconds / 2)));
      }
      while (!isCancelled && cameraLoopActiveRef.current) {
        const captureStartedAt = Date.now();
        const cameraIsSelected =
          selectedCameraId === "all" || selectedCameraId === cameraDevice.id;
        if (cameraIsSelected) {
          await captureSingleCameraFrame(cameraDevice, framesPerSecond);
        }
        const elapsedMilliseconds = Date.now() - captureStartedAt;
        const remainingMilliseconds = Math.max(0, intervalMilliseconds - elapsedMilliseconds);
        if (remainingMilliseconds > 0) {
          await new Promise((resolve) => setTimeout(resolve, remainingMilliseconds));
        }
      }
    };

    const activeCameras =
      selectedCameraId === "all"
        ? cameraDevices
        : cameraDevices.filter((camera) => camera.id === selectedCameraId);

    activeCameras.forEach((cameraDevice) => {
      watchOneCamera(cameraDevice);
    });

    return () => {
      isCancelled = true;
      cameraLoopActiveRef.current = false;
    };
  }, [isCameraStreaming, cameraDevices, selectedCameraId, captureSingleCameraFrame]);

  useEffect(() => {
    if (!isMicListening || !selectedMicrophoneId || isRecordingPlayback) {
      micLoopActiveRef.current = false;
      return undefined;
    }

    const deviceModule = getPluggedDeviceModule();
    if (!deviceModule || typeof deviceModule.sampleMicrophone !== "function") {
      return undefined;
    }

    let isCancelled = false;
    micLoopActiveRef.current = true;

    const runMicLoop = async () => {
      while (!isCancelled && micLoopActiveRef.current) {
        if (!isCapturingFrameRef.current) {
          try {
            const sampleResult = await deviceModule.sampleMicrophone(selectedMicrophoneId, 250);
            if (!isCancelled && sampleResult) {
              setMicLevelPercent(
                typeof sampleResult.levelPercent === "number" ? sampleResult.levelPercent : 0,
              );
              setMicSoundDescription(
                sampleResult.soundDescription || "Listening to plugged-in microphone...",
              );
              if (sampleResult.microphoneName) {
                setActiveMicrophoneName(sampleResult.microphoneName);
              }
            }
          } catch (micError) {
            console.log("Microphone sampling error", micError);
          }
        }

        await new Promise((resolve) => setTimeout(resolve, 1200));
      }
    };

    runMicLoop();

    return () => {
      isCancelled = true;
      micLoopActiveRef.current = false;
    };
  }, [isMicListening, selectedMicrophoneId, isRecordingPlayback]);

  const handleRecordAndPlayBack = useCallback(async () => {
    const deviceModule = getPluggedDeviceModule();
    if (
      !deviceModule ||
      typeof deviceModule.recordAndPlayBack !== "function" ||
      isRecordingPlayback
    ) {
      return;
    }

    const micId = selectedMicrophoneId || microphoneDevices[0]?.id || "";
    const speakerId =
      selectedSpeakerId === "all" ? speakerDevices[0]?.id || "all" : selectedSpeakerId;

    setIsRecordingPlayback(true);
    setMicSoundDescription("Recording 3 seconds from plugged-in microphone...");
    try {
      const result = await deviceModule.recordAndPlayBack(micId, speakerId, 3000);
      setMicSoundDescription(result?.message || "Finished recording and speaker playback.");
      if (typeof result?.levelPercent === "number") {
        setMicLevelPercent(result.levelPercent);
      }
    } catch (recordError) {
      setMicSoundDescription("Could not record and play back on the plugged-in devices.");
      console.log("Record and playback failed", recordError);
    } finally {
      setIsRecordingPlayback(false);
    }
  }, [isRecordingPlayback, selectedMicrophoneId, microphoneDevices, selectedSpeakerId, speakerDevices]);

  const handleSpeakMessage = useCallback(
    async (textToSay) => {
      const deviceModule = getPluggedDeviceModule();
      if (
        !deviceModule ||
        typeof deviceModule.speakThroughSpeaker !== "function" ||
        isSpeakerBusy
      ) {
        return;
      }

      setIsSpeakerBusy(true);
      setSpeakerFeedback("Speaking through plugged-in speaker...");
      try {
        const result = await deviceModule.speakThroughSpeaker(selectedSpeakerId, textToSay);
        setSpeakerFeedback(result?.message || "Finished speaking.");
      } catch (speakError) {
        setSpeakerFeedback("Could not speak through the plugged-in speaker.");
        console.log("Speak through speaker failed", speakError);
      } finally {
        setIsSpeakerBusy(false);
      }
    },
    [isSpeakerBusy, selectedSpeakerId],
  );

  const handlePlaySpeakerTone = useCallback(async () => {
    const deviceModule = getPluggedDeviceModule();
    if (
      !deviceModule ||
      typeof deviceModule.playSpeakerToneById !== "function" ||
      isSpeakerBusy
    ) {
      return;
    }

    setIsSpeakerBusy(true);
    setSpeakerFeedback("Playing test tone on plugged-in speaker...");
    try {
      const result = await deviceModule.playSpeakerToneById(selectedSpeakerId);
      setSpeakerFeedback(result?.message || "Played test tone.");
    } catch (toneError) {
      setSpeakerFeedback("Could not play test tone.");
      console.log("Play speaker tone failed", toneError);
    } finally {
      setIsSpeakerBusy(false);
    }
  }, [isSpeakerBusy, selectedSpeakerId]);

  const displayedCameras =
    selectedCameraId === "all"
      ? cameraDevices
      : cameraDevices.filter((camera) => camera.id === selectedCameraId);

  return (
    <ScrollView style={styles.screen} contentContainerStyle={styles.content}>
      <Text style={styles.headerTitle}>Private Smart Eye Live Monitor</Text>
      <Text style={styles.statusText}>{statusMessage}</Text>

      <View style={styles.topButtonRow}>
        <Button title="Refresh Devices" onPress={loadConnectedDevices} />
        <Button title="Back to Devices" color="#6B5E52" onPress={() => router.back()} />
      </View>

      {/* SECTION 1: CONNECTED CAMERAS */}
      <View style={styles.card}>
        <Text style={styles.sectionTitle}>
          1. What We Can See (Connected USB Cameras)
        </Text>
        <Text style={styles.sectionSubtitle}>
          Phone front and back cameras are excluded. Showing only plugged-in USB cameras.
        </Text>

        <View style={styles.chipRow}>
          <Pressable
            accessibilityRole="button"
            style={[
              styles.chip,
              selectedCameraId === "all" ? styles.chipActive : styles.chipInactive,
            ]}
            onPress={() => setSelectedCameraId("all")}
          >
            <Text
              style={
                selectedCameraId === "all" ? styles.chipTextActive : styles.chipTextInactive
              }
            >
              Both Cameras ({cameraDevices.length})
            </Text>
          </Pressable>
          {cameraDevices.map((cameraDevice) => {
            const isSelected = selectedCameraId === cameraDevice.id;
            return (
              <Pressable
                key={cameraDevice.id}
                accessibilityRole="button"
                style={[styles.chip, isSelected ? styles.chipActive : styles.chipInactive]}
                onPress={() => setSelectedCameraId(cameraDevice.id)}
              >
                <Text style={isSelected ? styles.chipTextActive : styles.chipTextInactive}>
                  {cameraDevice.name}
                </Text>
              </Pressable>
            );
          })}
        </View>

        <View style={styles.actionRow}>
          <Button
            title={isCameraStreaming ? "Pause Live Camera" : "Start Live Camera"}
            color={isCameraStreaming ? "#6B5E52" : "#C10201"}
            onPress={() => setIsCameraStreaming((current) => !current)}
          />
        </View>

        {displayedCameras.length === 0 ? (
          <Text style={styles.emptyText}>No plugged-in USB camera detected yet.</Text>
        ) : (
          displayedCameras.map((cameraDevice) => {
            const frameData = cameraFramesById[cameraDevice.id];
            const cameraStatus =
              cameraStatusById[cameraDevice.id] || "Connecting to USB video stream...";
            return (
              <View key={cameraDevice.id} style={styles.cameraBox}>
                <Text style={styles.deviceLabel}>{cameraDevice.name}</Text>
                <Text style={styles.deviceSubLabel}>{cameraStatus}</Text>
                {frameData?.frameJpeg ? (
                  <LiveCameraView
                    frameJpeg={frameData.frameJpeg}
                    style={styles.cameraImage}
                  />
                ) : (
                  <View style={styles.cameraPlaceholder}>
                    <Text style={styles.placeholderText}>{cameraStatus}</Text>
                  </View>
                )}
                <View style={styles.actionRow}>
                  <Button
                    title="Snap Frame Now"
                    onPress={() => captureSingleCameraFrame(cameraDevice, 60)}
                  />
                </View>
              </View>
            );
          })
        )}
      </View>

      {/* SECTION 2: CONNECTED MICROPHONES */}
      <View style={styles.card}>
        <Text style={styles.sectionTitle}>
          2. What Audio We Can Hear (Connected Microphones)
        </Text>
        <Text style={styles.sectionSubtitle}>
          Phone built-in microphones are excluded. Listening only to plugged-in USB mics.
        </Text>

        <View style={styles.chipRow}>
          {microphoneDevices.map((micDevice) => {
            const isSelected = selectedMicrophoneId === micDevice.id;
            return (
              <Pressable
                key={micDevice.id}
                accessibilityRole="button"
                style={[styles.chip, isSelected ? styles.chipActive : styles.chipInactive]}
                onPress={() => setSelectedMicrophoneId(micDevice.id)}
              >
                <Text style={isSelected ? styles.chipTextActive : styles.chipTextInactive}>
                  {micDevice.name}
                </Text>
              </Pressable>
            );
          })}
        </View>

        {activeMicrophoneName ? (
          <Text style={styles.deviceSubLabel}>Active input: {activeMicrophoneName}</Text>
        ) : null}

        <View style={styles.meterTrack}>
          <View style={[styles.meterFill, { width: `${micLevelPercent}%` }]} />
        </View>
        <Text style={styles.meterLabel}>
          Sound level: {micLevelPercent}% — {micSoundDescription}
        </Text>

        <View style={styles.actionRow}>
          <Button
            title={isMicListening ? "Pause Mic Meter" : "Start Mic Meter"}
            color={isMicListening ? "#6B5E52" : "#C10201"}
            onPress={() => setIsMicListening((current) => !current)}
          />
        </View>
        <View style={styles.actionRow}>
          <Button
            title={
              isRecordingPlayback
                ? "Recording 3s & Playing..."
                : "Record 3s from Mic & Play on Speaker"
            }
            disabled={isRecordingPlayback}
            color="#C10201"
            onPress={handleRecordAndPlayBack}
          />
        </View>
      </View>

      {/* SECTION 3: CONNECTED SPEAKERS */}
      <View style={styles.card}>
        <Text style={styles.sectionTitle}>
          3. What the Speakers Can Say (Waveshare USB TO AUDIO)
        </Text>
        <Text style={styles.sectionSubtitle}>
          Phone built-in speaker is excluded. Plays to the Left (VOLP/VOLN) and Right (VORN/VORP) speakers on the Waveshare USB TO AUDIO adapter.
        </Text>

        <View style={styles.chipRow}>
          <Pressable
            accessibilityRole="button"
            style={[
              styles.chip,
              selectedSpeakerId === "all" ? styles.chipActive : styles.chipInactive,
            ]}
            onPress={() => setSelectedSpeakerId("all")}
          >
            <Text
              style={
                selectedSpeakerId === "all" ? styles.chipTextActive : styles.chipTextInactive
              }
            >
              Both Speakers (VOL + VOR)
            </Text>
          </Pressable>
          <Pressable
            accessibilityRole="button"
            style={[
              styles.chip,
              selectedSpeakerId === "left" ? styles.chipActive : styles.chipInactive,
            ]}
            onPress={() => setSelectedSpeakerId("left")}
          >
            <Text
              style={
                selectedSpeakerId === "left" ? styles.chipTextActive : styles.chipTextInactive
              }
            >
              Left Speaker (VOLP / VOLN)
            </Text>
          </Pressable>
          <Pressable
            accessibilityRole="button"
            style={[
              styles.chip,
              selectedSpeakerId === "right" ? styles.chipActive : styles.chipInactive,
            ]}
            onPress={() => setSelectedSpeakerId("right")}
          >
            <Text
              style={
                selectedSpeakerId === "right" ? styles.chipTextActive : styles.chipTextInactive
              }
            >
              Right Speaker (VORN / VORP)
            </Text>
          </Pressable>
        </View>

        <TextInput
          style={styles.textInput}
          value={speakerText}
          onChangeText={setSpeakerText}
          placeholder="Type what the plugged-in speaker should say"
          multiline
        />

        <View style={styles.actionRow}>
          <Button
            title={isSpeakerBusy ? "Speaking..." : "Speak Custom Message on Speaker"}
            disabled={isSpeakerBusy}
            color="#C10201"
            onPress={() => handleSpeakMessage(speakerText)}
          />
        </View>

        <View style={styles.actionRow}>
          <Button
            title="Play Test Tone on Speaker"
            disabled={isSpeakerBusy}
            onPress={handlePlaySpeakerTone}
          />
        </View>

        <Text style={styles.presetHeading}>Quick Phrases to Say:</Text>
        {speakerPresetPhrases.map((phrase, phraseIndex) => (
          <View key={`phrase-${phraseIndex}`} style={styles.presetButton}>
            <Button
              title={`Say: "${phrase}"`}
              disabled={isSpeakerBusy}
              onPress={() => handleSpeakMessage(phrase)}
            />
          </View>
        ))}

        {speakerFeedback ? <Text style={styles.feedbackText}>{speakerFeedback}</Text> : null}
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  screen: {
    flex: 1,
    backgroundColor: "#FFF6E8",
  },
  content: {
    paddingHorizontal: 18,
    paddingTop: 48,
    paddingBottom: 48,
  },
  headerTitle: {
    fontSize: 22,
    fontWeight: "bold",
    color: "#2C2416",
    textAlign: "center",
  },
  statusText: {
    marginTop: 8,
    fontSize: 14,
    color: "#6B5E52",
    textAlign: "center",
  },
  topButtonRow: {
    marginTop: 14,
    flexDirection: "row",
    justifyContent: "space-around",
  },
  card: {
    marginTop: 18,
    backgroundColor: "#FFFFFF",
    borderRadius: 16,
    padding: 16,
  },
  sectionTitle: {
    fontSize: 18,
    fontWeight: "bold",
    color: "#C10201",
  },
  sectionSubtitle: {
    marginTop: 4,
    fontSize: 13,
    color: "#6B5E52",
  },
  chipRow: {
    marginTop: 12,
    flexDirection: "row",
    flexWrap: "wrap",
    gap: 8,
  },
  chip: {
    paddingVertical: 8,
    paddingHorizontal: 12,
    borderRadius: 20,
    marginRight: 8,
    marginBottom: 8,
  },
  chipActive: {
    backgroundColor: "#C10201",
  },
  chipInactive: {
    backgroundColor: "#F2E6D4",
  },
  chipTextActive: {
    color: "#FFFFFF",
    fontWeight: "bold",
    fontSize: 13,
  },
  chipTextInactive: {
    color: "#2C2416",
    fontSize: 13,
  },
  actionRow: {
    marginTop: 10,
  },
  cameraBox: {
    marginTop: 14,
    padding: 12,
    borderRadius: 12,
    backgroundColor: "#FFF6E8",
  },
  deviceLabel: {
    fontSize: 16,
    fontWeight: "bold",
    color: "#2C2416",
  },
  deviceSubLabel: {
    marginTop: 4,
    fontSize: 13,
    color: "#6B5E52",
  },
  cameraImage: {
    marginTop: 10,
    width: "100%",
    height: 210,
    backgroundColor: "#111111",
    borderRadius: 10,
  },
  cameraPlaceholder: {
    marginTop: 10,
    width: "100%",
    height: 180,
    backgroundColor: "#1F1A14",
    borderRadius: 10,
    alignItems: "center",
    justifyContent: "center",
    padding: 16,
  },
  placeholderText: {
    color: "#FFF6E8",
    textAlign: "center",
    fontSize: 14,
  },
  emptyText: {
    marginTop: 12,
    fontSize: 14,
    color: "#6B5E52",
  },
  meterTrack: {
    marginTop: 12,
    height: 22,
    width: "100%",
    backgroundColor: "#F2E6D4",
    borderRadius: 11,
    overflow: "hidden",
  },
  meterFill: {
    height: "100%",
    backgroundColor: "#C10201",
  },
  meterLabel: {
    marginTop: 8,
    fontSize: 14,
    fontWeight: "bold",
    color: "#2C2416",
  },
  textInput: {
    marginTop: 12,
    borderWidth: 1,
    borderColor: "#D8C9B4",
    borderRadius: 10,
    padding: 10,
    fontSize: 15,
    color: "#2C2416",
    backgroundColor: "#FFFDF9",
    minHeight: 56,
  },
  presetHeading: {
    marginTop: 14,
    fontSize: 14,
    fontWeight: "bold",
    color: "#2C2416",
  },
  presetButton: {
    marginTop: 8,
  },
  feedbackText: {
    marginTop: 10,
    fontSize: 14,
    fontWeight: "bold",
    color: "#C10201",
  },
});
