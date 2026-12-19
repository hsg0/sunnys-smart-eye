/*
FILE: _layout.jsx
LOCATION: EXPO/sunnys/src/app/_layout.jsx
WHY: Expo Router needs one root layout, and NativeWind needs its CSS loaded once before any screen.
WHAT: Loads the Tailwind styles, then shows the enter screen, the entry screen, and the missing-screen page without a top bar.
HOW: Imports global.css so NativeWind can turn className values into styles. Uses the Stack from expo-router. Each Stack.Screen matches a file in this folder and hides the header.
WHEN: Runs once when the app starts, before the first screen appears.
WHERE: Expo Router loads this file automatically. It shows index.jsx first. A press on that screen opens the entry folder.
*/

import "../../global.css";

import { Stack } from "expo-router";

export default function RootLayout() {
  return (
    <Stack>
      <Stack.Screen name="index" options={{ headerShown: false }} />
      <Stack.Screen name="entry" options={{ headerShown: false }} />
      <Stack.Screen name="+not-found" options={{ headerShown: false }} />
    </Stack>
  );
}
