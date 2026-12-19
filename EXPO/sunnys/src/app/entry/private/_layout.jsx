/*
FILE: _layout.jsx
LOCATION: EXPO/sunnys/src/app/entry/private/_layout.jsx
WHY: The private folder needs a layout, or its screen cannot be shown.
WHAT: Shows the private screen without a top bar.
HOW: Uses a Stack from expo-router and hides the header.
WHEN: Runs when the person opens /entry/private.
WHERE: Loaded by src/app/entry/_layout.jsx. It wraps index.jsx in this folder.
*/

import { Stack } from "expo-router";

export default function PrivateLayout() {
  return <Stack screenOptions={{ headerShown: false }} />;
}
