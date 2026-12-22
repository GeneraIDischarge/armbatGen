package dev.armbat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * The mod menu of Gangstar Rio: one small black panel with a short list. The game runs on
 * behind it and keeps its own touch controls beside it (the window never takes the focus, so
 * the game does not open its pause menu either). What a line does happens inside the game
 * (tools/mod/mod.c): the menu only sends numbers. Every switch starts off after a launch.
 */
class ModMenu(private val activity: Activity, private val host: Host) {

    /** What the menu needs from the activity around it. */
    interface Host {
        fun toast(text: String)
        fun tune(line: String)
        fun restart()
        fun shareLog()
        fun screenTests()
        fun frameRate(rate: Int?)
    }

    private companion object {
        const val GOD = 1; const val AMMO = 2; const val CASH = 4; const val LOCKW = 8; const val NOCOPS = 16; const val TOUGH = 32
        const val NITRO = 64; const val STOP = 128; const val FREECAM = 256; const val NOHUD = 512; const val HIDDEN = 1024
        const val FROZEN = 2048; const val FPS = 4096; const val GUARDGOD = 8192
        const val GREEN = 0xFF22C51E.toInt(); const val PANEL = 0xE6000000.toInt(); const val DARK = 0xFF101010.toInt()
        const val DIM = 0xFF9A9A9A.toInt(); const val RED = 0xFFFF3B30.toInt()
    }

    /** One line. value: what stands at the right; null = an arrow (page) or nothing (does something). */
    private class Item(
        val icon: String, val name: String, val page: Page? = null, val value: (() -> String)? = null,
        val red: Boolean = false, val ask: Boolean = false, val run: () -> Unit = {},
    )
    private class Page(val icon: String, val name: String, val items: () -> List<Item>) { var at = 0 }

    private val prefs = activity.getSharedPreferences("rio_menu", Context.MODE_PRIVATE)
    private val density = activity.resources.displayMetrics.density
    private val ui = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * density * prefs.getFloat("size2", 1f)).toInt()

    private var on = 0
    private var run = 1f; private var slow = 1f; private var clock = 1f
    private var move = floatArrayOf(0f, 0f, 0f); private var look = floatArrayOf(0f, 0f)
    private val picked = HashMap<String, Int>()
    private var guardLimit = 6
    private var savedOnce = false
    private var confirming: Item? = null
    private var confirmName = ""

    private var popup: PopupWindow? = null
    private var camera: PopupWindow? = null
    private val pages = ArrayList<Page>()
    private var rows: List<Pair<Item, LinearLayout>> = emptyList()
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var title: TextView
    private lateinit var titleIcon: TextView
    private lateinit var status: TextView
    private val info = IntArray(12)

    val isOpen get() = popup != null
    val inCamera get() = camera != null
    private val here get() = pages.last()

    // ---- to and from the game ----

    private fun push() {
        runCatching {
            GuestNatives.rioMenuSet(on, floatArrayOf(run, slow, clock, move[0], move[1], move[2], look[0], look[1]))
        }.onFailure { ArmbatLog.w("RioMenu", "set: $it") }
    }

    private fun read(): Boolean {
        runCatching { GuestNatives.rioMenuInfo(info) }
        return info[0] != 0
    }

    private fun send(id: Int, a: Float = 0f, b: Float = 0f, c: Float = 0f, name: String? = null, done: String) {
        if (!read()) return host.toast("Continue your game first")
        saveFirst()
        val before = info[9]
        runCatching { GuestNatives.rioMenuCommand(id, a, b, c, name) }.onFailure { return host.toast("Did not work: $it") }
        // The game answers on one of its next pictures.
        var tries = 0
        val check = object : Runnable {
            override fun run() {
                read()
                if (info[9] != before) {
                    val text = when (info[1]) {
                        1 -> done
                        3 -> "Go outside first"
                        4 -> "Nothing found near you"
                        5 -> "Get out of your vehicle first"
                        6 -> "Get in a vehicle first"
                        7 -> "You have $guardLimit bodyguards, raise the limit for more"
                        else -> "The game does not have this right now"
                    }
                    ArmbatLog.i("RioMenu", "command $id ${name ?: ""} -> ${info[1]}")
                    host.toast(text)
                } else if (++tries < 40) ui.postDelayed(this, 50) else host.toast("No answer from the game")
            }
        }
        ui.postDelayed(check, 50)
    }

    // ---- the save ----

    private fun saves(): List<File> = activity.filesDir.walkTopDown().onEnter { it.name != "mod_backup" }
        .filter { it.isFile && it.name.endsWith(".sav") }.toList()

    private fun backup(folder: String): Int {
        val to = File(activity.filesDir, "mod_backup/$folder").apply { deleteRecursively(); mkdirs() }
        var n = 0
        val index = JSONArray()
        for (file in saves()) runCatching {
            if (file.length() == 0L) return@runCatching
            file.copyTo(File(to, "$n.sav"), true)
            index.put(file.relativeTo(activity.filesDir).path)
            n++
        }
        File(to, "index.json").writeText(index.toString())
        ArmbatLog.i("RioMenu", "save backup $folder: $n files")
        return n
    }

    /** Before the first cheat of a launch: the save as it was. */
    private fun saveFirst() {
        if (savedOnce) return
        savedOnce = true
        runCatching { backup("before") }.onFailure { ArmbatLog.w("RioMenu", "backup: $it") }
    }

    private fun restore(folder: String) {
        val from = File(activity.filesDir, "mod_backup/$folder")
        runCatching {
            val index = JSONArray(File(from, "index.json").readText())
            require(index.length() > 0) { "empty" }
            for (i in 0 until index.length()) File(from, "$i.sav").copyTo(File(activity.filesDir, index.getString(i)), true)
        }.onSuccess { host.toast("Save put back, restarting"); host.restart() }
            .onFailure { host.toast("No backup there yet") }
    }

    // ---- what a line can be ----

    private fun toggle(bit: Int, set: Boolean = on and bit == 0) {
        if (set && !read()) return host.toast("Continue your game first")
        saveFirst()
        on = if (set) on or bit else on and bit.inv()
        push()
        badge()
        if (bit == FREECAM) if (set) openCamera() else closeCamera()
    }

    private fun switch(icon: String, name: String, bit: Int) = Item(icon, name, value = { if (on and bit != 0) "ON" else "OFF" }) { toggle(bit) }

    /** Every tap goes to the next value. */
    private fun cycle(icon: String, name: String, options: List<Pair<String, Float>>, start: Int = 0, pick: (Float) -> Unit) =
        Item(icon, name, value = { options[picked[name] ?: start].first }) {
            val next = ((picked[name] ?: start) + 1) % options.size
            picked[name] = next
            pick(options[next].second)
            badge()
        }

    private fun open(icon: String, name: String, items: () -> List<Item>) = Item(icon, name, page = Page(icon, name, items))

    private fun allOff() {
        on = 0; run = 1f; slow = 1f; clock = 1f
        picked.keys.removeAll { it != "Max bodyguards" }
        closeCamera()
        push()
        badge()
        host.toast("Everything is off")
    }

    private fun drive(name: String, code: String) = Item("🚗", name) { send(11, name = code, done = "$name: you are in") }

    private fun group(icon: String, name: String, entries: List<Pair<String, String>>, make: (String, String) -> Item) =
        open(icon, name) { entries.map { make(it.first, it.second) } }

    private fun guard(name: String, code: String, times: Int = 1) = Item("👤", if (times > 1) "$name x$times" else name) {
        for (i in 0 until times) ui.postDelayed({ send(22, guardLimit.toFloat(), name = code, done = "$name is with you") }, i * 500L)
    }

    private fun teleport(name: String, x: Float, y: Float, z: Float) = Item("📍", name) { send(31, x, y, z, done = name) }

    private fun myPlaces(): List<Item> {
        val all = JSONArray(prefs.getString("places", "[]"))
        fun keep() = prefs.edit().putString("places", all.toString()).apply()
        val items = arrayListOf(Item("➕", "Save this place") {
            if (!read()) return@Item host.toast("Continue your game first")
            all.put(JSONObject().put("n", "Place ${all.length() + 1}").put("x", number(2)).put("y", number(3)).put("z", number(4)))
            keep()
        })
        for (i in 0 until all.length()) {
            val p = all.getJSONObject(i)
            items += teleport(p.getString("n"), p.getDouble("x").toFloat(), p.getDouble("y").toFloat(), p.getDouble("z").toFloat() + 30f)
        }
        if (all.length() > 0) items += Item("🗑", "Delete the last one", red = true, ask = true) { all.remove(all.length() - 1); keep() }
        return items
    }

    // ---- what is in it ----

    private val main = Page("🔧", "MOD MENU") {
        listOf(
            open("👤", "Player") { listOf(
                switch("🛡", "God mode", GOD),
                Item("➕", "Heal") { send(1, done = "Full health and armour") },
                cycle("🏃", "Run speed", listOf("1x" to 1f, "1.5x" to 1.5f, "2x" to 2f, "3x" to 3f)) { run = it; push() },
                switch("👻", "Invisible", HIDDEN),
                Item("🚀", "Jetpack") { send(11, name = "Jetpack", done = "Fly!") },
                switch("💰", "Endless money", CASH),
                Item("💵", "Add R$ 1,000,000") { send(2, 1000000f, done = "R$ 1,000,000 added") },
                Item("⭐", "Level up") { send(3, 1f, done = "Level up") },
                Item("🎓", "Add 5 skill points") { send(4, 5f, done = "5 skill points added") },
                Item("👕", "All clothes") { send(5, done = "All clothes are in your wardrobe") },
            ) },
            open("🔫", "Weapons") { listOf(
                Item("🔫", "Give all weapons") { send(6, done = "All weapons are yours") },
                switch("∞", "Endless ammo", AMMO),
            ) + ModMenuData.weapons.map { (name, items) -> group("🔫", name, items) { n, code -> Item("🔫", n) { send(7, name = code, done = "$n in your hands") } } } },
            open("🚗", "Vehicles") { ModMenuData.vehicles.map { (name, items) -> group("🚗", name, items, ::drive) } + listOf(
                switch("🛡", "Unbreakable", TOUGH),
                switch("🔥", "Endless nitro", NITRO),
                Item("🔥", "Nitro") { send(14, done = "Nitro") },
                Item("»", "Speed boost") { send(16, 1.6f, done = "Whoosh") },
                Item("🔧", "Repair") { send(12, done = "Good as new") },
                Item("↻", "Flip upright") { send(15, done = "Upright again") },
            ) },
            open("🛡", "Bodyguards") { ModMenuData.guards.map { guard(it.first, it.second) } + listOf(
                guard("SWAT team", "SWAT", 4),
                cycle("👥", "Max bodyguards", listOf("6" to 6f, "10" to 10f, "15" to 15f, "3" to 3f)) { guardLimit = it.toInt() },
                switch("🛡", "They never die", GUARDGOD),
                Item("🗑", "Dismiss all", red = true) { send(26, done = "All gone") },
            ) },
            open("🚓", "Police") { listOf(
                switch("🚫", "Never wanted", NOCOPS),
                Item("🗑", "Clear stars") { send(20, 0f, done = "Police are gone") },
            ) + (1..5).map { n -> Item("⭐", "$n star${if (n > 1) "s" else ""}") { send(20, n.toFloat(), done = "$n stars") } } +
                switch("🔒", "Keep my stars", LOCKW) },
            open("📍", "Teleport") { listOf(open("⭐", "My places") { myPlaces() }) +
                ModMenuData.places.map { (name, items) -> open("📍", name) { items.map { teleport(it.name, it.x, it.y, it.z + 30f) } } } },
            open("🌙", "World") { listOf(
                Item("☀", "Morning") { send(30, 7f, done = "07:00") },
                Item("🌞", "Midday") { send(30, 12f, done = "12:00") },
                Item("⛅", "Evening") { send(30, 18f, done = "18:00") },
                Item("🌙", "Night") { send(30, 23f, done = "23:00") },
                switch("⌛", "Stop the clock", STOP),
                cycle("⏱", "Game speed", listOf("1x" to 1f, "0.5x" to 0.5f, "0.25x" to 0.25f, "1.5x" to 1.5f)) { slow = it; push() },
                Item("🏃", "Everyone panics") { send(25, done = "Panic!") },
                Item("💥", "Blow up cars near me") { send(24, done = "Boom") },
                Item("🗑", "Remove cars near me", red = true) { send(23, done = "Streets are clear") },
            ) },
            open("🎬", "Missions") { listOf(
                Item("»", "Next checkpoint") { send(41, done = "You are there") },
                Item("🗑", "Stop this mission", red = true, ask = true) { send(42, done = "Mission stopped") },
            ) + ModMenuData.missions.map { (name, items) -> open("🎬", name) {
                items.map { (n, id) -> Item("►", n, ask = true) { backup("mission"); send(40, id.toFloat(), done = n) } }
            } } },
            open("⚙", "Settings") { listOf(
                switch("🎥", "Free camera", FREECAM),
                switch("👁", "Hide game buttons", NOHUD),
                switch("🎯", "Show fps", FPS),
                cycle("📱", "Frame rate", listOf("Auto" to 0f, "60" to 60f, "30" to 30f)) { host.frameRate(if (it == 0f) null else it.toInt()) },
                Item("📐", "Menu size", value = { if (prefs.getFloat("size2", 1f) > 1f) "Big" else "Normal" }) {
                    prefs.edit().putFloat("size2", if (prefs.getFloat("size2", 1f) > 1f) 1f else 1.25f).apply(); reopen()
                },
                Item("💾", "Save game") { send(43, done = "Saved") },
                Item("↻", "Undo cheats, old save", ask = true) { restore("before") },
                Item("📤", "Share log") { close(); host.shareLog() },
                Item("↻", "Restart game", ask = true) { host.restart() },
            ) },
            Item("🗑", "Turn everything off", red = true) { allOff() },
        )
    }

    private var photo = false
    val padCamera get() = prefs.getFloat("padcam", 1f)
    private fun number(i: Int) = Float.fromBits(info[i])
    private fun hour(): String { val h = number(5); return String.format(Locale.US, "%02d:%02d", h.toInt(), ((h - h.toInt()) * 60).toInt()) }

    // ---- the window ----

    fun toggleOpen() { if (isOpen) close() else { if (inCamera) toggle(FREECAM, false); open() } }

    private fun reopen() { ui.post { close(); open() } }

    fun open() {
        if (isOpen || activity.isFinishing) return
        if (pages.isEmpty()) pages += main
        val window = PopupWindow(build(), dp(290), ViewGroup.LayoutParams.WRAP_CONTENT, false)
        window.isTouchable = true
        window.isOutsideTouchable = false
        window.isClippingEnabled = false
        popup = window
        show()
        runCatching { window.showAtLocation(activity.window.decorView, Gravity.TOP or Gravity.START, dp(12), dp(12)) }
            .onFailure { ArmbatLog.w("RioMenu", "open: $it"); popup = null; return }
        ui.post(beat)
        ArmbatLog.i("RioMenu", "opened")
    }

    fun close() {
        runCatching { popup?.dismiss() }
        popup = null
        confirming = null
    }

    fun destroy() { close(); runCatching { camera?.dismiss() }; camera = null; runCatching { mark?.dismiss() }; mark = null }

    private val beat = object : Runnable {
        override fun run() {
            if (!isOpen) return
            foot()
            ui.postDelayed(this, 500)
        }
    }

    private fun foot() {
        status.text = if (read()) "${hour()}    Bodyguards: ${info[8]}    ${if (info[7] > 0) "★".repeat(info[7].coerceIn(0, 5)) else "No police"}"
        else "Continue your game first"
    }

    private fun count() = Integer.bitCount(on) + (if (run != 1f) 1 else 0) + (if (slow != 1f) 1 else 0) + (if (clock != 1f) 1 else 0)

    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(activity).apply {
        this.text = text; textSize = size * prefs.getFloat("size2", 1f); setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
        isSingleLine = true
    }

    /** An emoji as a flat sign in one colour. */
    private fun sign(view: TextView, color: Int) {
        val r = Color.red(color).toFloat(); val g = Color.green(color).toFloat(); val b = Color.blue(color).toFloat()
        view.setLayerType(View.LAYER_TYPE_HARDWARE, Paint().apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(0f, 0f, 0f, 0f, r, 0f, 0f, 0f, 0f, g, 0f, 0f, 0f, 0f, b, 0f, 0f, 0f, 1f, 0f)))
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun build(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(PANEL); cornerRadius = dp(10).toFloat(); setStroke(maxOf(1, dp(1)), 0xFF2A2A2A.toInt()) }
            setOnTouchListener { _, _ -> true }
        }
        val top = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(10), dp(6), dp(10)) }
        titleIcon = label("", 17f).apply { sign(this, GREEN) }
        top.addView(titleIcon, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
        title = label("", 17f, GREEN, true)
        top.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(label("✕", 17f, Color.WHITE, true).apply { setPadding(dp(14), dp(4), dp(12), dp(4)); setOnClickListener { close() } })
        root.addView(top)
        root.addView(View(activity).apply { setBackgroundColor(0xFF2A2A2A.toInt()) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxOf(1, dp(1))))
        list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        // The game's stick stays free below the panel.
        val tallest = (activity.window.decorView.height * 0.56f).toInt()
        scroll = object : ScrollView(activity) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(tallest, MeasureSpec.AT_MOST))
        }.apply { addView(list); isVerticalScrollBarEnabled = true }
        root.addView(scroll)
        status = label("", 12f, GREEN).apply { setPadding(dp(14), dp(8), dp(14), dp(9)) }
        root.addView(status)
        return root
    }

    private fun show() {
        if (!isOpen) return
        list.removeAllViews()
        val page = here
        title.text = page.name.uppercase(Locale.US)
        titleIcon.text = page.icon
        val items = (if (pages.size > 1) listOf(Item("←", "Back") { back() }) else emptyList()) + page.items()
        page.at = page.at.coerceIn(0, maxOf(items.size - 1, 0))
        rows = items.mapIndexed { i, item ->
            val view = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(9), dp(14), dp(9)) }
            view.setOnClickListener { page.at = i; press(item) }
            list.addView(view)
            item to view
        }
        paint()
        foot()
        scroll.post { reveal() }
    }

    private fun paint() = rows.forEachIndexed { i, (item, view) ->
        val chosen = i == here.at
        val sure = item.ask && confirming != null && confirmName == item.name
        val color = if (chosen) Color.BLACK else if (item.red) RED else Color.WHITE
        view.background = if (chosen) GradientDrawable().apply { setColor(if (item.red) RED else GREEN) } else null
        view.removeAllViews()
        view.addView(label(item.icon, 15f).apply { sign(this, color) }, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
        view.addView(label(if (sure) "Sure? Tap again" else item.name, 15f, color, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val right = item.value?.invoke() ?: if (item.page != null) "›" else ""
        if (right.isNotEmpty()) view.addView(label(right, if (item.page != null) 18f else 14f, when {
            chosen -> Color.BLACK
            right == "OFF" -> DIM
            item.page != null -> Color.WHITE
            else -> GREEN
        }, true))
    }

    private fun reveal() {
        val view = rows.getOrNull(here.at)?.second ?: return
        if (view.top < scroll.scrollY || view.bottom > scroll.scrollY + scroll.height) scroll.scrollTo(0, maxOf(0, view.top - scroll.height / 2))
    }

    private fun press(item: Item) {
        if (item.page != null) { confirming = null; pages += item.page; item.page.at = 1; return show() }
        if (item.ask && (confirming == null || confirmName != item.name)) { confirming = item; confirmName = item.name; return paint() }
        confirming = null
        val page = here
        item.run()
        if (!isOpen || page !== here) return
        // Lists that change with what was done are built again, the others only repainted.
        if (page.name == "My places") show() else paint()
    }

    /** One step back; false when there was nothing to go back to. */
    fun back(): Boolean {
        if (inCamera && !isOpen) { toggle(FREECAM, false); return true }
        if (!isOpen) return false
        confirming = null
        if (pages.size > 1) { pages.removeAt(pages.size - 1); show() } else close()
        return true
    }

    // ---- with a controller ----

    /** move: up and down; side: right opens or changes, left goes back; press: do it. */
    fun pad(move: Int, side: Int, press: Boolean, pinIt: Boolean) {
        if (!isOpen || rows.isEmpty()) return
        if (move != 0) { here.at = (here.at + move + rows.size) % rows.size; confirming = null; paint(); reveal() }
        val item = rows[here.at].first
        if (side < 0) { if (pages.size > 1) back() } else if (press || side > 0 && (item.page != null || item.value != null)) press(item)
    }

    // ---- a mark on the screen while something is on ----

    private var mark: PopupWindow? = null

    private fun badge() {
        val n = count()
        if (n == 0 || photo) { runCatching { mark?.dismiss() }; mark = null; return }
        val text = "MOD $n"
        (mark?.contentView as? TextView)?.let { it.text = text; return }
        runCatching {
            val view = label(text, 9f, GREEN, true).apply { alpha = 0.7f; setPadding(dp(6), dp(2), dp(6), dp(2)) }
            mark = PopupWindow(view, WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, false).apply {
                isTouchable = false
                showAtLocation(activity.window.decorView, Gravity.TOP or Gravity.CENTER_HORIZONTAL, 0, dp(14))
            }
        }
    }

    // ---- the free camera's controls ----

    private fun openCamera() {
        close()
        runCatching {
            val view = CameraPad(activity)
            camera = PopupWindow(view, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, false).apply {
                isTouchable = true; isClippingEnabled = false
                showAtLocation(activity.window.decorView, Gravity.TOP or Gravity.START, 0, 0)
            }
        }.onFailure { ArmbatLog.w("RioMenu", "camera: $it") }
        if (photo) { on = on or NOHUD or FROZEN }
        push(); badge()
    }

    private fun closeCamera() {
        if (camera == null) return
        runCatching { camera?.dismiss() }
        camera = null
        move = floatArrayOf(0f, 0f, 0f); look = floatArrayOf(0f, 0f)
        on = on and FREECAM.inv()
        if (photo) { photo = false; on = on and (NOHUD or FROZEN).inv() }
        push(); badge()
    }

    /** The controller flies the camera: sticks, and the triggers for down and up. */
    fun fly(lx: Float, ly: Float, rx: Float, ry: Float, down: Float, up: Float) {
        if (!inCamera) return
        move = floatArrayOf(-ly * 1500f, lx * 1500f, (up - down) * 1000f)
        look = floatArrayOf(-rx * 110f, -ry * 80f)
        push()
    }

    private inner class CameraPad(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sticks = HashMap<Int, FloatArray>()     // finger -> where it landed, where it is
        private val small = 34 * density
        private fun exit() = floatArrayOf(width / 2f, small * 1.4f)
        private fun up() = floatArrayOf(width - small * 1.6f, height * 0.36f)
        private fun down() = floatArrayOf(width - small * 1.6f, height * 0.36f + small * 2.4f)
        private fun hit(p: FloatArray, x: Float, y: Float) = kotlin.math.hypot(p[0] - x, p[1] - y) < small * 1.2f

        override fun onDraw(canvas: Canvas) {
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.DEFAULT_BOLD
            for ((p, text) in listOf(exit() to "✕", up() to "▲", down() to "▼")) {
                paint.color = 0x66000000; canvas.drawCircle(p[0], p[1], small, paint)
                paint.color = 0xCCFFFFFF.toInt(); paint.textSize = small * 0.8f; canvas.drawText(text, p[0], p[1] + small * 0.28f, paint)
            }
            if (sticks.isEmpty()) {
                paint.color = 0x99FFFFFF.toInt(); paint.textSize = 13 * density
                canvas.drawText("drag here to fly", width * 0.2f, height * 0.85f, paint)
                canvas.drawText("drag here to look", width * 0.75f, height * 0.85f, paint)
            }
            for (s in sticks.values) {
                paint.color = 0x55FFFFFF; canvas.drawCircle(s[0], s[1], small * 1.5f, paint)
                paint.color = 0xAAFFFFFF.toInt(); canvas.drawCircle(s[2], s[3], small * 0.6f, paint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            val i = ev.actionIndex
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val x = ev.getX(i); val y = ev.getY(i)
                    when {
                        hit(exit(), x, y) -> { toggle(FREECAM, false); return true }
                        hit(up(), x, y) -> move[2] = 800f
                        hit(down(), x, y) -> move[2] = -800f
                        else -> sticks[ev.getPointerId(i)] = floatArrayOf(x, y, x, y)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    if (sticks.remove(ev.getPointerId(i)) == null || ev.actionMasked == MotionEvent.ACTION_CANCEL) move[2] = 0f
                    if (ev.actionMasked != MotionEvent.ACTION_POINTER_UP) { sticks.clear(); move[2] = 0f }
                }
                else -> for (k in 0 until ev.pointerCount) sticks[ev.getPointerId(k)]?.let { it[2] = ev.getX(k); it[3] = ev.getY(k) }
            }
            move[0] = 0f; move[1] = 0f; look[0] = 0f; look[1] = 0f
            for (s in sticks.values) {
                val dx = ((s[2] - s[0]) / (small * 2.5f)).coerceIn(-1f, 1f)
                val dy = ((s[3] - s[1]) / (small * 2.5f)).coerceIn(-1f, 1f)
                if (s[0] < width / 2f) { move[0] = -dy * 1500f; move[1] = dx * 1500f } else { look[0] = -dx * 100f; look[1] = -dy * 70f }
            }
            push()
            invalidate()
            return true
        }
    }
}
