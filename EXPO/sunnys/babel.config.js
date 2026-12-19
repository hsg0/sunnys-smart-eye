/*
FILE: babel.config.js
LOCATION: EXPO/sunnys/babel.config.js
WHY: NativeWind rewrites className into React Native styles while Babel prepares each file.
WHAT: Uses the Expo Babel preset and the NativeWind preset.
HOW: jsxImportSource tells JSX to use NativeWind. The nativewind/babel preset turns class names into style objects.
WHEN: Runs every time Metro bundles or refreshes a source file.
WHERE: Metro loads this file automatically. It affects every screen, starting with src/app/_layout.tsx.
*/

module.exports = function configureBabel(api) {
  api.cache(true);
  return {
    presets: [
      ["babel-preset-expo", { jsxImportSource: "nativewind" }],
      "nativewind/babel",
    ],
  };
};
