package dev.armbat

import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/**
 * Plays a touch-only game with a controller by turning the controller into
 * touches on the game's own on-screen controls.
 *
 * - Left stick: holds a finger on the movement stick and pushes it.
 * - Right stick: drags a finger across the look area, re-centring it before it
 *   reaches an edge.
 * - Buttons: taps at fixed points of the HUD (fractions of the screen).
 *
 * All synthetic fingers share one event stream (pointer ids 20+), sent through
 * the window like a real touch, so the container maps them like any other.
 */
class GamepadBridge(private val target: () -> View?) {

    /** HUD points for buttons, as fractions of the screen. */
    private val buttons = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to floatArrayOf(0.865f, 0.920f),   // run / sprint
        KeyEvent.KEYCODE_BUTTON_R1 to floatArrayOf(0.952f, 0.877f),  // aim / target
        KeyEvent.KEYCODE_BUTTON_R2 to floatArrayOf(0.952f, 0.877f),
        KeyEvent.KEYCODE_BUTTON_X to floatArrayOf(0.952f, 0.700f),   // action (enter car / pick up)
        KeyEvent.KEYCODE_BUTTON_Y to floatArrayOf(0.865f, 0.700f),
        KeyEvent.KEYCODE_BUTTON_L1 to floatArrayOf(0.050f, 0.090f),  // minimap / map
    )

    private val stickCentre = floatArrayOf(0.115f, 0.80f)
    private val stickRadius = 0.075f
    private val lookStart = floatArrayOf(0.72f, 0.50f)
    private val lookSpeed = 0.020f

    private var lx = 0f
    private var ly = 0f
    private var rx = 0f
    private var ry = 0f

    private class Finger(var x: Float, var y: Float)

    /** Active synthetic fingers by pointer id, in fractions of the screen. */
    private val fingers = LinkedHashMap<Int, Finger>()
    private var downTime = 0L
    private var ticking = false

    private val ID_MOVE = 20
    private val ID_LOOK = 21
    private var nextTapId = 22

    fun onMotion(ev: MotionEvent): Boolean {
        val joystick = ev.isFromSource(InputDevice.SOURCE_JOYSTICK) ||
            ev.isFromSource(InputDevice.SOURCE_GAMEPAD)
        if (!joystick || ev.actionMasked != MotionEvent.ACTION_MOVE) return false
        lx = dead(ev.getAxisValue(MotionEvent.AXIS_X))
        ly = dead(ev.getAxisValue(MotionEvent.AXIS_Y))
        rx = dead(ev.getAxisValue(MotionEvent.AXIS_Z))
        ry = dead(ev.getAxisValue(MotionEvent.AXIS_RZ))
        // Triggers as buttons on pads that report them only as axes.
        val rt = maxOf(ev.getAxisValue(MotionEvent.AXIS_RTRIGGER), ev.getAxisValue(MotionEvent.AXIS_GAS))
        trigger(KeyEvent.KEYCODE_BUTTON_R2, rt > 0.5f)
        schedule()
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        val point = buttons[event.keyCode]
        if (point == null) {
            return false
        }
        if (event.repeatCount != 0) return true
        trigger(event.keyCode, event.action == KeyEvent.ACTION_DOWN)
        return true
    }

    private val held = HashMap<Int, Int>()

    private fun trigger(code: Int, down: Boolean) {
        val point = buttons[code] ?: return
        val id = held[code]
        if (down && id == null) {
            val newId = nextTapId++
            if (nextTapId > 60) nextTapId = 22
            held[code] = newId
            press(newId, point[0], point[1])
        } else if (!down && id != null) {
            held.remove(code)
            release(id)
        }
    }

    private fun dead(v: Float) = if (abs(v) < 0.15f) 0f else v

    private fun schedule() {
        if (ticking) return
        ticking = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            ticking = false
            step()
            if (lx != 0f || ly != 0f || rx != 0f || ry != 0f) schedule()
        }
    }

    private fun step() {
        // Movement: a finger held on the stick, pushed by the left stick.
        if (lx != 0f || ly != 0f) {
            val x = stickCentre[0] + lx * stickRadius
            val y = stickCentre[1] + ly * stickRadius * 1.6f
            if (fingers.containsKey(ID_MOVE)) move(ID_MOVE, x, y) else {
                press(ID_MOVE, stickCentre[0], stickCentre[1])
                move(ID_MOVE, x, y)
            }
        } else if (fingers.containsKey(ID_MOVE)) {
            release(ID_MOVE)
        }
        // Look: a finger dragged by the right stick, re-centred near the edges.
        if (rx != 0f || ry != 0f) {
            val f = fingers[ID_LOOK]
            if (f == null) {
                press(ID_LOOK, lookStart[0], lookStart[1])
            } else {
                val x = f.x + rx * lookSpeed
                val y = f.y + ry * lookSpeed * 1.6f
                if (x < 0.50f || x > 0.98f || y < 0.05f || y > 0.95f) {
                    release(ID_LOOK)
                    press(ID_LOOK, lookStart[0], lookStart[1])
                } else {
                    move(ID_LOOK, x, y)
                }
            }
        } else if (fingers.containsKey(ID_LOOK)) {
            release(ID_LOOK)
        }
    }

    private fun press(id: Int, x: Float, y: Float) {
        val first = fingers.isEmpty()
        fingers[id] = Finger(x, y)
        if (first) downTime = SystemClock.uptimeMillis()
        send(
            if (first) MotionEvent.ACTION_DOWN
            else MotionEvent.ACTION_POINTER_DOWN or (fingers.keys.indexOf(id) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
        )
    }

    private fun move(id: Int, x: Float, y: Float) {
        val f = fingers[id] ?: return
        f.x = x
        f.y = y
        send(MotionEvent.ACTION_MOVE)
    }

    private fun release(id: Int) {
        if (!fingers.containsKey(id)) return
        val last = fingers.size == 1
        send(
            if (last) MotionEvent.ACTION_UP
            else MotionEvent.ACTION_POINTER_UP or (fingers.keys.indexOf(id) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
        )
        fingers.remove(id)
    }

    private fun send(action: Int) {
        val view = target() ?: return
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        if (w <= 0f || h <= 0f || fingers.isEmpty()) return
        val count = fingers.size
        val props = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        var i = 0
        for ((id, f) in fingers) {
            props[i].id = id
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[i].x = f.x * w
            coords[i].y = f.y * h
            coords[i].pressure = 1f
            coords[i].size = 0.1f
            i++
        }
        val ev = MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, count, props, coords,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        runCatching { view.dispatchTouchEvent(ev) }
        ev.recycle()
    }
}
