/*
FILE: index.jsx
LOCATION: EXPO/sunnys/src/app/entry/public/index.jsx
WHY: The Public button needs a real screen to open.
WHAT: Shows the public area and a way back to the entry choices.
HOW: A press calls router.back(), which returns to the screen that opened this one.
WHEN: Runs when the person presses Public on the entry screen.
WHERE: Shown by src/app/entry/public/_layout.jsx. Opened from src/app/entry/index.jsx.
*/

import { useRouter } from "expo-router";
import { Pressable, StyleSheet, Text, View } from "react-native";

export default function PublicScreen() {
  const router = useRouter();

  const handleBackPress = () => {
    router.back();
  };

  return (
    <View style={styles.screen}>
      <Text style={styles.title}>Public</Text>
      <Text style={styles.message}>Anyone can see this part of sunnys.</Text>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Go back to the entry choices"
        style={styles.button}
        onPress={handleBackPress}
      >
        <Text style={styles.buttonLabel}>Back</Text>
      </Pressable>
    </View>
  );
}

const styles = StyleSheet.create({
  screen: {
    flex: 1,
    alignItems: "center",
    justifyContent: "center",
    backgroundColor: "#FFFFFF",
  },
  title: {
    margin: 16,
    fontSize: 20,
    fontWeight: "bold",
    color: "#C10201",
  },
  message: {
    marginHorizontal: 16,
    fontSize: 16,
    color: "#333333",
  },
  button: {
    marginTop: 24,
    paddingVertical: 12,
    paddingHorizontal: 24,
    backgroundColor: "#C10201",
  },
  buttonLabel: {
    fontSize: 18,
    fontWeight: "bold",
    color: "#FFFFFF",
  },
});
