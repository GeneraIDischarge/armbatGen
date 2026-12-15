package dev.armbat

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.PopupWindow

/**
 * A floating movement stick drawn over the game: invisible until a finger on
 * the left side starts dragging, then a ring where the finger landed and a knob
 * that follows it. Drawn in its own non-touchable window so it sits above the
 * game's surface and never takes a touch away from the game.
 */
object StickOverlay {
    private class StickView(context: Context) : View(context) {
        var visible = false
        var baseX = 0f
        var baseY = 0f
        var knobX = 0f
        var knobY = 0f
        private val density = context.resources.displayMetrics.density
        // Scales with the screen: 9% of the short side, never smaller than 44 dp
        // 64 dp, so it is thumb-sized on a phone and properly big on a tablet.
        private val ringRadius = run {
            val m = context.resources.displayMetrics
            maxOf(44f * density, minOf(m.widthPixels, m.heightPixels) * STICK_RING_FRACTION)
        }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(3f * density, ringRadius * 0.05f)
            color = Color.argb(150, 255, 255, 255)
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(45, 255, 255, 255)
        }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(170, 255, 255, 255)
        }

        override fun onDraw(canvas: Canvas) {
            if (!visible) return
            val radius = ringRadius
            canvas.drawCircle(baseX, baseY, radius, fill)
            canvas.drawCircle(baseX, baseY, radius, ring)
            // Keep the knob inside the ring however far the finger travels.
            var dx = knobX - baseX
            var dy = knobY - baseY
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            if (distance > radius) {
                dx = dx / distance * radius
                dy = dy / distance * radius
            }
            canvas.drawCircle(baseX + dx, baseY + dy, radius * 0.43f, knob)
        }
    }

    private var popup: PopupWindow? = null
    private var view: StickView? = null

    fun attach(activity: Activity) {
        if (popup != null) return
        runCatching {
            val stick = StickView(activity)
            val window = PopupWindow(
                stick,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                false,
            )
            window.isTouchable = false
            window.isClippingEnabled = false
            window.showAtLocation(activity.window.decorView, Gravity.TOP or Gravity.START, 0, 0)
            popup = window
            view = stick
        }.onFailure { ArmbatLog.w("StickOverlay", "attach: $it") }
    }

    fun detach() {
        runCatching { popup?.dismiss() }
        popup = null
        view = null
    }

    /** Shows the stick with its base and knob in screen pixels. */
    fun update(baseX: Float, baseY: Float, x: Float, y: Float) {
        val stick = view ?: return
        // The popup is placed at the window's origin; screen and window agree
        // for the full-screen game window.
        stick.visible = true
        stick.baseX = baseX
        stick.baseY = baseY
        stick.knobX = x
        stick.knobY = y
        stick.invalidate()
    }

    fun hide() {
        val stick = view ?: return
        if (!stick.visible) return
        stick.visible = false
        stick.invalidate()
    }
}
