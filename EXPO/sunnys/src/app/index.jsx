/*
FILE: index.jsx
LOCATION: EXPO/sunnys/src/app/index.jsx
WHY: The app needs a first screen so a person can choose to enter sunnys.
WHAT: Shows "PRESS ON SCREEN TO ENTER" and opens the entry screen after a short buzz.
HOW: A Pressable covers the whole screen. On a press it calls Vibration.vibrate for 100 milliseconds, then expo-router opens /entry. If the phone cannot buzz, the error is logged and the person still enters. Styles come from StyleSheet.
WHEN: This screen appears when the app opens. The buzz and the move to the next screen run when the person presses the screen.
WHERE: This is the first screen in the stack from src/app/_layout.jsx. A press opens src/app/entry/index.jsx.
*/

import { useRouter } from "expo-router";
import { Pressable, StyleSheet, Text, Vibration } from "react-native";

const lightBuzzDurationMilliseconds = 100;

export default function EnterScreen() {
  const router = useRouter();

  const handleEnterPress = () => {
    // A phone without a vibrator must still open the next screen.
    try {
      Vibration.vibrate(lightBuzzDurationMilliseconds);
    } catch (buzzError) {
      console.error("Light buzz failed", buzzError);
    }

    router.push("/entry");
  };

  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="Press the screen to enter"
      style={styles.screen}
      onPress={handleEnterPress}
    >
      <Text style={styles.message}>PRESS ON SCREEN TO ENTER</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  screen: {
    flex: 1,
    alignItems: "center",
    justifyContent: "center",
    backgroundColor: "#FFFFFF",
  },
  message: {
    margin: 16,
    fontSize: 20,
    fontWeight: "bold",
    color: "#EF4444",
  },
});
