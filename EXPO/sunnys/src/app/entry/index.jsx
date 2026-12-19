/*
FILE: index.jsx
LOCATION: EXPO/sunnys/src/app/entry/index.jsx
WHY: A person entering sunnys needs to hear what the app will do and allow the device features it needs.
WHAT: Speaks a welcome, shows that message, and asks for the camera, microphone, location, notifications, and saved media when Continue is pressed.
HOW: expo-speech speaks the welcome. On Android, PermissionsAndroid.requestMultiple asks for each permission that is declared in the Android manifest. A denied permission does not stop the app. Then the phone gives a short buzz and expo-router opens /entry/audioVideo. The colors come from the sun-cream, sun-ink, and sun-deep class names.
WHEN: The welcome plays when this screen opens. The permission request runs when the person presses Continue.
WHERE: Shown by src/app/entry/_layout.jsx. Opened by src/app/index.jsx. Continue opens src/app/entry/audioVideo.jsx.
*/

import { useRouter } from "expo-router";
import { useEffect, useState } from "react";
import { Button, PermissionsAndroid, Platform, Text, Vibration, View } from "react-native";

// Speech is loaded only when needed. A missing native module must not blank this screen.
function loadSpeech() {
  try {
    return require("expo-speech");
  } catch (speechLoadError) {
    console.error("Speech is not available until the app is rebuilt", speechLoadError);
    return null;
  }
}

function readAndroidPermissionRequests() {
  const permissionConstants = PermissionsAndroid?.PERMISSIONS;
  if (!permissionConstants) {
    return [];
  }

  return [
    { name: permissionConstants.CAMERA, label: "Camera" },
    { name: permissionConstants.RECORD_AUDIO, label: "Microphone" },
    { name: permissionConstants.ACCESS_COARSE_LOCATION, label: "Approximate location" },
    { name: permissionConstants.ACCESS_FINE_LOCATION, label: "Precise location" },
    { name: permissionConstants.POST_NOTIFICATIONS, label: "Notifications" },
    { name: permissionConstants.READ_MEDIA_IMAGES, label: "Photos" },
    { name: permissionConstants.READ_MEDIA_VIDEO, label: "Videos" },
    { name: permissionConstants.READ_MEDIA_AUDIO, label: "Audio files" },
  ];
}

const lightBuzzDurationMilliseconds = 50;

const welcomeMessage =
  "Welcome to sunnys. " +
  "I'm here to help you understand the world around you. " +
  "To get started, I need access to your camera, microphone, location, notifications, and saved photos, videos, and audio. " +
  "The camera will help me see, and the microphone will help me hear you. " +
  "Location helps me guide you. " +
  "Please allow each one. If you do not allow a permission, the app will still continue. " +
  "When you're ready, press Continue.";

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
    console.error("Speech failed", speechError);
  }
}

async function stopSpeaking() {
  try {
    const speech = loadSpeech();
    if (!speech) {
      return;
    }

    await speech.stop();
  } catch (speechError) {
    console.error("Stopping speech failed", speechError);
  }
}

export default function EntryScreen() {
  const router = useRouter();
  const [permissionMessage, setPermissionMessage] = useState("");
  const [isRequestRunning, setIsRequestRunning] = useState(false);

  useEffect(() => {
    speakMessage(welcomeMessage);

    return () => {
      stopSpeaking();
    };
  }, []);

  const handleContinuePress = async () => {
    if (isRequestRunning) {
      return;
    }

    setIsRequestRunning(true);
    setPermissionMessage("");

    try {
      await stopSpeaking();

      if (Platform.OS === "android") {
        const devicePermissions = readAndroidPermissionRequests();
        const permissionNames = devicePermissions
          .map((permission) => permission.name)
          .filter((permissionName) => typeof permissionName === "string");

        const permissionResults = await PermissionsAndroid.requestMultiple(permissionNames);
        const deniedPermissionLabels = devicePermissions
          .filter(
            (permission) =>
              permissionResults?.[permission.name] !== PermissionsAndroid.RESULTS.GRANTED,
          )
          .map((permission) => permission.label);

        if (deniedPermissionLabels.length > 0) {
          // A declined permission is expected. console.error would cover the screen with a red error.
          console.log("Continuing without permissions", deniedPermissionLabels.join(", "));
        }
      }
    } catch (permissionError) {
      console.error("Device permission request failed", permissionError);
    }

    try {
      Vibration.vibrate(lightBuzzDurationMilliseconds);
    } catch (buzzError) {
      console.error("Light buzz failed", buzzError);
    }

    try {
      router.replace("/entry/audioVideo");
    } catch (navigationError) {
      setPermissionMessage("The next screen could not open.");
      console.error("Opening the audioVideo screen failed", navigationError);
      setIsRequestRunning(false);
    }
  };

  return (
    <View className="flex-1 items-center justify-center bg-sun-cream px-8">
      <Text className="text-center text-xl font-bold text-sun-ink">Welcome to sunnys</Text>
      <Text className="mt-4 text-center text-base text-sun-ink">{welcomeMessage}</Text>
      {permissionMessage ? (
        <Text className="mt-4 text-center text-base text-sun-deep">{permissionMessage}</Text>
      ) : null}
      <View className="mt-6 h-10 w-full">
        <Button
          title={isRequestRunning ? "Asking..." : "Continue"}
          disabled={isRequestRunning}
          onPress={handleContinuePress}
          accessibilityLabel="Continue to device permissions"
          accessibilityHint="Requests camera, microphone, location, notifications, and saved media access"
        />
      </View>
    </View>
  );
}
