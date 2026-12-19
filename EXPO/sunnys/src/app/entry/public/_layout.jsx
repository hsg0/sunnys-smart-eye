/*
FILE: _layout.jsx
LOCATION: EXPO/sunnys/src/app/entry/public/_layout.jsx
WHY: The public folder needs a layout, or its screen cannot be shown.
WHAT: Shows the public screen without a top bar.
HOW: Uses a Stack from expo-router and hides the header.
WHEN: Runs when the person opens /entry/public.
WHERE: Loaded by src/app/entry/_layout.jsx. It wraps index.jsx in this folder.
*/

import { Stack } from "expo-router";

export default function PublicLayout() {
  return <Stack screenOptions={{ headerShown: false }} />;
}
