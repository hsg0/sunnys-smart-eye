/*
FILE: +not-found.jsx
LOCATION: EXPO/sunnys/src/app/+not-found.jsx
WHY: A wrong address should show a clear page instead of a blank crash.
WHAT: Tells the person this screen does not exist and offers a way back to the start.
HOW: Expo Router shows this file when no other screen matches the address. A press calls router.replace so the start screen replaces this one.
WHEN: Runs only when the app is asked to open a screen that is not in the stack.
WHERE: Registered by src/app/_layout.jsx. It sends the person back to src/app/index.jsx.
*/

import { useRouter } from "expo-router";
import { Pressable, StyleSheet, Text } from "react-native";

export default function NotFoundScreen() {
  const router = useRouter();

  const handleBackToStartPress = () => {
    router.replace("/");
  };

  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="This screen does not exist. Press to go back to the start."
      style={styles.screen}
      onPress={handleBackToStartPress}
    >
      <Text style={styles.message}>This screen does not exist.</Text>
      <Text style={styles.hint}>Press to go back to the start.</Text>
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
    color: "#C10201",
  },
  hint: {
    fontSize: 16,
    color: "#333333",
  },
});
