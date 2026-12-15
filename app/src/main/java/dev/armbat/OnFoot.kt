package dev.armbat

/**
 * Gangstar Rio: whether the player is on foot, from a heartbeat the patched
 * game bumps every frame its own analog stick is active (AnalogStick::update).
 * The floating stick only takes left-side touches while this is true, so the
 * vehicle steering controls receive their touches untouched.
 */
object OnFoot {
    private const val LIBRARY = "libgl2jni.so"
    private const val HEARTBEAT = 0x1086f14
    private const val STICK_RADIUS = 0x1086f18

    /** The game stick's full-tilt radius in pixels, published by the patched game. */
    @Volatile
    var stickRadius = 0
        private set

    @Volatile
    var active = true
        private set

    private var thread: Thread? = null

    @Synchronized
    fun start() {
        if (thread != null) return
        thread = Thread({
            var last = 0
            var idle = 0
            var everBeat = false
            var reads = 0
            while (!Thread.currentThread().isInterrupted) {
                val now = runCatching { GuestNatives.peekModule32(LIBRARY, HEARTBEAT) }.getOrDefault(0)
                val radius = runCatching { GuestNatives.peekModule32(LIBRARY, STICK_RADIUS) }.getOrDefault(0)
                if (radius in 5..4000) stickRadius = radius
                if (now != last) {
                    idle = 0
                    everBeat = true
                    active = true
                } else if (++idle >= 3) {
                    // ~150 ms without a beat: the stick is hidden (vehicle, menu).
                    // A heartbeat that never moved means it cannot be read at all:
                    // then the floating stick stays on rather than never engaging.
                    active = !everBeat
                }
                if (++reads % 100 == 0) {
                    ArmbatLog.i("RioStick", "onfoot=$active beat=$now radius=$stickRadius everBeat=$everBeat")
                }
                last = now
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "rio-onfoot").apply { isDaemon = true; start() }
    }
}
