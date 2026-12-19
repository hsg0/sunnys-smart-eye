/*
FILE: audioVideo.jsx
LOCATION: EXPO/sunnys/src/app/entry/audioVideo.jsx
WHY: sunnys needs to use the cameras, microphones, and speakers that are plugged in, not the phone's own camera, microphone, or speaker.
WHAT: Lists the plugged-in devices, turns on each one the person chooses, and opens the private screen to see the cameras, hear the microphones, and speak through the speakers.
HOW: searchPluggedDevices asks PluggedDeviceModule for external devices. Turn on calls turnOn, which opens the USB device or plays a short tone through its speaker. Open Private Screen navigates to /entry/private.
WHEN: The search runs when this screen is focused. Turn on runs when the person presses Turn on.
WHERE: Shown by src/app/entry/_layout.jsx. Opened by src/app/entry/index.jsx. Opens src/app/entry/private/index.jsx.
*/

import { useFocusEffect, useRouter } from "expo-router";
import { useCallback, useState } from "react";
import { Button, NativeModules, Platform, ScrollView, Text, View } from "react-native";

function loadSpeech() {
  try {
    return require("expo-speech");
  } catch (speechLoadError) {
    console.log("Speech is not available until the app is rebuilt", speechLoadError);
    return null;
  }
}

function speakMessage(message) {
  try {
    const speech = loadSpeech();
    if (!speech) {
      return;
    }

    speech.speak(message, {
      language: "en-US",
      rate: 0.9,
      pitch: 1.0,
    });
  } catch (speechError) {
    console.log("Speech failed", speechError);
  }
}

function pluggedDeviceModule() {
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

async function searchPluggedDevices() {
  if (Platform.OS !== "android") {
    return [];
  }

  const deviceModule = pluggedDeviceModule();
  if (!deviceModule || typeof deviceModule.search !== "function") {
    throw new Error("PluggedDeviceModule is missing");
  }

  const foundDevices = await deviceModule.search();
  const safeDevices = Array.isArray(foundDevices) ? foundDevices : [];
  return safeDevices.filter((device) => !isPhoneBuiltInDevice(device));
}

async function turnOnPluggedDevice(deviceId) {
  const deviceModule = pluggedDeviceModule();
  if (!deviceModule || typeof deviceModule.turnOn !== "function") {
    throw new Error("PluggedDeviceModule is missing");
  }

  return deviceModule.turnOn(deviceId);
}

export default function AudioVideoScreen() {
  const router = useRouter();
  const [pluggedDevices, setPluggedDevices] = useState([]);
  const [statusMessage, setStatusMessage] = useState("Searching for plugged-in devices.");
  const [isSearching, setIsSearching] = useState(false);
  const [deviceBeingTurnedOn, setDeviceBeingTurnedOn] = useState("");
  const [turnedOnDeviceIds, setTurnedOnDeviceIds] = useState([]);

  const searchDevices = useCallback(async () => {
    setIsSearching(true);
    setStatusMessage("Searching for plugged-in devices.");

    try {
      const safeDevices = await searchPluggedDevices();
      setPluggedDevices(safeDevices);

      if (safeDevices.length === 0) {
        const emptyMessage = "No plugged-in camera, microphone, or speaker was found.";
        setStatusMessage(emptyMessage);
        speakMessage(emptyMessage);
        return;
      }

      const foundMessage = `Found ${safeDevices.length} plugged-in devices.`;
      setStatusMessage(foundMessage);
      speakMessage(`${foundMessage} ${safeDevices.map((device) => device.name).join(". ")}`);
    } catch (searchError) {
      const failureMessage =
        "The phone could not search for plugged-in devices. Rebuild the Android app, then try again.";
      setPluggedDevices([]);
      setStatusMessage(failureMessage);
      speakMessage(failureMessage);
      console.log("Plugged device search failed", searchError);
    } finally {
      setIsSearching(false);
    }
  }, []);

  const handleTurnOnPress = useCallback(
    async (device) => {
      if (!device?.id || deviceBeingTurnedOn) {
        return;
      }

      setDeviceBeingTurnedOn(device.id);
      try {
        const turnOnResult = await turnOnPluggedDevice(device.id);
        const resultMessage = turnOnResult?.message || "The device could not be turned on.";
        setStatusMessage(resultMessage);
        speakMessage(resultMessage);
        if (turnOnResult?.turnedOn) {
          setTurnedOnDeviceIds((currentIds) =>
            currentIds.includes(device.id) ? currentIds : [...currentIds, device.id],
          );
        }
      } catch (turnOnError) {
        const failureMessage =
          "This device could not be turned on. Rebuild the Android app, then try again.";
        setStatusMessage(failureMessage);
        speakMessage(failureMessage);
        console.log("Turning on a plugged-in device failed", turnOnError);
      } finally {
        setDeviceBeingTurnedOn("");
      }
    },
    [deviceBeingTurnedOn],
  );

  const handleOpenPrivateScreen = useCallback(() => {
    router.push("/entry/private");
  }, [router]);

  useFocusEffect(
    useCallback(() => {
      searchDevices();
    }, [searchDevices]),
  );

  return (
    <View className="flex-1 bg-sun-cream px-6 pt-16">
      <Text className="text-center text-xl font-bold text-sun-ink">Plugged-in devices</Text>
      <Text className="mt-4 text-center text-base text-sun-ink">{statusMessage}</Text>
      <View className="mt-4">
        <Button
          title={isSearching ? "Searching..." : "Search again"}
          disabled={isSearching}
          onPress={searchDevices}
          accessibilityLabel="Search for plugged-in cameras, microphones, and speakers"
        />
      </View>
      <View className="mt-3">
        <Button
          title="Open Private View (Cameras, Mic & Speakers)"
          color="#C10201"
          onPress={handleOpenPrivateScreen}
          accessibilityLabel="Open the private screen to see cameras, hear microphones, and test speakers"
        />
      </View>
      <ScrollView className="mt-6 flex-1">
        {pluggedDevices.map((device, deviceIndex) => {
          const deviceIsOn = turnedOnDeviceIds.includes(device.id);
          const deviceIsTurningOn = deviceBeingTurnedOn === device.id;
          return (
            <View
              key={`${device.id || device.kind}-${device.name}-${deviceIndex}`}
              className="mb-4 rounded-2xl bg-white p-4"
            >
              <Text className="text-base font-bold text-sun-ink">{device.name}</Text>
              <Text className="mt-1 text-base text-sun-muted">{device.detail}</Text>
              <View className="mt-3">
                <Button
                  title={deviceIsOn ? "On" : deviceIsTurningOn ? "Turning on..." : "Turn on"}
                  disabled={!device.id || deviceIsOn || deviceBeingTurnedOn !== ""}
                  onPress={() => handleTurnOnPress(device)}
                  accessibilityLabel={`Turn on ${device.name}`}
                />
              </View>
            </View>
          );
        })}
      </ScrollView>
    </View>
  );
}
