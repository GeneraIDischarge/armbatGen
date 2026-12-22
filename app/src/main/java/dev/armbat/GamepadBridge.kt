package dev.armbat

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.hardware.input.InputManager
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Controllers for Gangstar Rio: Xbox, PlayStation, Switch and plain Bluetooth or
 * USB pads, and handhelds with a pad built in.
 *
 * In play the sticks, triggers and buttons go straight into the game (see
 * tools/pad): analog walking, steering, gas and camera. The touch buttons are
 * hidden from the moment a pad is connected or used until the screen is touched.
 * In menus the left stick or the d-pad moves a pointer, A taps, B goes back and
 * the right stick scrolls.
 *
 * Both sticks pressed together open the mod menu, which the pad then steers.
 *
 * Switched off by a file named rio_pad_off in the app's files folder.
 */
class GamepadBridge(
    private val activity: Activity,
    private val mods: () -> ModMenu?,
    private val back: () -> Boolean,
) {

    private companion object {
        const val A = 1; const val B = 2; const val X = 4; const val Y = 8
        const val LB = 16; const val RB = 32; const val L3 = 64; const val R3 = 128
        const val UP = 256; const val DOWN = 512; const val LEFT = 1024; const val RIGHT = 2048
        const val SELECT = 4096
        const val START = 1 shl 16; const val L2 = 1 shl 17; const val R2 = 1 shl 18
        const val DPAD = UP or DOWN or LEFT or RIGHT
        const val TURN = 200f      // degrees a second at full stick, sideways
        const val TILT = 105f      // and up and down
    }

    private val off by lazy { File(activity.filesDir, "rio_pad_off").exists() }
    private var on = false
    private var play = 0
    private var keys = 0
    private var hat = 0
    private var lx = 0f; private var ly = 0f; private var rx = 0f; private var ry = 0f
    private var lt = 0f; private var rt = 0f
    private var ticking = false
    private var lastTick = 0L
    private var nextStep = 0L

    private val codes = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to A, KeyEvent.KEYCODE_BUTTON_B to B,
        KeyEvent.KEYCODE_BUTTON_X to X, KeyEvent.KEYCODE_BUTTON_Y to Y,
        KeyEvent.KEYCODE_BUTTON_L1 to LB, KeyEvent.KEYCODE_BUTTON_R1 to RB,
        KeyEvent.KEYCODE_BUTTON_L2 to L2, KeyEvent.KEYCODE_BUTTON_R2 to R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL to L3, KeyEvent.KEYCODE_BUTTON_THUMBR to R3,
        KeyEvent.KEYCODE_BUTTON_SELECT to SELECT, KeyEvent.KEYCODE_BUTTON_START to START,
        KeyEvent.KEYCODE_BUTTON_MODE to START, KeyEvent.KEYCODE_MENU to START,
        KeyEvent.KEYCODE_DPAD_UP to UP, KeyEvent.KEYCODE_DPAD_DOWN to DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT to LEFT, KeyEvent.KEYCODE_DPAD_RIGHT to RIGHT,
        KeyEvent.KEYCODE_DPAD_CENTER to A, KeyEvent.KEYCODE_BACK to B,
        // Pads Android has no layout for number their buttons in the DirectInput order.
        KeyEvent.KEYCODE_BUTTON_1 to X, KeyEvent.KEYCODE_BUTTON_2 to A,
        KeyEvent.KEYCODE_BUTTON_3 to B, KeyEvent.KEYCODE_BUTTON_4 to Y,
        KeyEvent.KEYCODE_BUTTON_5 to LB, KeyEvent.KEYCODE_BUTTON_6 to RB,
        KeyEvent.KEYCODE_BUTTON_7 to L2, KeyEvent.KEYCODE_BUTTON_8 to R2,
        KeyEvent.KEYCODE_BUTTON_9 to SELECT, KeyEvent.KEYCODE_BUTTON_10 to START,
        KeyEvent.KEYCODE_BUTTON_11 to L3, KeyEvent.KEYCODE_BUTTON_12 to R3,
    )

    private fun isPad(device: InputDevice?): Boolean = device != null && !device.isVirtual &&
        (device.supportsSource(InputDevice.SOURCE_GAMEPAD) || device.supportsSource(InputDevice.SOURCE_JOYSTICK))

    // ---- coming and going ----

    private val devices = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id: Int) {
            val device = InputDevice.getDevice(id)
            if (isPad(device) && device!!.isExternal) {
                ArmbatLog.i("RioPad", "connected: ${device.name} (${device.vendorId}:${device.productId})")
                use()
            }
        }
        override fun onInputDeviceChanged(id: Int) = Unit
        override fun onInputDeviceRemoved(id: Int) {
            if (on && InputDevice.getDeviceIds().none { isPad(InputDevice.getDevice(it)) }) {
                ArmbatLog.i("RioPad", "disconnected")
                leave()
            }
        }
    }

    fun start() {
        if (off) return
        activity.getSystemService(InputManager::class.java)?.registerInputDeviceListener(devices, null)
        InputDevice.getDeviceIds().forEach { devices.onInputDeviceAdded(it) }
    }

    private fun use() {
        if (off) return
        on = true
        push()
        schedule()
    }

    /** The touch buttons come back. */
    private fun leave() {
        release()
        on = false
        push()
        pointer?.visibility = View.GONE
    }

    /** Lets go of everything, for when the game leaves the screen. */
    fun release() {
        keys = 0; hat = 0
        lx = 0f; ly = 0f; rx = 0f; ry = 0f; lt = 0f; rt = 0f
        lift()
        if (on) push()
    }

    /** A touch by a real finger. */
    fun onTouch() {
        if (on && !sending) leave()
    }

    // ---- what the pad does ----

    fun onMotion(ev: MotionEvent): Boolean {
        if (off || !ev.isFromSource(InputDevice.SOURCE_CLASS_JOYSTICK) || ev.actionMasked != MotionEvent.ACTION_MOVE) return false
        val device = ev.device
        fun has(axis: Int) = device?.getMotionRange(axis, ev.source) != null
        stick(ev.getAxisValue(MotionEvent.AXIS_X), ev.getAxisValue(MotionEvent.AXIS_Y)) { x, y -> lx = x; ly = y }
        val named = has(MotionEvent.AXIS_LTRIGGER) || has(MotionEvent.AXIS_BRAKE) || has(MotionEvent.AXIS_GAS)
        var left = maxOf(ev.getAxisValue(MotionEvent.AXIS_LTRIGGER), ev.getAxisValue(MotionEvent.AXIS_BRAKE))
        var right = maxOf(ev.getAxisValue(MotionEvent.AXIS_RTRIGGER), ev.getAxisValue(MotionEvent.AXIS_GAS))
        if (!has(MotionEvent.AXIS_Z) && has(MotionEvent.AXIS_RX)) {
            look(ev.getAxisValue(MotionEvent.AXIS_RX), ev.getAxisValue(MotionEvent.AXIS_RY))
        } else {
            look(ev.getAxisValue(MotionEvent.AXIS_Z), ev.getAxisValue(MotionEvent.AXIS_RZ))
            // Some pads have their triggers on RX and RY, resting at -1.
            if (!named && has(MotionEvent.AXIS_RX) && has(MotionEvent.AXIS_RY)) {
                val low = device?.getMotionRange(MotionEvent.AXIS_RX, ev.source)?.min ?: 0f
                fun level(v: Float) = if (low < -0.5f) (if (v == 0f) 0f else (v + 1f) / 2f) else v
                left = level(ev.getAxisValue(MotionEvent.AXIS_RX))
                right = level(ev.getAxisValue(MotionEvent.AXIS_RY))
            }
        }
        lt = if (left < 0.06f) 0f else left.coerceAtMost(1f)
        rt = if (right < 0.06f) 0f else right.coerceAtMost(1f)
        val hx = ev.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hy = ev.getAxisValue(MotionEvent.AXIS_HAT_Y)
        val before = all()
        hat = (if (hx < -0.5f) LEFT else if (hx > 0.5f) RIGHT else 0) or (if (hy < -0.5f) UP else if (hy > 0.5f) DOWN else 0)
        if (!on && (lx != 0f || ly != 0f || rx != 0f || ry != 0f || lt > 0.2f || rt > 0.2f || hat != 0)) use()
        changed(before)
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        if (off || !isPad(event.device)) return false
        // Volume and power keys of a handheld share the pad's device on some models.
        val bit = codes[event.keyCode] ?: return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK && !event.isFromSource(InputDevice.SOURCE_GAMEPAD)) return false
        if (event.repeatCount != 0) return true
        if (!on) use()
        val before = all()
        keys = if (event.action == KeyEvent.ACTION_DOWN) keys or bit else keys and bit.inv()
        changed(before)
        return true
    }

    /** Buttons that are down, the triggers counted as buttons too. */
    private fun all(): Int = keys or hat or (if (lt > 0.4f) L2 else 0) or (if (rt > 0.4f) R2 else 0)

    private fun changed(before: Int) {
        val now = all()
        val pressed = now and before.inv()
        val released = before and now.inv()
        val menu = mods()
        if (menu != null && pressed and (L3 or R3) != 0 && now and L3 != 0 && now and R3 != 0) {
            lift(); menu.toggleOpen(); push(); schedule()
            return
        }
        if (menu != null && menu.isOpen) {
            if (pressed and (B or START) != 0) menu.back() else menu.pad(
                (if (pressed and DOWN != 0) 1 else 0) - (if (pressed and UP != 0) 1 else 0),
                (if (pressed and (RB or RIGHT) != 0) 1 else 0) - (if (pressed and (LB or LEFT) != 0) 1 else 0),
                pressed and A != 0, pressed and X != 0,
            )
            push(); schedule()
            return
        }
        if (menu != null && menu.inCamera) {
            if (pressed and (B or START) != 0) menu.back()
            push(); schedule()
            return
        }
        if (menu != null && menu.flying) {
            if (pressed and B != 0) menu.back()
            push(); schedule()
            return
        }
        if (pressed and START != 0) back()
        if (play and 1 == 0) {
            if (pressed and B != 0) back()
            if (pressed and A != 0) touch(px, py)
            if (released and A != 0) lift()
        } else if (play and 6 == 0) {
            // Aim: a short tap on what is in the middle of the picture locks on or lets go.
            if (pressed and L2 != 0) touch(0.5f, 0.44f)
            if (released and L2 != 0) lift()
        }
        push()
        schedule()
    }

    private fun stick(x: Float, y: Float, set: (Float, Float) -> Unit) {
        val m = sqrt(x * x + y * y)
        if (m < 0.16f) return set(0f, 0f)
        val k = ((m - 0.16f) / 0.80f).coerceAtMost(1f) / m
        set(x * k, y * k)
    }

    private fun look(x: Float, y: Float) = stick(x, y) { a, b ->
        val m = sqrt(a * a + b * b)      // fine near the middle, fast at the edge
        rx = a * (0.35f + 0.65f * m); ry = b * (0.35f + 0.65f * m)
    }

    private fun push() {
        // Digital triggers count in full.
        val gas = if (keys and R2 != 0 && rt == 0f) 1f else rt
        val brake = if (keys and L2 != 0 && lt == 0f) 1f else lt
        val menu = mods()
        val busy = menu != null && (menu.isOpen || menu.inCamera)      // the pad steers the menu or its camera, not the player
        if (busy && menu!!.inCamera) menu.fly(lx, ly, rx, ry, brake, gas)
        val speed = menu?.padCamera ?: 1f
        val flying = !busy && on && menu?.flying == true
        if (flying) menu!!.flyMe(lx, ly, brake, gas)
        play = runCatching {
            if (busy) GuestNatives.rioPad(on, 0f, 0f, 0f, 0f, 0f, 0f, 0)
            else if (flying) GuestNatives.rioPad(on, 0f, 0f, rx * TURN * speed, ry * TILT * speed, 0f, 0f, 0)
            else GuestNatives.rioPad(on, lx, ly, rx * TURN * speed, ry * TILT * speed, brake, gas, (keys or hat) and 0x1fff)
        }.getOrDefault(play)
    }

    // ---- the pointer in menus ----

    private var px = 0.5f
    private var py = 0.5f
    private var pointer: PointerView? = null
    private var scrolling = false

    private class PointerView(context: Context) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD0FFD000.toInt() }
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f * resources.displayMetrics.density
        }
        override fun onDraw(canvas: Canvas) {
            val r = width / 2f
            canvas.drawCircle(r, r, r * 0.62f, fill)
            canvas.drawCircle(r, r, r * 0.62f, rim)
        }
    }

    private fun showPointer(root: View) {
        val size = (26 * root.resources.displayMetrics.density).toInt()
        val view = pointer ?: PointerView(activity).also {
            it.isClickable = false
            activity.addContentView(it, ViewGroup.LayoutParams(size, size))
            it.elevation = 100f
            pointer = it
        }
        view.visibility = View.VISIBLE
        view.translationX = px * root.width - size / 2f
        view.translationY = py * root.height - size / 2f
    }

    private fun schedule() {
        if (ticking || !on) return
        ticking = true
        lastTick = 0L
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(now: Long) {
            if (!on) { ticking = false; return }
            val dt = if (lastTick == 0L) 0f else ((now - lastTick) / 1e9f).coerceAtMost(0.05f)
            lastTick = now
            val was = play
            push()
            val root = activity.window?.decorView
            val menu = mods()
            if (menu != null && menu.isOpen) {
                pointer?.visibility = View.GONE
                val way = if (ly > 0.5f) 1 else if (ly < -0.5f) -1 else 0
                if (way == 0) nextStep = 0L else if (now >= nextStep) {
                    nextStep = now + (if (nextStep == 0L) 350_000_000L else 130_000_000L)
                    menu.pad(way, 0, false, false)
                }
            } else if (root != null && root.width > 0) {
                if (play and 1 == 0) {
                    if (was and 1 != 0) lift()
                    menu(root, dt)
                } else {
                    if (was and 1 == 0) { lift(); scrolling = false }
                    pointer?.visibility = View.GONE
                }
            }
            // Runs while a pad is in use: it is also how a menu opening is noticed.
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun menu(root: View, dt: Float) {
        val held = keys or hat
        var dx = lx * sqrt(abs(lx)) ; var dy = ly * sqrt(abs(ly))
        if (held and DPAD != 0) {
            if (held and LEFT != 0) dx = -0.45f
            if (held and RIGHT != 0) dx = 0.45f
            if (held and UP != 0) dy = -0.45f
            if (held and DOWN != 0) dy = 0.45f
        }
        if (dx != 0f || dy != 0f) {
            px = (px + dx * dt * 0.75f).coerceIn(0.01f, 0.99f)
            py = (py + dy * dt * 0.75f * root.width / root.height).coerceIn(0.01f, 0.99f)
            if (finger != null && !scrolling) move(px, py)
        }
        showPointer(root)
        if (rx != 0f || ry != 0f) {
            val f = finger
            if (f == null) { scrolling = true; touch(px, py) } else if (scrolling) {
                val x = f[0] - rx * dt * 0.9f
                val y = f[1] - ry * dt * 0.9f * root.width / root.height
                if (x < 0.02f || x > 0.98f || y < 0.02f || y > 0.98f) lift() else move(x, y)
            }
        } else if (scrolling) { scrolling = false; lift() }
    }

    // ---- one finger, sent through the window like a real touch ----

    private var finger: FloatArray? = null
    private var downTime = 0L
    private var sending = false

    private fun touch(x: Float, y: Float) {
        if (finger != null) lift()
        finger = floatArrayOf(x, y)
        downTime = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN)
    }

    private fun move(x: Float, y: Float) {
        finger?.let { it[0] = x; it[1] = y; send(MotionEvent.ACTION_MOVE) }
    }

    private fun lift() {
        if (finger == null) return
        send(MotionEvent.ACTION_UP)
        finger = null
    }

    private fun send(action: Int) {
        val f = finger ?: return
        val root = activity.window?.decorView ?: return
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, f[0] * root.width, f[1] * root.height, 0)
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        sending = true
        runCatching { root.dispatchTouchEvent(ev) }
        sending = false
        ev.recycle()
    }
}
