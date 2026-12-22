package dev.armbat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * The mod menu of Gangstar Rio. It lies over the game in a window that never takes
 * the focus, so the game does not open its own pause menu; the world stands still
 * while it is open. What an item does happens inside the game (tools/mod/mod.c):
 * the menu only sends numbers. Every switch starts off after a launch.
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
        const val FROZEN = 2048; const val FPS = 4096
        const val GOLD = 0xFFFFC928.toInt(); const val PANEL = 0xF2141619.toInt(); const val ROW = 0xFF23272C.toInt()
        const val DIM = 0xFFA9B0B8.toInt(); const val GREEN = 0xFF3DDC84.toInt()
        const val MAX_ROWS = 60
    }

    private sealed class Item(val id: String, val name: String, val hint: String)
    private class Action(id: String, name: String, hint: String = "", val ask: String? = null, val run: () -> Unit) : Item(id, name, hint)
    private class Toggle(id: String, name: String, val bit: Int, hint: String = "") : Item(id, name, hint)
    private class Choice(id: String, name: String, val options: List<Pair<String, Float>>, hint: String = "", val pick: (Float) -> Unit) : Item(id, name, hint)
    private class Page(id: String, name: String, hint: String = "", val items: () -> List<Item>) : Item(id, name, hint)
    private class Title(name: String) : Item("", name, "")
    private class Section(val icon: String, val name: String, val items: () -> List<Item>)

    private val prefs = activity.getSharedPreferences("rio_menu", Context.MODE_PRIVATE)
    private val density = activity.resources.displayMetrics.density
    private val ui = Handler(Looper.getMainLooper())
    private fun dp(v: Int) = (v * density).toInt()

    private var on = 0
    private val chosen = HashMap<String, Int>()
    private var run = 1f; private var slow = 1f; private var clock = 1f
    private var move = floatArrayOf(0f, 0f, 0f); private var look = floatArrayOf(0f, 0f)
    private var lastVehicle: Pair<String, String>? = null
    private var savedOnce = false
    private var confirming: String? = null

    private var popup: PopupWindow? = null
    private var camera: PopupWindow? = null
    private var section = 0
    private val pages = ArrayList<Page>()
    private var query: String? = null
    private var focus = 0
    private val rows = ArrayList<Pair<View, () -> Unit>>()
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var status: TextView
    private val info = IntArray(12)

    val isOpen get() = popup != null
    val inCamera get() = camera != null

    // ---- to and from the game ----

    private fun push() {
        val bits = on or (if (isOpen) FROZEN else 0)
        runCatching {
            GuestNatives.rioMenuSet(bits, floatArrayOf(run, slow, clock, move[0], move[1], move[2], look[0], look[1]))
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
                        7 -> "You have as many bodyguards as the game allows"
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

    // ---- what is in it ----

    private fun toggle(bit: Int, set: Boolean = on and bit == 0) {
        if (set && !read()) return host.toast("Continue your game first")
        saveFirst()
        on = if (set) on or bit else on and bit.inv()
        push()
        badge()
        if (bit == FREECAM) if (set) openCamera() else closeCamera()
    }

    private fun allOff() {
        on = 0; run = 1f; slow = 1f; clock = 1f
        chosen.clear()
        closeCamera()
        push()
        host.tune("4108 0")
        badge()
        host.toast("Everything is off, normal game")
        show()
    }

    private fun grouped(groups: List<Pair<String, List<Item>>>): List<Item> = groups.flatMap { (name, items) -> listOf<Item>(Title(name)) + items }

    private fun spawnVehicle(name: String, code: String, enter: Boolean) {
        lastVehicle = name to code
        if (enter) close()
        send(if (enter) 11 else 10, name = code, done = if (enter) "$name: you are in" else "$name is in front of you")
    }

    private fun vehicles(enter: Boolean) = grouped(ModMenuData.vehicles.map { (group, items) ->
        group to items.map { (name, code) -> Action((if (enter) "drive_" else "car_") + code, name) { spawnVehicle(name, code, enter) } }
    })

    private fun teleport(name: String, x: Float, y: Float, z: Float) {
        close()
        send(31, x, y, z, done = "You are at: $name")
    }

    private fun myPlaces(): List<Item> {
        val all = JSONArray(prefs.getString("places", "[]"))
        val items = ArrayList<Item>()
        items += Action("place_add", "Save the place where I am now") {
            if (!read()) return@Action host.toast("Continue your game first")
            val name = String.format(Locale.US, "My place %d (%s)", all.length() + 1, hour())
            all.put(JSONObject().put("n", name).put("x", number(2)).put("y", number(3)).put("z", number(4)))
            prefs.edit().putString("places", all.toString()).apply()
            host.toast("Saved as $name"); show()
        }
        for (i in 0 until all.length()) {
            val p = all.getJSONObject(i)
            items += Action("place_$i", p.getString("n")) { teleport(p.getString("n"), p.getDouble("x").toFloat(), p.getDouble("y").toFloat(), p.getDouble("z").toFloat() + 30f) }
        }
        if (all.length() > 0) items += Action("place_del", "Delete the last one", ask = "Tap again to delete it") {
            all.remove(all.length() - 1); prefs.edit().putString("places", all.toString()).apply(); show()
        }
        return items
    }

    private class Preset(val name: String, val on: Int, val run: Float = 1f, val slow: Float = 1f, val clock: Float = 1f, val hour: Int? = null, val stars: Int? = null)

    private fun apply(p: Preset) {
        if (!read()) return host.toast("Continue your game first")
        saveFirst()
        closeCamera()
        on = p.on; run = p.run; slow = p.slow; clock = p.clock
        chosen.clear()
        push(); badge()
        p.hour?.let { runCatching { GuestNatives.rioMenuCommand(30, it.toFloat(), 0f, 0f, null) } }
        p.stars?.let { runCatching { GuestNatives.rioMenuCommand(20, it.toFloat(), 0f, 0f, null) } }
        host.toast("${p.name} is on")
        show()
    }

    private fun presets(): List<Item> {
        val mine = JSONArray(prefs.getString("presets", "[]"))
        val items = arrayListOf<Item>(
            Title("Ready-made"),
            Action("p_tourist", "Tourist", "No police, never die, sunset") { apply(Preset("Tourist", GOD or NOCOPS or TOUGH, hour = 18)) },
            Action("p_chaos", "Chaos", "5 stars, never die, endless ammo") { apply(Preset("Chaos", GOD or AMMO or LOCKW, stars = 5)) },
            Action("p_night", "Night drive", "23:00, no police, unbreakable car, endless nitro") { apply(Preset("Night drive", NOCOPS or TOUGH or NITRO, hour = 23)) },
            Action("p_action", "Action film", "Half speed, never die, endless ammo") { apply(Preset("Action film", GOD or AMMO, slow = 0.5f)) },
            Action("p_off", "Normal game", "Everything off") { allOff() },
            Title("Mine"),
            Action("p_save", "Save what is on now") {
                val name = "My preset ${mine.length() + 1}"
                mine.put(JSONObject().put("n", name).put("on", on and FREECAM.inv()).put("r", run).put("s", slow).put("c", clock))
                prefs.edit().putString("presets", mine.toString()).apply(); host.toast("Saved as $name"); show()
            },
        )
        for (i in 0 until mine.length()) {
            val p = mine.getJSONObject(i)
            items += Action("mine_$i", p.getString("n")) {
                apply(Preset(p.getString("n"), p.getInt("on"), p.getDouble("r").toFloat(), p.getDouble("s").toFloat(), p.getDouble("c").toFloat()))
            }
        }
        if (mine.length() > 0) items += Action("mine_del", "Delete the last one", ask = "Tap again to delete it") {
            mine.remove(mine.length() - 1); prefs.edit().putString("presets", mine.toString()).apply(); show()
        }
        return items
    }

    private val sections = listOf(
        Section("★", "Favourites") { favourites() },
        Section("♥", "Player") {
            listOf(
                Title("Health"),
                Toggle("god", "Never die", GOD),
                Action("heal", "Full health and armour") { send(1, done = "Health and armour full") },
                Title("Movement"),
                Choice("run", "Running speed", listOf("Normal" to 1f, "Fast" to 1.4f, "Faster" to 1.8f, "Crazy" to 2.6f)) { run = it; push() },
                Toggle("hidden", "Invisible", HIDDEN, "Your body is not drawn"),
                Action("jet", "Jetpack") { spawnVehicle("Jetpack", "Jetpack", true) },
                Title("Money and level (goes into your save)"),
                Toggle("cash", "Endless money", CASH),
                Action("cash1", "Give me R$ 100,000") { send(2, 100000f, done = "R$ 100,000 added") },
                Action("cash2", "Give me R$ 1,000,000") { send(2, 1000000f, done = "R$ 1,000,000 added") },
                Action("level", "One level up", ask = "Stays in your save. Tap again") { send(3, 1f, done = "Level up") },
                Action("skill", "5 skill points", ask = "Stays in your save. Tap again") { send(4, 5f, done = "5 skill points added") },
                Action("clothes", "All clothes", "See them in the wardrobe at home", ask = "Stays in your save. Tap again") { send(5, done = "All clothes are yours") },
            )
        },
        Section("⚔", "Weapons") {
            listOf(
                Toggle("ammo", "Endless ammo", AMMO),
                Action("weapons", "Give me all weapons", ask = "Stays in your save. Tap again") { send(6, done = "All weapons are yours") },
            ) + grouped(ModMenuData.weapons.map { (group, items) ->
                group to items.map { (name, code) -> Action("gun_$code", name) { send(7, name = code, done = "$name in your hands") } }
            })
        },
        Section("⛍", "Vehicles") {
            val last = lastVehicle
            listOf(
                Page("drive", "Get in a vehicle", "Pick one and drive off") { vehicles(true) },
                Page("cars", "Put a vehicle in front of me") { vehicles(false) },
            ) + (if (last != null) listOf(Action("again", "Again: ${last.first}") { spawnVehicle(last.first, last.second, false) }) else emptyList()) + listOf(
                Title("The one I am in"),
                Toggle("tough", "Never breaks", TOUGH),
                Toggle("nitrofree", "Nitro never ends", NITRO, "Start it with Nitro now"),
                Action("nitro", "Nitro now") { close(); send(14, done = "Nitro") },
                Action("boost", "Push it forward", "Half as fast again") { close(); send(16, 1.5f, done = "Whoosh") },
                Action("repair", "Repair") { send(12, done = "Good as new") },
                Action("upright", "Back on its wheels") { send(15, done = "Upright again") },
                Action("boom", "Blow it up", ask = "You are sitting in it! Tap again") { close(); send(13, done = "Boom") },
            )
        },
        Section("☻", "Police and people") {
            listOf(
                Title("Police"),
                Toggle("nocops", "Police leave me alone", NOCOPS),
                Toggle("lock", "Keep my stars as they are", LOCKW),
                Choice("stars", "Stars now", listOf("0" to 0f, "1" to 1f, "2" to 2f, "3" to 3f, "4" to 4f, "5" to 5f)) { send(20, it, done = if (it == 0f) "Police are gone" else "${it.toInt()} stars") },
                Action("copcar", "Empty police car in front of me") { spawnVehicle("Police car", "CopCar", false) },
                Title("Bodyguards"),
                Page("guards", "Call a bodyguard", "They follow you and fight for you") {
                    ModMenuData.guards.map { (name, code) -> Action("guard_$code", name) { send(22, name = code, done = "$name is with you") } }
                },
                Title("People and cars"),
                Page("people", "Put someone in front of me") {
                    grouped(ModMenuData.people.map { (group, items) -> group to items.map { (name, code) -> Action("man_$code", name) { send(21, name = code, done = "$name is here") } } })
                },
                Action("panic", "Everyone runs away") { close(); send(25, done = "Panic!") },
                Action("clear", "Take the cars around me away") { send(23, done = "Streets are clear") },
                Action("carsboom", "Blow up the cars around me") { close(); send(24, done = "Boom") },
            )
        },
        Section("☀", "World and travel") {
            listOf(
                Title("Travel (your vehicle comes along)"),
                Page("places", "Go to a place") {
                    grouped(ModMenuData.places.map { (group, items) -> group to items.map { p -> Action("go_" + p.name.replace(",", ""), p.name) { teleport(p.name, p.x, p.y, p.z + 30f) } } })
                },
                Page("mine", "My own places") { myPlaces() },
                Title("Time and light"),
                Choice("hour", "Hour", (0..23).map { String.format(Locale.US, "%02d:00", it) to it.toFloat() }) { send(30, it, done = String.format(Locale.US, "It is %02d:00", it.toInt())) },
                Toggle("stop", "Stop the clock", STOP),
                Choice("clock", "Day goes by", listOf("Normal (80 min)" to 1f, "2x" to 2f, "5x" to 5f, "20x" to 20f, "60x" to 60f)) { clock = it; push() },
                Choice("dark", "How dark nights are", listOf("Normal" to 0f, "Darker" to 1.3f, "Darkest" to 1.6f, "Lighter" to 0.6f, "Original game" to -1f)) { host.tune("4108 $it") },
                Title("Fun"),
                Choice("slow", "Speed of the world", listOf("Normal" to 1f, "Slow" to 0.6f, "Slower" to 0.35f, "Very slow" to 0.15f, "Fast" to 1.5f)) { slow = it; push() },
                Action("bang", "Explosion effect", "Only looks, hurts nobody") { close(); send(32, done = "Bang") },
                Title("Trains"),
                Choice("trainspeed", "Speed of the trains", listOf("Stop" to 0f, "Slow" to 300f, "Normal" to 1000f, "Fast" to 2500f), "Only trains near you") { send(34, it, done = "Done") },
                Action("trainsoff", "Take the trains away") { send(33, 0f, done = "No more trains") },
                Action("trainson", "Bring the trains back") { send(33, 1f, done = "Trains are back") },
            )
        },
        Section("►", "Missions and camera") {
            listOf(
                Title("Missions (your story can jump: a backup is made first)"),
                Page("missions", "Start a mission") {
                    grouped(ModMenuData.missions.map { (group, items) ->
                        group to items.map { (name, id) -> Action("mission_$id", name, ask = "Your story jumps there. Tap again") { backup("mission"); close(); send(40, id.toFloat(), done = name) } }
                    })
                },
                Action("next", "To the next checkpoint", "Only in a mission or a race") { close(); send(41, done = "You are there") },
                Action("abort", "Stop this mission", ask = "Tap again to stop it") { close(); send(42, done = "Mission stopped") },
                Title("Camera"),
                Toggle("freecam", "Free camera", FREECAM, "Fly around, you stay where you are"),
                Action("photo", "Photo mode", "World stands still, no buttons, free camera") {
                    if (!read()) return@Action host.toast("Continue your game first")
                    photo = true
                    toggle(FREECAM, true)
                },
                Toggle("nohud", "Hide the game's buttons", NOHUD, "The MOD button stays, to turn it off"),
            )
        },
        Section("⚙", "Settings and tools") {
            listOf(
                Title("Saves"),
                Action("save", "Save the game now") { send(43, done = "Saved") },
                Action("bk1", "Make a backup") { host.toast("${backup("mine")} files copied") },
                Action("rs1", "Put my backup back", "Restarts the game", ask = "What you did since is lost. Tap again") { restore("mine") },
                Action("rs2", "Undo this session's cheats", "Back to before the first cheat, restarts", ask = "What you did since is lost. Tap again") { restore("before") },
                Title("Graphics"),
                Action("ultra", "Ultra graphics: ${if (ultra()) "on" else "off"}", "Restarts the game", ask = "Tap again to restart") {
                    activity.getSharedPreferences("rio_dev", Context.MODE_PRIVATE).edit().putBoolean("ultra", !ultra()).commit(); host.restart()
                },
                Choice("rate", "Pictures a second", listOf("Automatic" to 0f, "90" to 90f, "60" to 60f, "30" to 30f), "Fewer saves battery") { host.frameRate(if (it == 0f) null else it.toInt()) },
                Title("Controller"),
                Choice("padcam", "Camera speed", listOf("Normal" to 1f, "Slow" to 0.6f, "Fast" to 1.4f, "Very fast" to 1.9f)) { prefs.edit().putFloat("padcam", it).apply() },
                Title("This menu"),
                Choice("side", "Side", listOf("Right" to 0f, "Left" to 1f)) { prefs.edit().putBoolean("left", it == 1f).apply(); reopen() },
                Choice("size", "Size", listOf("Normal" to 1f, "Big" to 1.25f, "Small" to 0.85f)) { prefs.edit().putFloat("size", it).apply(); reopen() },
                Title("For finding bugs"),
                Action("mark", "Mark this moment", "Writes time and place to the log") {
                    read(); ArmbatLog.i("RioMenu", "MARK at ${number(2).toInt()} ${number(3).toInt()} ${number(4).toInt()}, ${hour()}, switches $on"); host.toast("Marked")
                },
                Action("log", "Share the log") { close(); host.shareLog() },
                Toggle("fps", "Show fps (the game's own counter)", FPS),
                Action("smooth0", "Smooth motion off") { host.tune("4123 -1"); host.toast("Off") },
                Action("smooth1", "Smooth motion on") { host.tune("4123 0"); host.toast("On") },
                Action("tests", "Screen tests") { close(); host.screenTests() },
                Action("restart", "Restart the game", ask = "Tap again to restart") { host.restart() },
            )
        },
    )

    private var photo = false
    val padCamera get() = prefs.getFloat("padcam", 1f)
    private fun ultra() = activity.getSharedPreferences("rio_dev", Context.MODE_PRIVATE).getBoolean("ultra", true)
    private fun number(i: Int) = Float.fromBits(info[i])
    private fun hour(): String { val h = number(5); return String.format(Locale.US, "%02d:%02d", h.toInt(), ((h - h.toInt()) * 60).toInt()) }

    /** Everything that can be pinned or found. */
    private fun everything(): List<Item> {
        fun open(items: List<Item>): List<Item> = items.flatMap { if (it is Page) listOf(it) + open(it.items()) else listOf(it) }
        return sections.drop(1).flatMap { open(it.items()) }.filter { it !is Title }
    }

    private fun pinned() = prefs.getString("pins", "god,ammo,nocops,drive,places,hour").orEmpty().split(',').filter { it.isNotEmpty() }
    private fun recent() = prefs.getString("recent", "").orEmpty().split(',').filter { it.isNotEmpty() }

    private fun pin(item: Item) {
        val pins = pinned()
        val now = if (item.id in pins) pins - item.id else pins + item.id
        prefs.edit().putString("pins", now.joinToString(",")).apply()
        host.toast(if (item.id in now) "${item.name}: in Favourites" else "${item.name}: out of Favourites")
        show()
    }

    private fun favourites(): List<Item> {
        val all = everything().associateBy { it.id }
        return listOf<Item>(Page("presets", "Presets", "Tourist, Chaos, Night drive... and your own") { presets() }) +
            Title("Hold any item to pin it here") + pinned().mapNotNull { all[it] } +
            recent().filter { it !in pinned() }.mapNotNull { all[it] }.let { if (it.isEmpty()) it else listOf<Item>(Title("Last used")) + it }
    }

    private fun used(item: Item) {
        prefs.edit().putString("recent", (listOf(item.id) + (recent() - item.id)).take(5).joinToString(",")).apply()
    }

    // ---- the window ----

    fun toggleOpen() { if (isOpen) close() else { if (inCamera) { toggle(FREECAM, false) }; open() } }

    private fun reopen() { ui.post { close(); open() } }

    fun open() {
        if (isOpen || activity.isFinishing) return
        read()
        val root = build()
        val metrics = activity.window.decorView
        val width = minOf((dp(520) * prefs.getFloat("size", 1f)).toInt(), metrics.width)
        val window = PopupWindow(root, width, metrics.height, false)
        window.isTouchable = true
        window.isOutsideTouchable = false
        window.isClippingEnabled = false
        val left = prefs.getBoolean("left", false)
        runCatching { window.showAtLocation(metrics, Gravity.TOP or (if (left) Gravity.START else Gravity.END), 0, 0) }
            .onFailure { ArmbatLog.w("RioMenu", "open: $it"); return }
        popup = window
        query = null
        pages.clear()
        push()
        show()
        ui.post(beat)
        ArmbatLog.i("RioMenu", "opened")
    }

    fun close() {
        runCatching { popup?.dismiss() }
        popup = null
        confirming = null
        push()
    }

    fun destroy() { close(); runCatching { camera?.dismiss() }; camera = null; runCatching { mark?.dismiss() }; mark = null }

    private val beat = object : Runnable {
        override fun run() {
            if (!isOpen) return
            line()
            ui.postDelayed(this, 500)
        }
    }

    private fun line() {
        status.text = if (read()) {
            val stars = info[7]
            "${hour()}   ${if (stars > 0) "★".repeat(stars.coerceIn(0, 5)) else "no police"}   ${count()} on"
        } else "Continue your game to use this"
    }

    private fun count() = Integer.bitCount(on) + (if (run != 1f) 1 else 0) + (if (slow != 1f) 1 else 0) + (if (clock != 1f) 1 else 0)

    private fun box(color: Int, radius: Int = 10, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius * density; if (stroke != 0) setStroke(dp(2), stroke)
    }

    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(activity).apply {
        this.text = text; textSize = size * prefs.getFloat("size", 1f); setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private lateinit var tabs: LinearLayout

    @SuppressLint("ClickableViewAccessibility")
    private fun build(): View {
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(PANEL); setPadding(dp(12), dp(10), dp(12), dp(8)) }
        root.setOnTouchListener { _, _ -> true }
        val top = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        val names = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        names.addView(label("MOD MENU", 18f, GOLD, true))
        status = label("", 12f, DIM)
        names.addView(status)
        top.addView(names, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(button("Search") { query = if (query == null) "" else null; pages.clear(); show() })
        top.addView(button("All off") { allOff() })
        top.addView(button("✕") { close() })
        root.addView(top)
        tabs = LinearLayout(activity)
        root.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(tabs); setPadding(0, dp(8), 0, dp(8)) })
        list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(activity).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun button(text: String, run: () -> Unit) = label(text, 13f, Color.WHITE, true).apply {
        background = box(ROW, 18); setPadding(dp(14), dp(10), dp(14), dp(10)); setOnClickListener { run() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) }
    }

    private fun show(keep: Boolean = true) {
        if (!isOpen) return
        val at = scroll.scrollY
        rows.clear()
        tabs.removeAllViews()
        sections.forEachIndexed { i, s ->
            val here = i == section && query == null
            tabs.addView(label("${s.icon} ${s.name}", 13f, if (here) Color.BLACK else Color.WHITE, here).apply {
                background = box(if (here) GOLD else ROW, 18); setPadding(dp(12), dp(9), dp(12), dp(9))
                setOnClickListener { section = i; pages.clear(); query = null; focus = 0; show(false) }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
            })
        }
        list.removeAllViews()
        val typed = query
        if (typed != null) {
            keyboard(typed)
            if (typed.isNotEmpty()) everything().filter { it.name.contains(typed, true) }.take(MAX_ROWS).forEach { row(it) }
        } else {
            pages.lastOrNull()?.let { page ->
                add(line("‹  ${page.name}", "", null), null) { back() }
            }
            (pages.lastOrNull()?.items?.invoke() ?: sections[section].items()).forEach { row(it) }
        }
        focus = focus.coerceIn(0, maxOf(rows.size - 1, 0))
        paint()
        line()
        scroll.post { scroll.scrollTo(0, if (keep) at else 0) }
    }

    /** Letters of its own: the system keyboard would take the focus from the game. */
    private fun keyboard(typed: String) {
        list.addView(label(typed.ifEmpty { "Type what you are looking for" }, 16f, if (typed.isEmpty()) DIM else GOLD, true).apply { setPadding(dp(4), dp(4), dp(4), dp(8)) })
        for (keys in listOf("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM ⌫")) {
            val line = LinearLayout(activity).apply { gravity = Gravity.CENTER }
            for (key in keys) line.addView(label(if (key == ' ') "␣" else key.toString(), 15f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER; background = box(ROW, 6)
                setOnClickListener { query = if (key == '⌫') typed.dropLast(1) else typed + key.lowercaseChar(); show(false) }
            }, LinearLayout.LayoutParams(0, dp(38), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            list.addView(line)
        }
    }

    private fun line(name: String, hint: String, state: TextView?): LinearLayout = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(11), dp(12), dp(11))
        val text = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        text.addView(label(name, 15f))
        if (hint.isNotEmpty()) text.addView(label(hint, 11f, DIM))
        addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (state != null) addView(state)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) }
    }

    private fun add(view: View, item: Item?, press: () -> Unit) {
        val index = rows.size
        view.setOnClickListener { focus = index; press() }
        if (item != null) view.setOnLongClickListener { pin(item); true }
        rows += view to press
        list.addView(view)
    }

    private fun row(item: Item) {
        when (item) {
            is Title -> list.addView(label(item.name.uppercase(Locale.US), 11f, GOLD, true).apply { setPadding(dp(4), dp(10), 0, dp(6)) })
            is Toggle -> {
                val set = on and item.bit != 0
                add(line(item.name, item.hint, label(if (set) "ON" else "OFF", 13f, if (set) GREEN else DIM, true)), item) { used(item); toggle(item.bit); show() }
            }
            is Choice -> {
                val at = chosen[item.id] ?: -1
                add(line(item.name, item.hint, label(if (at < 0) "choose" else item.options[at].first, 13f, if (at > 0) GREEN else DIM, true)), item) {
                    used(item)
                    query = null
                    pages += Page(item.id, item.name) { item.options.mapIndexed { i, (name, value) -> Action("", name) { chosen[item.id] = i; pages.removeLastOrNull(); item.pick(value); badge(); show() } } }
                    focus = 0; show(false)
                }
            }
            is Page -> add(line(item.name, item.hint, label("›", 18f, DIM)), item) { used(item); query = null; pages += item; focus = 1; show(false) }
            is Action -> {
                val sure = confirming == item.id && item.ask != null
                add(line(item.name, if (sure) item.ask!! else item.hint, if (sure) label("SURE?", 13f, GOLD, true) else null), item.takeIf { it.id.isNotEmpty() }) {
                    if (item.ask != null && !sure) { confirming = item.id; show() } else {
                        confirming = null
                        if (item.id.isNotEmpty()) used(item)
                        item.run()
                        if (item.ask != null) show()
                    }
                }
            }
        }
    }

    private fun paint() = rows.forEachIndexed { i, (view, _) -> view.background = box(ROW, 10, if (i == focus && padded) GOLD else 0) }

    /** One step back; false when there was nothing to go back to. */
    fun back(): Boolean {
        if (inCamera && !isOpen) { toggle(FREECAM, false); return true }
        if (!isOpen) return false
        when {
            query != null -> query = null
            pages.isNotEmpty() -> pages.removeAt(pages.size - 1)
            else -> { close(); return true }
        }
        focus = 0; confirming = null
        show(false)
        return true
    }

    // ---- with a controller ----

    private var padded = false

    /** move: up and down in the list; side: the next section; press: do it; pin: favourite. */
    fun pad(move: Int, side: Int, press: Boolean, pinIt: Boolean) {
        if (!isOpen) return
        padded = true
        if (side != 0) { section = (section + side + sections.size) % sections.size; pages.clear(); query = null; focus = 0; return show(false) }
        if (rows.isEmpty()) return
        if (move != 0) {
            focus = (focus + move).coerceIn(0, rows.size - 1)
            val view = rows[focus].first
            scroll.smoothScrollTo(0, maxOf(0, view.top - scroll.height / 2))
        }
        paint()
        if (press) rows[focus].second() else if (pinIt) rows[focus].first.performLongClick()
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
