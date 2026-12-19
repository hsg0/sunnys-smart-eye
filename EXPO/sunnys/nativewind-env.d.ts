/// <reference types="nativewind/types" />

/*
FILE: nativewind-env.d.ts
LOCATION: EXPO/sunnys/nativewind-env.d.ts
WHY: TypeScript does not know className on React Native views unless NativeWind adds that type.
WHAT: Loads NativeWind's type definitions for the project.
HOW: The reference line above pulls in nativewind/types. TypeScript reads this file because tsconfig includes TypeScript files.
WHEN: Used while the editor and the type checker look at a screen. It does not run on the phone.
WHERE: Applies to every React Native component in the project that uses className.
*/
