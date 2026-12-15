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
            while (!Thread.currentThread().isInterrupted) {
                val now = runCatching { GuestNatives.peekModule32(LIBRARY, HEARTBEAT) }.getOrDefault(0)
                if (now != last) {
                    idle = 0
                    active = true
                } else if (++idle >= 3) {
                    // ~150 ms without a beat: the stick is hidden (vehicle, menu).
                    active = false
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
