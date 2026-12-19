/*
FILE: metro.config.js
LOCATION: EXPO/sunnys/metro.config.js
WHY: Metro must process global.css, or the NativeWind import in the layout crashes.
WHAT: Starts from Expo's Metro settings and adds the NativeWind CSS step.
HOW: withNativeWind reads ./global.css and serves the generated styles to the app.
WHEN: Runs when the development server starts and when the CSS file changes.
WHERE: The development server loads this file. src/app/_layout.tsx imports the CSS it produces.
*/

const { getDefaultConfig } = require("expo/metro-config");
const { withNativeWind } = require("nativewind/metro");

const config = getDefaultConfig(__dirname);

module.exports = withNativeWind(config, { input: "./global.css" });
