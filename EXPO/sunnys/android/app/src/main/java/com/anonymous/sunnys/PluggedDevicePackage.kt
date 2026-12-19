/*
FILE: PluggedDevicePackage.kt
LOCATION: EXPO/sunnys/android/app/src/main/java/com/anonymous/sunnys/PluggedDevicePackage.kt
WHY: React Native only calls a native module after a package registers it.
WHAT: Tells the app that PluggedDeviceModule exists and how to create it.
HOW: BaseReactPackage returns the module when JavaScript asks for the name PluggedDeviceModule.
WHEN: Runs when the Android app starts and builds its list of native modules.
WHERE: Added by MainApplication.kt. The module it creates is PluggedDeviceModule.kt.
*/
package com.anonymous.sunnys

import com.facebook.react.BaseReactPackage
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.module.model.ReactModuleInfo
import com.facebook.react.module.model.ReactModuleInfoProvider
import com.facebook.react.uimanager.ViewManager

class PluggedDevicePackage : BaseReactPackage() {
  override fun getModule(name: String, reactContext: ReactApplicationContext): NativeModule? {
    if (name == "PluggedDeviceModule") {
      return PluggedDeviceModule(reactContext)
    }
    return null
  }

  override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> {
    return listOf(LiveCameraViewManager(reactContext))
  }

  override fun getReactModuleInfoProvider(): ReactModuleInfoProvider {
    return ReactModuleInfoProvider {
      mapOf(
        "PluggedDeviceModule" to ReactModuleInfo(
          "PluggedDeviceModule",
          "PluggedDeviceModule",
          false,
          false,
          false,
          false,
        ),
      )
    }
  }
}
