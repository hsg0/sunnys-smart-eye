/*
FILE: _layout.jsx
LOCATION: EXPO/sunnys/src/app/entry/_layout.jsx
WHY: The entry folder needs a layout, or Expo Router crashes when the first screen opens it.
WHAT: Shows the welcome screen, the public screen, the private screen, and the audio and video screen without a top bar.
HOW: Uses a Stack from expo-router. screenOptions hides the header on every screen in this folder.
WHEN: Runs when the person presses the first screen and the app opens /entry.
WHERE: Loaded by src/app/_layout.jsx. It wraps index.jsx, public/, private/, and audioVideo.jsx in this folder.
*/

import { Stack } from "expo-router";

export default function EntryLayout() {
  return <Stack screenOptions={{ headerShown: false }} />;
}
