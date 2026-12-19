/*
FILE: LiveCameraViewManager.kt
LOCATION: EXPO/sunnys/android/app/src/main/java/com/anonymous/sunnys/LiveCameraViewManager.kt
WHY: React Native needs a view manager to create and update the native LiveCameraView from JavaScript.
WHAT: Creates LiveCameraView instances and exposes a frameJpeg prop so JavaScript can push each new camera frame into the view.
HOW: SimpleViewManager returns a LiveCameraView. The @ReactProp setter for frameJpeg base64-decodes the incoming string and hands the bytes to the view. Each view is tracked by a tag so PluggedDeviceModule could also push frames directly later.
WHEN: Runs when the private screen renders a LiveCameraView and whenever the frameJpeg prop changes.
WHERE: Registered in PluggedDevicePackage.createViewManagers. The view it manages is LiveCameraView.kt. Used by src/app/entry/private/index.jsx.
*/
package com.anonymous.sunnys

import android.util.Base64
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.annotations.ReactProp

class LiveCameraViewManager(reactContext: ReactApplicationContext) :
  SimpleViewManager<LiveCameraView>() {

  override fun getName(): String = "LiveCameraView"

  override fun createViewInstance(reactContext: ThemedReactContext): LiveCameraView {
    return LiveCameraView(reactContext)
  }

  @ReactProp(name = "frameJpeg")
  fun setFrameJpeg(view: LiveCameraView, base64Jpeg: String?) {
    if (base64Jpeg.isNullOrEmpty()) {
      return
    }
    val jpegBytes = try {
      Base64.decode(base64Jpeg, Base64.NO_WRAP)
    } catch (decodeError: Exception) {
      return
    }
    view.setFrameJpeg(jpegBytes)
  }
}
