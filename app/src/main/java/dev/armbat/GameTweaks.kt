package dev.armbat

import android.view.MotionEvent

/**
 * Per-game tuning that lives in the container, so the game's own code stays
 * untouched.
 *
 * A profile is chosen by package name. A game with no profile runs exactly as
 * before: no touch is rewritten and the JIT keeps its accurate floating point.
 */
object GameTweaks {
    data class Profile(
        /** Where the look-around area starts, as a fraction of the guest's width. */
        val lookZoneStart: Float,
        /** How much further the camera turns for the same finger movement. */
        val lookGain: Float,
        /** 0 = raw movement, closer to 1 = smoother but slightly laggier. */
        val lookSmoothing: Float,
        /** Trade exact NaN/rounding behaviour for faster floating point in the JIT. */
        val fastFloat: Boolean,
    )

    private val profiles = mapOf(
        // Gangstar Rio: City of Saints. Left half is the movement stick; a drag
        // on the right half turns the camera, and the buttons there are taps,
        // which the look tuner leaves where they are.
        "com.gameloft.android.ANMP.GloftG4HM" to Profile(
            lookZoneStart = 0.45f,
            lookGain = 1.6f,
            lookSmoothing = 0.35f,
            fastFloat = true,
        ),
    )

    fun forPackage(packageName: String?): Profile? = packageName?.let { profiles[it] }
}

/**
 * Rewrites drags that start in the look-around area: each movement is smoothed
 * and multiplied before the game sees it. A pointer that goes down and up
 * without moving keeps its exact position, so on-screen buttons still work.
 *
 * Works in the guest's own pixels, on an event already mapped into them.
 */
class LookTuner(private val profile: GameTweaks.Profile) {
    private class Track(var lastX: Float, var lastY: Float, var outX: Float, var outY: Float) {
        var velX = 0f
        var velY = 0f
    }

    private val tracks = HashMap<Int, Track>()

    /**
     * Returns a new event with tuned positions, or null when nothing changed
     * (the caller then keeps using its own event). The caller recycles a
     * returned event.
     */
    fun apply(ev: MotionEvent, width: Int, height: Int): MotionEvent? {
        val action = ev.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (action == MotionEvent.ACTION_DOWN) tracks.clear()
                val index = ev.actionIndex
                val x = ev.getX(index)
                if (x >= width * profile.lookZoneStart) {
                    val y = ev.getY(index)
                    tracks[ev.getPointerId(index)] = Track(x, y, x, y)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                tracks.clear()
                return null
            }
        }
        if (tracks.isEmpty()) return null

        val count = ev.pointerCount
        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        for (i in 0 until count) ev.getPointerProperties(i, properties[i])

        // Historical samples first, in order, so a fast swipe is tuned step by
        // step rather than as one jump.
        var batched: MotionEvent? = null
        for (h in 0 until ev.historySize) {
            for (i in 0 until count) {
                ev.getHistoricalPointerCoords(i, h, coords[i])
                tune(properties[i].id, coords[i], width, height)
            }
            if (batched == null) {
                batched = MotionEvent.obtain(
                    ev.downTime, ev.getHistoricalEventTime(h), ev.action, count,
                    properties, coords, ev.metaState, ev.buttonState,
                    ev.xPrecision, ev.yPrecision, ev.deviceId, ev.edgeFlags,
                    ev.source, ev.flags,
                )
            } else {
                batched.addBatch(ev.getHistoricalEventTime(h), coords, ev.metaState)
            }
        }
        for (i in 0 until count) {
            ev.getPointerCoords(i, coords[i])
            tune(properties[i].id, coords[i], width, height)
        }
        val out = if (batched == null) {
            MotionEvent.obtain(
                ev.downTime, ev.eventTime, ev.action, count, properties, coords,
                ev.metaState, ev.buttonState, ev.xPrecision, ev.yPrecision,
                ev.deviceId, ev.edgeFlags, ev.source, ev.flags,
            )
        } else {
            batched.addBatch(ev.eventTime, coords, ev.metaState)
            batched
        }

        when (action) {
            MotionEvent.ACTION_UP -> tracks.clear()
            MotionEvent.ACTION_POINTER_UP -> tracks.remove(ev.getPointerId(ev.actionIndex))
        }
        return out
    }

    private fun tune(id: Int, c: MotionEvent.PointerCoords, width: Int, height: Int) {
        val t = tracks[id] ?: return
        val dx = c.x - t.lastX
        val dy = c.y - t.lastY
        t.lastX = c.x
        t.lastY = c.y
        // Exponential smoothing of each step: the total distance is kept, the
        // jitter of a finger on glass is not.
        val keep = profile.lookSmoothing
        t.velX = t.velX * keep + dx * (1f - keep)
        t.velY = t.velY * keep + dy * (1f - keep)
        t.outX = (t.outX + t.velX * profile.lookGain).coerceIn(0f, width - 1f)
        t.outY = (t.outY + t.velY * profile.lookGain).coerceIn(0f, height - 1f)
        c.x = t.outX
        c.y = t.outY
    }
}
