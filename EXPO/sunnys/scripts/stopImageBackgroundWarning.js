/*
FILE: stopImageBackgroundWarning.js
LOCATION: EXPO/sunnys/scripts/stopImageBackgroundWarning.js
WHY: NativeWind reads React Native's ImageBackground at startup, and React Native 0.88 prints a deprecation warning even when the app never uses that component.
WHAT: Removes that one unused registration from the installed NativeWind runtime.
HOW: Opens react-native-css-interop's compiled components file and deletes the ImageBackground remap block. If the package is missing or the block is already gone, it does nothing.
WHEN: Runs after npm install, and can be run by hand with node ./scripts/stopImageBackgroundWarning.js.
WHERE: Changes a file inside node_modules. Metro must be restarted with a clean cache before the phone stops showing the warning.
*/

const fs = require("fs");
const path = require("path");

const componentsFilePath = path.join(
  __dirname,
  "../node_modules/react-native-css-interop/dist/runtime/components.js",
);

const imageBackgroundRegistration = `(0, api_1.remapProps)(react_native_1.ImageBackground, {
    className: "style",
    imageClassName: "imageStyle",
});
`;

if (!fs.existsSync(componentsFilePath)) {
  process.exit(0);
}

const componentsSource = fs.readFileSync(componentsFilePath, "utf8");

if (!componentsSource.includes(imageBackgroundRegistration)) {
  process.exit(0);
}

const updatedSource = componentsSource.replace(imageBackgroundRegistration, "");
fs.writeFileSync(componentsFilePath, updatedSource);
console.log("Removed the unused ImageBackground registration from NativeWind.");
