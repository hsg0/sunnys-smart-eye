/*
FILE: LiveCameraView.kt
LOCATION: EXPO/sunnys/android/app/src/main/java/com/anonymous/sunnys/LiveCameraView.kt
WHY: Routing live camera frames through an image-loading library caused freezes, flashes, and GPU crashes. A live feed needs one view that swaps pixels in place.
WHAT: A single Android view that shows the newest camera frame. It decodes each JPEG into one reusable bitmap and draws it, so there is no file cache, no base64 string in JavaScript, and no blank between frames.
HOW: Holds one Bitmap and one Canvas. setFrameJpeg decodes the JPEG bytes into that bitmap (reusing the same memory when the size matches) and calls invalidate so the view redraws. onDraw draws the bitmap scaled to the view.
WHEN: A new frame arrives from PluggedDeviceModule each time the camera produces one.
WHERE: Created by LiveCameraViewManager (registered in PluggedDevicePackage). Shown on the private screen. Frames come from PluggedDeviceModule.captureCameraFrame.
*/
package com.anonymous.sunnys

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View

class LiveCameraView(context: Context) : View(context) {
  private var frameBitmap: Bitmap? = null
  private val drawPaint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val destinationRect = Rect()

  // Reuse one bitmap. Only allocate a new one when the frame size changes.
  private var reusableBitmap: Bitmap? = null

  @Synchronized
  fun setFrameJpeg(jpegBytes: ByteArray) {
    if (jpegBytes.size < 4) {
      return
    }
    val options = BitmapFactory.Options().apply {
      inMutable = true
      val current = reusableBitmap
      if (current != null && !current.isRecycled) {
        inBitmap = current
      }
    }
    val decoded = try {
      BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, options)
    } catch (decodeError: Exception) {
      // inBitmap requires a matching size and config. Decode fresh if reuse fails.
      reusableBitmap = null
      val freshOptions = BitmapFactory.Options().apply { inMutable = true }
      BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, freshOptions)
    } ?: return

    reusableBitmap = decoded
    frameBitmap = decoded
    postInvalidate()
  }

  @Synchronized
  override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val bitmap = frameBitmap ?: return
    val viewWidth = width
    val viewHeight = height
    if (viewWidth <= 0 || viewHeight <= 0) {
      return
    }

    // Scale to fit inside the view, keeping the frame's aspect ratio (contain).
    val bitmapWidth = bitmap.width
    val bitmapHeight = bitmap.height
    val scale = minOf(
      viewWidth.toFloat() / bitmapWidth,
      viewHeight.toFloat() / bitmapHeight,
    )
    val drawnWidth = (bitmapWidth * scale).toInt()
    val drawnHeight = (bitmapHeight * scale).toInt()
    val left = (viewWidth - drawnWidth) / 2
    val top = (viewHeight - drawnHeight) / 2
    destinationRect.set(left, top, left + drawnWidth, top + drawnHeight)
    canvas.drawBitmap(bitmap, null, destinationRect, drawPaint)
  }
}
