/*
FILE: tailwind.config.js
LOCATION: EXPO/sunnys/tailwind.config.js
WHY: Tailwind needs to know which files contain className values, or it will leave those styles out.
WHAT: Points Tailwind at the app screens, turns on the NativeWind preset, and defines the sun-cream, sun-ink, sun-deep, and sun-muted colors.
HOW: The content list is every JavaScript and TypeScript file under src. The NativeWind preset adds React Native style values.
WHEN: Metro reads this file while it builds global.css at startup and after a file change.
WHERE: Used by global.css and metro.config.js. Screens in src/app use the classes it keeps.
*/

/** @type {import('tailwindcss').Config} */
module.exports = {
  content: ["./src/**/*.{js,jsx,ts,tsx}"],
  presets: [require("nativewind/preset")],
  theme: {
    extend: {
      colors: {
        "sun-cream": "#FFF6E8",
        "sun-ink": "#2C2416",
        "sun-deep": "#C10201",
        "sun-muted": "#6B5E52",
      },
    },
  },
  plugins: [],
};
