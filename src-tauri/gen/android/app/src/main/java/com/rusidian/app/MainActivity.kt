package com.rusidian.app

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : TauriActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    // Android 15 draws apps under the status and navigation bars, and the
    // WebView doesn't report those insets to CSS (env(safe-area-inset-*)).
    // Keep the page inside them, and above the keyboard while typing.
    val content = findViewById<android.view.View>(android.R.id.content)
    ViewCompat.setOnApplyWindowInsetsListener(content) { v, insets ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
      val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
      v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
      WindowInsetsCompat.CONSUMED
    }
  }

  override fun onWebViewCreate(webView: WebView) {
    webView.addJavascriptInterface(SystemBars(), "RusidianBars")
  }

  /**
   * Called by the page when its theme changes: the strips above and below
   * the WebView (behind the status and navigation bars) take the colours of
   * the app's top bar and bottom tabs, with icons that stay readable. The app
   * picks its theme itself, so the phone's night mode can't decide this.
   */
  inner class SystemBars {
    @JavascriptInterface
    fun set(dark: Boolean, top: Int, bottom: Int) {
      runOnUiThread {
        findViewById<android.view.View>(android.R.id.content).background = SplitColor(top, bottom)
        WindowCompat.getInsetsController(window, window.decorView).apply {
          isAppearanceLightStatusBars = !dark
          isAppearanceLightNavigationBars = !dark
        }
      }
    }
  }

  /** Top half one colour, bottom half another (only the edges show). */
  private class SplitColor(private val top: Int, private val bottom: Int) : Drawable() {
    private val paint = Paint()

    override fun draw(canvas: Canvas) {
      val b = bounds
      val mid = b.exactCenterY()
      paint.color = top
      canvas.drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), mid, paint)
      paint.color = bottom
      canvas.drawRect(b.left.toFloat(), mid, b.right.toFloat(), b.bottom.toFloat(), paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.OPAQUE
  }
}
