package com.salesfinder.app.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.salesfinder.app.alerts.ListSyncWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

/** The server's side of the shopping list ([Api]; a fake in tests). */
interface ListRemote {
    suspend fun syncList(ops: JsonArray): ListSyncResult
    suspend fun listVersion(): String
}

/** One change made on this phone. Kept until the server confirms it; [op] lets the server skip a repeat. */
@Serializable
data class ListOp(
    val op: String,
    /** add | set | delete | clear */
    val kind: String,
    /** The line changed: a server id, or the (negative) id of a line added here and not sent yet. */
    val target: Long = 0,
    val targets: List<Long> = emptyList(),
    /** For an add: the id its line has on this phone until the server gives it one. */
    val tmp: Long = 0,
    val text: String? = null,
    val product: String? = null,
    val productName: String? = null,
    val qty: Int? = null,
    val checked: Boolean? = null,
    val unlink: Boolean = false,
    /** For an add: the text is the line's name as it was, with no amount to read in it. */
    val literal: Boolean = false,
)

@Serializable
data class ListState(
    /** The list as the server last had it. */
    val items: List<ShoppingItem> = emptyList(),
    val version: String = "",
    /** When it was last known to match the server (epoch ms); 0 = never. */
    val syncedAt: Long = 0,
    /** Changes the server hasn't confirmed, oldest first. What's on screen is [items] with these applied. */
    val pending: List<ListOp> = emptyList(),
    /** Ids lines had here before the server gave them theirs: an open dialog may still hold the old one. */
    val aliases: Map<Long, Long> = emptyMap(),
    /** The server thinks they just finished shopping and there's no receipt yet. */
    val askReceipt: Boolean = false,
)

/**
 * The household's shopping list on this phone. Every change is saved here first and shown at once, so
 * the list opens and works in a store with no reception; it is sent when the server can be reached, and
 * the server's list (with the other phone's changes) comes back in the same answer.
 */
class ShoppingStore(
    private val file: File,
    private val remote: ListRemote,
    /** Called when changes are waiting and the server can't be reached: arrange another try. */
    private val onStuck: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val lock = Any()
    private val syncing = Mutex()
    private var state = load()

    var items by mutableStateOf(view(state))
        private set

    /** Changes waiting to be sent. */
    var waiting by mutableStateOf(state.pending.size)
        private set

    /** The last attempt to reach the server failed. */
    var offline by mutableStateOf(false)
        private set
    var syncedAt by mutableStateOf(state.syncedAt)
        private set
    var askReceipt by mutableStateOf(state.askReceipt)
        private set
    val everSynced get() = syncedAt > 0

    class Added(val item: ShoppingItem, val merged: Boolean, val qtyBefore: Int)

    /** One line per text ("2 חלב" is חלב ×2); something already on the list gets more of it, not a second line. */
    fun add(texts: List<String>, product: String? = null, productName: String? = null, literal: Boolean = false): List<Added> {
        val out = mutableListOf<Added>()
        change {
            for (t in texts) {
                val parsed = ListText.parse(t, isName = product != null || literal) ?: continue
                val had = if (parsed.checked) null else sameLine(items, parsed.name, product)
                val op = ListOp(newOp(), "add", tmp = nextTmp(), text = t.trim(), product = product, productName = productName, literal = literal)
                enqueue(op)
                out += Added(items.first { it.id == (had?.id ?: op.tmp) }, had != null, had?.qty ?: 0)
            }
        }
        return out
    }

    fun set(
        id: Long, text: String? = null, checked: Boolean? = null, qty: Int? = null,
        product: String? = null, productName: String? = null, unlink: Boolean = false,
    ) = change {
        enqueue(ListOp(newOp(), "set", target = id, text = text, checked = checked, qty = qty,
            product = product, productName = productName, unlink = unlink))
    }

    /** Undo a deletion: the lines come back (at the end of the list), ticked and with their amounts. */
    fun restore(gone: List<ShoppingItem>) = gone.forEach { g ->
        // A ticked line must not join an open one with the same words
        val back = add(listOf((if (g.checked) "☑ " else "") + g.text), g.product, g.productName, literal = true).singleOrNull() ?: return@forEach
        set(back.item.id, qty = back.qtyBefore + g.qty)
    }

    fun delete(id: Long) = change { enqueue(ListOp(newOp(), "delete", target = id)) }

    /** Remove the bought lines, as shown here: not ones the other phone ticked since. */
    fun clearChecked() = change {
        val ids = items.filter { it.checked }.map { it.id }
        if (ids.isNotEmpty()) enqueue(ListOp(newOp(), "clear", targets = ids))
    }

    /** The server's id for a line, or null while the server doesn't know the line. */
    fun serverId(id: Long): Long? = synchronized(lock) { if (id >= 0) id else state.aliases[id] }

    private fun change(block: () -> Unit) {
        synchronized(lock) { block() }
        scope.launch { sync(wait = false) }
    }

    private fun enqueue(op: ListOp) = update(state.copy(pending = state.pending + op))

    private fun update(s: ListState) {
        state = s
        save(s)
        items = view(s)
        waiting = s.pending.size
        syncedAt = s.syncedAt
        askReceipt = s.askReceipt
    }

    /**
     * Send what's waiting and take the server's list. True when the server answered.
     * [wait] = false: if a sync is already running, leave it to that one (it picks up new changes).
     */
    suspend fun sync(wait: Boolean = true, background: Boolean = false): Boolean {
        var ok: Boolean
        do {
            if (wait) syncing.lock() else if (!syncing.tryLock()) return !offline
            try { ok = exchange() } finally { syncing.unlock() }
        } while (ok && waiting > 0)
        if (!ok && waiting > 0 && !background) onStuck()
        return ok
    }

    /** Cheap check for the other phone's changes. */
    suspend fun poll() {
        if (waiting > 0 || !everSynced) {
            sync()
            return
        }
        try {
            val v = remote.listVersion()
            if (v != synchronized(lock) { state.version }) sync()
            else synchronized(lock) {
                offline = false
                state = state.copy(syncedAt = now())
                syncedAt = state.syncedAt
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            offline = true
        }
    }

    private suspend fun exchange(): Boolean {
        val (sent, body) = synchronized(lock) { state.pending.take(BATCH).let { it to wire(it) } }
        val r = try {
            remote.syncList(body)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            offline = true      // nothing is lost: the changes stay, and are sent again with the same ids
            return false
        }
        synchronized(lock) {
            val known = sent.filter { it.kind == "add" }.mapNotNull { o -> r.ids[o.op]?.let { o.tmp to it } }
            val aliases = (state.aliases.toList() + known).takeLast(300).toMap()
            update(ListState(r.items, r.version, now(), state.pending.drop(sent.size), aliases, r.askReceipt))
            offline = false
        }
        return true
    }

    private fun wire(ops: List<ListOp>): JsonArray {
        val addOf = state.pending.filter { it.kind == "add" }.associate { it.tmp to it.op }
        fun ref(id: Long): JsonPrimitive =
            if (id >= 0) JsonPrimitive(id)
            else state.aliases[id]?.let { JsonPrimitive(it) } ?: JsonPrimitive(addOf[id] ?: "unknown")
        return buildJsonArray {
            ops.forEach { o ->
                add(buildJsonObject {
                    put("op", o.op)
                    put("do", o.kind)
                    when (o.kind) {
                        "set", "delete" -> put("item", ref(o.target))
                        "clear" -> put("items", buildJsonArray { o.targets.forEach { add(ref(it)) } })
                    }
                    o.text?.let { put("text", it) }
                    o.product?.let { put("product", it) }
                    o.productName?.let { put("product_name", it) }
                    o.qty?.let { put("qty", it) }
                    o.checked?.let { put("checked", it) }
                    if (o.unlink) put("unlink", true)
                    if (o.literal) put("literal", true)
                })
            }
        }
    }

    private fun newOp() = UUID.randomUUID().toString()

    private fun nextTmp(): Long {
        val lowest = minOf(state.pending.minOfOrNull { it.tmp } ?: 0, state.aliases.keys.minOrNull() ?: 0)
        return minOf(lowest - 1, -now())
    }

    private fun load(): ListState =
        runCatching { Api.json.decodeFromString(ListState.serializer(), file.readText()) }.getOrDefault(ListState())

    private fun save(s: ListState) {
        runCatching {
            // Written aside and swapped in, so a crash midway leaves the previous copy.
            val tmp = File(file.path + ".tmp")
            tmp.writeText(Api.json.encodeToString(ListState.serializer(), s))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    companion object {
        private const val BATCH = 200

        /** The server's list with this phone's waiting changes applied, the way the server will apply them. */
        internal fun view(s: ListState): List<ShoppingItem> {
            val list = s.items.toMutableList()
            fun real(id: Long) = if (id < 0) s.aliases[id] ?: id else id
            for (o in s.pending) when (o.kind) {
                "add" -> {
                    val p = ListText.parse(o.text.orEmpty(), isName = o.product != null || o.literal) ?: continue
                    val had = if (p.checked) null else sameLine(list, p.name, o.product)
                    if (had != null) {
                        list[list.indexOf(had)] = had.copy(
                            qty = minOf(99, had.qty + p.qty), product = had.product ?: o.product,
                            productName = had.productName ?: o.productName,
                        )
                    } else {
                        list += ShoppingItem(o.tmp, p.name, o.product, o.productName, p.checked, p.qty)
                    }
                }
                "set" -> {
                    val i = list.indexOfFirst { it.id == real(o.target) }
                    if (i >= 0) list[i] = edited(list[i], o)
                }
                "delete" -> list.removeAll { it.id == real(o.target) }
                "clear" -> o.targets.map(::real).toSet().let { ids -> list.removeAll { it.checked && it.id in ids } }
            }
            // As the server orders it: open first, each part by age. Lines it hasn't seen are the newest.
            return list.sortedWith(compareBy({ it.checked }, { it.id < 0 }, { kotlin.math.abs(it.id) }))
        }

        private fun sameLine(list: List<ShoppingItem>, name: String, product: String?) =
            list.firstOrNull { !it.checked && it.text == name && (product == null || it.product == null || it.product == product) }

        private fun edited(item: ShoppingItem, o: ListOp): ShoppingItem {
            var it = item
            o.qty?.let { q -> it = it.copy(qty = q.coerceIn(1, 99)) }
            o.checked?.let { c -> it = it.copy(checked = c) }
            if (o.text != null) {
                val (n, name) = ListText.quantity(o.text)
                if (name.isEmpty()) return item
                if (n > 1) it = it.copy(qty = n)
                if (name.take(120) != item.text && o.product == null) it = it.copy(product = null, productName = null)
                it = it.copy(text = name.take(120))
            }
            if (o.product != null) it = it.copy(product = o.product, productName = o.productName ?: it.productName)
            if (o.unlink) it = it.copy(product = null, productName = null)
            return it
        }

        @Volatile
        private var shared: ShoppingStore? = null

        /** The app's one copy: screens and background work must not each keep their own. */
        fun get(context: Context, api: Api): ShoppingStore = synchronized(this) {
            val app = context.applicationContext
            val file = File(app.filesDir, "shopping-list.json")
            shared?.takeIf { it.file == file }
                ?: ShoppingStore(file, api, onStuck = { ListSyncWorker.retry(app) }).also { shared = it }
        }
    }
}

/** Reads what the user typed the way the server does (shopping.py: parse_qty), to show it right away. */
object ListText {
    class Line(val name: String, val qty: Int, val checked: Boolean)

    private val ticked = Regex("""^\s*(?:[☑✓✔✅]|\[[xX]\])""")
    private val mark = Regex("""^\s*(?:[☐☑✓✔✅•\-*]|\[[ xX]?\])\s*""")
    private val eggs = Regex("""^(?:6|10|12|15|18|20|24|30)\s+ביצים.*""")
    private val sevenUp = Regex("""^7\s*(?:אפ|up)(?![\p{L}\p{N}_]).*""", RegexOption.IGNORE_CASE)
    private val diapers = Regex("""פמפרס|האגיס|חיתול|טיטול""")
    private val sizeAtEnd = Regex("""\s[1-7]$""")
    private val before = Regex("""^(\d{1,2})\s*(?:x|X|×|\*|יח'?|יחידות)?\s+(.+)$""")
    private val times = Regex("""^(.+?)\s*(?:x|X|×|\*)\s*(\d{1,2})$""")
    private val after = Regex("""^(.+?)\s+([1-9])$""")
    private val spaces = Regex("""\s+""")
    private val words = mapOf(
        "שני" to 2, "שתי" to 2, "זוג" to 2, "שלוש" to 3, "שלושה" to 3, "ארבע" to 4, "ארבעה" to 4, "חמש" to 5, "חמישה" to 5,
    )
    private val sizeWords = setOf("מידה", "שלב", "גודל", "מס", "מס'")

    /** A typed or pasted line; Keep's checkbox marks are dropped. Null when nothing is left.
     *  [isName]: a product's own name, where a number is its pack ("מגבונים 4*56") and not an amount. */
    fun parse(raw: String, isName: Boolean = false): Line? {
        val line = raw.replaceFirst(mark, "")
        val (n, name) = if (isName) 1 to line.trim() else quantity(line)
        return if (name.isEmpty()) null else Line(name.take(120), n, ticked.containsMatchIn(raw))
    }

    fun quantity(raw: String): Pair<Int, String> {
        val t = raw.trim()
        if (eggs.matches(t) || sevenUp.matches(t) || (diapers.containsMatchIn(t) && sizeAtEnd.containsMatchIn(t))) return 1 to t
        val rest = t.substringAfter(' ', "").trim()
        words[t.substringBefore(' ')]?.let { if (rest.isNotEmpty()) return it to rest }
        before.find(t)?.let { return maxOf(1, it.groupValues[1].toInt()) to it.groupValues[2].trim() }
        times.find(t)?.let { return maxOf(1, it.groupValues[2].toInt()) to it.groupValues[1].trim() }
        after.find(t)?.let {
            val name = it.groupValues[1].trim()
            return if (name.split(spaces).last() in sizeWords) 1 to t else it.groupValues[2].toInt() to name
        }
        return 1 to t
    }
}
