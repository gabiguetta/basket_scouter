package com.salesfinder.app.ui

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material.icons.filled.Remove
import com.salesfinder.app.data.TripStore
import com.salesfinder.app.data.PlanTrip
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ApiException
import com.salesfinder.app.data.ShoppingStore
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material3.Surface
import com.salesfinder.app.data.ListCandidate
import com.salesfinder.app.data.ListSuggestion
import com.salesfinder.app.data.ShoppingItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The household's shopping list, like a checklist note: type anything ("שיבולת שועל", "משהו לעוגה"),
 * nothing has to be found in the catalog. Suggestions from earlier lists and purchases are optional.
 * Pasting several lines (e.g. from Keep) adds one item per line. The other phone's changes show up
 * within seconds while the list is open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShoppingListScreen(api: Api?, store: ShoppingStore, favorites: Set<String>, onReceipt: () -> Unit = {}, onPlan: () -> Unit) {
    val items = store.items
    var editing by remember { mutableStateOf<ShoppingItem?>(null) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    fun add(texts: List<String>, product: String? = null, productName: String? = null) {
        val a = store.add(texts, product, productName).singleOrNull()?.takeIf { it.merged } ?: return
        // Already on the list: it got one more, not a second line. Say so, with a way back.
        scope.launch {
            val r = snackbar.showSnackbar("${a.item.text} כבר ברשימה: עכשיו ×${a.item.qty}", actionLabel = "ביטול",
                duration = SnackbarDuration.Short)
            if (r == SnackbarResult.ActionPerformed) store.set(a.item.id, qty = a.qtyBefore)
        }
    }

    /** Deleting is one tap next to the tick box, and it's gone from both phones: say so, with a way back. */
    fun remove(gone: List<ShoppingItem>, say: String, delete: () -> Unit) {
        delete()
        scope.launch {
            val r = snackbar.showSnackbar(say, actionLabel = "ביטול", duration = SnackbarDuration.Short)
            if (r == SnackbarResult.ActionPerformed) store.restore(gone)
        }
    }
    fun delete(item: ShoppingItem) = remove(listOf(item), "${item.text} נמחק מהרשימה") { store.delete(item.id) }

    // Keep in step with the other phone: check for its changes every few seconds while the screen is in front.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(store) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            store.sync()
            while (true) {
                delay(8_000)
                store.poll()
            }
        }
    }

    val open = items.filter { !it.checked }
    val done = items.filter { it.checked }

    // What the open items would cost: re-asked when they change (after a pause, as the list is edited)
    // and the server has the changes. Without a connection there's no price to show, rather than an old one.
    var plan by remember { mutableStateOf<com.salesfinder.app.data.ShoppingPlan?>(null) }
    val openKey = open.map { listOf(it.product, it.qty, it.text) }
    val sent = store.waiting == 0
    LaunchedEffect(api, openKey, sent, store.offline) {
        val client = api ?: return@LaunchedEffect
        if (openKey.isEmpty() || store.offline) { plan = null; return@LaunchedEffect }
        if (!sent) return@LaunchedEffect
        delay(800)
        plan = try {
            client.listPlan(favorites)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("רשימת קניות") }, actions = {
                if (done.isNotEmpty()) TextButton(onClick = {
                    remove(done, if (done.size == 1) "פריט אחד שנקנה נמחק" else "${done.size} פריטים שנקנו נמחקו") { store.clearChecked() }
                }) { Text("מחיקת מה שנקנה (${done.size})") }
            })
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
            AddField(api, onAdd = { texts, product, name -> add(texts, product, name) })
            if (store.offline) OfflineNote(store.waiting, store.syncedAt)
            when {
                items.isEmpty() && !store.everSynced && !store.offline -> LoadingBox()
                items.isEmpty() -> EmptyList()
                else -> LazyColumn(Modifier.fillMaxSize().closesKeyboardOnScroll(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(open, key = { it.id }) { item ->
                        ItemRow(item,
                            onCheck = { store.set(item.id, checked = it) },
                            onDelete = { delete(item) },
                            onClick = { editing = item })
                    }
                    if (open.isNotEmpty()) item(key = "trip") {
                        TripCard(plan?.trip, onPlan)
                        StaleNote(plan?.staleStores.orEmpty(), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    }
                    if (done.isNotEmpty() && store.askReceipt) item(key = "receipt") { ReceiptPrompt(onReceipt) }
                    if (done.isNotEmpty()) {
                        item(key = "done") {
                            Text("נקנו (${done.size})", style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp))
                        }
                        items(done, key = { it.id }) { item ->
                            ItemRow(item,
                                onCheck = { store.set(item.id, checked = it) },
                                onDelete = { delete(item) },
                                onClick = { editing = item })
                        }
                    }
                }
            }
        }
    }

    editing?.let { item ->
        var qty by remember(item.id) { mutableIntStateOf(item.qty) }
        EditItemDialog(api, favorites, item, serverId = { if (store.offline) null else store.serverId(item.id) }, onDismiss = { editing = null },
            qty = qty, onQty = { qty = it }) { text, product, productName, unlink ->
            editing = null
            store.set(item.id, text = text.takeIf { it != item.text }, product = product, productName = productName,
                unlink = unlink, qty = qty.takeIf { it != item.qty })
        }
    }
}

/** Right after shopping, while the receipt is still in hand. */
@Composable
private fun ReceiptPrompt(onReceipt: () -> Unit) {
    Card(onClick = onReceipt, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.PhotoCamera, null)
            Spacer(Modifier.width(12.dp))
            Column {
                Text("סיימתם? צלמו את הקבלה", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("כך נדע מה אתם קונים ובכמה.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** The list still works from the phone's own copy; say what that means for what's on screen. */
@Composable
private fun OfflineNote(waiting: Int, syncedAt: Long) {
    val list = if (syncedAt > 0) "אין חיבור. הרשימה כפי שהייתה ${whenText(syncedAt)}."
    else "אין חיבור, והרשימה המשותפת עוד לא התקבלה."
    val mine = when (waiting) {
        0 -> ""
        1 -> " שינוי אחד שלכם יישלח כשהחיבור יחזור."
        else -> " $waiting שינויים שלכם יישלחו כשהחיבור יחזור."
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.CloudOff, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(list + mine, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** "ב-14:20", "אתמול ב-14:20" or "ב-23/12". */
internal fun whenText(at: Long, now: Long = System.currentTimeMillis()): String {
    val zone = java.time.ZoneId.systemDefault()
    val t = java.time.Instant.ofEpochMilli(at).atZone(zone)
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val hour = "%02d:%02d".format(java.util.Locale.US, t.hour, t.minute)
    return when (t.toLocalDate()) {
        today -> "ב-$hour"
        today.minusDays(1) -> "אתמול ב-$hour"
        else -> "ב-${t.dayOfMonth}/${t.monthValue}"
    }
}

@Composable
private fun EmptyList() {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text("הרשימה ריקה", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.padding(4.dp))
        Text("כתבו מה צריך לקנות, במילים שלכם. אפשר גם להדביק רשימה שלמה מ-Keep, שורה לכל פריט.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** Free-text entry with optional suggestions from earlier lists and purchases. */
@Composable
private fun AddField(api: Api?, onAdd: (List<String>, String?, String?) -> Unit) {
    var text by remember { mutableStateOf("") }
    var suggestions by remember { mutableStateOf<List<ListSuggestion>>(emptyList()) }
    LaunchedEffect(text) {
        val q = text.trim()
        if (q.isEmpty() || '\n' in text || api == null) { suggestions = emptyList(); return@LaunchedEffect }
        delay(250)
        suggestions = tryLoad { api.listSuggest(q) }.getOrDefault(emptyList())
            .filter { it.text != q }.take(5)
    }
    fun submit() {
        onAdd(text.lines(), null, null)
        text = ""; suggestions = emptyList()
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { v ->
                // A newline means Enter (some keyboards send it instead of Done) or a pasted list:
                // either way, add every non-blank line.
                if ('\n' in v) {
                    if (v.isNotBlank()) onAdd(v.lines(), null, null)
                    text = ""; suggestions = emptyList()
                } else text = v
            },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("מה צריך לקנות?") },
            singleLine = false,
            maxLines = 3,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            trailingIcon = {
                IconButton(onClick = { submit() }, enabled = text.isNotBlank()) { Icon(Icons.Filled.Add, "הוספה") }
            },
        )
        if (suggestions.isNotEmpty()) {
            Card(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                suggestions.forEach { s ->
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            onAdd(listOf(s.text), s.product, if (s.product != null) s.text else null)
                            text = ""; suggestions = emptyList()
                        }.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(if (s.source == "bought") Icons.Filled.ShoppingCart else Icons.Filled.History, null,
                            Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(10.dp))
                        Text(s.text, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (s.source == "bought") Text("קניתם", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun ItemRow(item: ShoppingItem, onCheck: (Boolean) -> Unit, onDelete: () -> Unit, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 4.dp, end = 4.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(item.checked, onCheckedChange = onCheck, modifier = Modifier.semantics { contentDescription = item.text })
        Column(Modifier.weight(1f)) {
            Text(
                if (item.qty > 1) "${item.text}  ×${item.qty}" else item.text,
                style = MaterialTheme.typography.bodyLarge,
                textDecoration = if (item.checked) TextDecoration.LineThrough else null,
                color = if (item.checked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            )
            item.productName?.takeIf { it != item.text && !item.checked }?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Link, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Filled.Close, "מחיקת ${item.text}", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Rename an item, and optionally tie it to a specific product (or untie it). Tying is never required:
 * without it, prices are found by the words.
 */
@Composable
fun EditItemDialog(
    api: Api?, favorites: Set<String>, item: ShoppingItem,
    /** The line's id on the server; null while it was only added on this phone. */
    serverId: () -> Long?,
    onDismiss: () -> Unit,
    qty: Int? = null, onQty: ((Int) -> Unit)? = null,
    onSave: (text: String, product: String?, productName: String?, unlink: Boolean) -> Unit,
) {
    var text by remember { mutableStateOf(item.text) }
    val candidates by rememberLoad(api, item.id, favorites) {
        val offline = "בלי חיבור אפשר לשנות שם וכמות. מוצר מסוים בוחרים כשיש חיבור."
        val id = serverId() ?: error(offline)
        try {
            (api ?: error(offline)).listCandidates(id, favorites)
        } catch (e: ApiException) {
            throw e
        } catch (e: java.io.IOException) {
            error(offline)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("פריט ברשימה") },
        text = {
            Column {
                OutlinedTextField(text, { text = it.replace("\n", "") }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("מה לקנות") })
                if (qty != null && onQty != null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("כמות", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    IconButton(onClick = { onQty(qty - 1) }, enabled = qty > 1) { Icon(Icons.Filled.Remove, "פחות") }
                    Text("$qty", style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { onQty(qty + 1) }, enabled = qty < 99) { Icon(Icons.Filled.Add, "עוד") }
                }
                Spacer(Modifier.padding(6.dp))
                if (item.productName != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Link, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(6.dp))
                        Text(item.productName, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { onSave(text.trim().ifEmpty { item.text }, null, null, true) }) { Text("ביטול הקישור") }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 6.dp))
                }
                Text(if (item.productName == null) "מוצר מסוים? (לא חובה)" else "או מוצר אחר:",
                    style = MaterialTheme.typography.labelLarge)
                Text("בלי לבחור, נחפש לפי המילים את האפשרות הזולה.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.padding(4.dp))
                when (val c = candidates) {
                    Load.Loading -> Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }
                    is Load.Failed -> Text(c.message, style = MaterialTheme.typography.bodySmall)
                    is Load.Ok -> if (c.value.isEmpty()) Text("לא מצאנו מוצרים מתאימים בחנויות שלכם.",
                        style = MaterialTheme.typography.bodySmall)
                    else LazyColumn(Modifier.heightIn(max = 280.dp)) {
                        items(c.value.filter { it.gtin != item.product }, key = { it.gtin }) { cand ->
                            CandidateRow(cand) { onSave(text.trim().ifEmpty { item.text }, cand.gtin, cand.name, false) }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text.trim().ifEmpty { item.text }, null, null, false) }) { Text("שמירה") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("ביטול") } },
    )
}

@Composable
private fun CandidateRow(c: ListCandidate, onPick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable(onClick = onPick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(c.name ?: c.gtin, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val info = listOfNotNull(
                c.bought.takeIf { it > 0 }?.let { "קניתם ${it} פעמים" },
                c.fromPrice?.let { "החל מ-${shekel(it)}" },
            ).joinToString(" · ")
            if (info.isNotEmpty()) Text(info, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}


/**
 * By default the list is bought at the usual store, and then there's nothing to say. The card speaks
 * up when another option would change that (the cheapest store saves enough to be worth the trip, an
 * online order costs about the same with delivery), and for sales on list items at pass-by stores.
 */
@Composable
private fun TripCard(trip: PlanTrip?, onDetails: () -> Unit) {
    if (trip == null) return
    val compare = trip.cheapest != null || trip.online != null
    if (!compare && trip.dropIn.isEmpty()) {
        TextButton(onClick = onDetails, modifier = Modifier.padding(horizontal = 8.dp)) { Text("כמה תעלה הרשימה בכל חנות") }
        return
    }
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (compare) {
                Text("הרשימה (${trip.pricedItems} פריטים) תעלה", style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold)
                val base = trip.usual?.estimated
                trip.usual?.let { TripRow("ב${shortName(it.store ?: it.chain)} (הרגילה)", it.estimated, null, it) }
                trip.cheapest?.let { TripRow("ב${shortName(it.store ?: it.chain)}", it.estimated, base, it) }
                trip.online?.let { TripRow("ב${shortName(it.store ?: it.chain)}, עם משלוח", it.withDelivery ?: it.estimated, base, it) }
                Text("על אותם פריטים ואותן כמויות: מה שחסר בחנות נספר לפי מחירו בחנות אחרת.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            trip.dropIn.forEach { d ->
                if (compare) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Text("אם אתם עוברים ב${shortName(d.store ?: d.chain)}:", style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold)
                d.items.forEach { x ->
                    Text("${x.text}: ${shekel(x.price)} במקום ${shekel(x.instead)}" + (x.offer?.let { " · $it" } ?: "") +
                        (x.buy?.takeIf { it > x.qty }?.let { " · " + buyMoreText(x.qty, it, x.pay ?: x.price) } ?: ""),
                        style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton(onClick = onDetails) { Text("כמה תעלה הרשימה בכל חנות") }
        }
    }
}

@Composable
private fun TripRow(label: String, amount: Double, base: Double?, s: TripStore) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (s.buyMore.isNotEmpty()) Text("שימו לב: המחיר מחייב לקנות יותר מהמתוכנן (" +
                s.buyMore.take(3).joinToString(", ") { "${it.text}: ${it.buy} במקום ${it.qty}" } +
                (if (s.buyMore.size > 3) " ועוד ${s.buyMore.size - 3}" else "") + "), עוד ${shekel(s.extra)} בקופה",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            if (s.missing.isNotEmpty()) Text("אין שם: ${s.missing.joinToString(", ")}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(shekel(amount), style = MaterialTheme.typography.titleMedium)
            if (base != null) {
                val d = amount - base
                Text(when {
                    d <= -0.5 -> "${shekel(-d)} פחות"
                    d >= 0.5 -> "${shekel(d)} יותר"
                    else -> "אותו מחיר"
                }, style = MaterialTheme.typography.bodySmall,
                    color = if (d <= -0.5) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
