package com.salesfinder.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import com.salesfinder.app.data.CategoryCount
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Alert
import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.Place
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.salesfinder.app.data.Settings
import com.salesfinder.app.location.StoreLocator
import kotlinx.coroutines.launch
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.StorePrice

/**
 * One store's page: the store is named in the top bar, and its content is
 * split into two fixed tabs instead of one long scroll: the user's products that
 * are cheaper here, and everything the store sells for less than their other stores.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StoreScreen(
    api: Api?,
    favorites: Set<String>,
    settings: Settings,
    chain: String,
    storeId: String,
    name: String,
    index: Double?,
    onProduct: (String) -> Unit,
    onHidden: () -> Unit,
    onBack: () -> Unit,
) {
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    val client = api
    val hideYours = rememberKept("hideYours") { HideHere() }
    val hideCheaper = rememberKept("hideCheaper") { HideHere() }
    HideDialogs(hideYours, client, favorites)
    HideDialogs(hideCheaper, client, favorites)
    var stale by rememberKept("stale") { mutableStateOf(emptyList<com.salesfinder.app.data.StaleStore>()) }
    val yours by rememberLoadKept("yours", client, favorites, attempt = attempt) {
        (client ?: error("אין חיבור")).alerts(favorites).let { r ->
            stale = r.staleStores
            r.personal to (r.stores.firstOrNull { it.chain == chain && it.storeId == storeId }?.alerts.orEmpty())
        }
    }
    var category by rememberSaveable { mutableStateOf<String?>(null) }     // null = all
    val chips by rememberLoadKept("chips", client, favorites, attempt = attempt) {
        (client ?: error("אין חיבור")).categories(chain, storeId, favorites)
    }
    // The server searches the store's whole list, not only what is already on the phone.
    var filter by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }        // what was typed, once typing stops
    androidx.compose.runtime.LaunchedEffect(filter) {
        val typed = filter.trim()
        if (typed.isNotEmpty() && typed != query) kotlinx.coroutines.delay(300)
        query = typed
    }
    val cheaper = rememberPaged("cheaper", hideCheaper, client, favorites, chain, storeId, attempt, category, query,
        hideCheaper.outside) { c, offset, limit ->
        c.cheaperHere(chain, storeId, favorites, offset, limit, category, query)
    }

    val personal = (yours as? Load.Ok)?.value
    val yourCount = personal?.takeIf { it.first }?.second?.size
    // Start on the user's products when there are any here; once a tab is chosen, it stays.
    var chosen by rememberSaveable { mutableStateOf<Int?>(null) }
    val tab = chosen ?: if ((yourCount ?: 0) > 0) 0 else 1
    val openProduct = { code: String -> chosen = tab; onProduct(code) }
    // Each tab keeps its place in the list; a different category or search starts from the top.
    val yoursAt = rememberLazyListState()
    val cheaperAt = rememberSaveable(category, query, saver = LazyListState.Saver) { LazyListState() }

    // Where the app thinks the store is (map), fixable to the user's location. Not for online stores.
    val storeInfo by rememberLoad(client) { (client ?: error("אין חיבור")).stores() }
    val thisStore = (storeInfo as? Load.Ok)?.value?.firstOrNull { it.key == "$chain:$storeId" }
    var showMap by remember { mutableStateOf(false) }
    if (showMap && thisStore != null) StoreMapDialog(thisStore, settings) { showMap = false }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(shortName(name), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(address(name) ?: if (thisStore?.online == true) "חנות אונליין" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1)
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
                actions = {
                    IconButton(onClick = onHidden) { Icon(Icons.Filled.VisibilityOff, "מוצרים מוסתרים") }
                    if (thisStore != null && !thisStore.online) {
                        IconButton(onClick = { showMap = true }) { Icon(Icons.Filled.Place, "המיקום של החנות") }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            StaleNote(stale, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            LabelTabs(tab) {
                LabelTab(if (yourCount != null) "שלכם ($yourCount)" else "שלכם", tab == 0) { chosen = 0 }
                LabelTab("זול כאן", tab == 1) { chosen = 1 }
            }
            if (tab != 0) {
                val found = (chips as? Load.Ok)?.value.orEmpty()
                if (found.size > 1) CategoryChips(found, category) { category = it }
                OutlinedTextField(
                    value = filter, onValueChange = { filter = it }, singleLine = true,
                    placeholder = { Text("חיפוש ברשימה לפי שם מוצר") },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            Box(Modifier.weight(1f)) {
                when (tab) {
                    0 -> when (val s = yours) {
                        Load.Loading -> LoadingBox()
                        is Load.Failed -> ErrorBox(s.message) { attempt++ }
                        is Load.Ok -> YourProductsHere(s.value.first, s.value.second, yoursAt, hideYours, client, openProduct)
                    }
                    else -> PriceList(cheaper, cheaperAt, when {
                        query.isEmpty() -> "אין כרגע מוצרים שזולים כאן בפער ברור."
                        category != null -> "אין בקטגוריה הזו מוצר בשם הזה שזול כאן."
                        else -> "אין מוצר בשם הזה שזול כאן. מחיר של כל מוצר אפשר לבדוק ב\"כמה עולה...?\" במסך הבית."
                    }, hideCheaper, client, { attempt++ }, openProduct,
                        "זולים כאן בשקל לפחות מבכל שאר החנויות שלכם, במבצע או במחיר רגיל. קודם מוצרים נפוצים שחוסכים יותר.")
                }
            }
        }
    }
}

private const val PAGE = 30

/** "הכל · חלב וביצים (31) · מזווה (18) ...": narrows a long store list. */
@Composable
private fun CategoryChips(chips: List<CategoryCount>, selected: String?, onSelect: (String?) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(top = 8.dp)) {
        item { FilterChip(selected == null, onClick = { onSelect(null) }, label = { Text("הכל") }) }
        items(chips, key = { it.id }) { c ->
            FilterChip(selected == c.id, onClick = { onSelect(if (selected == c.id) null else c.id) },
                label = { Text("${c.label} (${c.count})") })
        }
    }
}

/** A ranked list loaded 30 at a time ("show more"). */
class Paged {
    var items by mutableStateOf<List<StorePrice>>(emptyList())
    var loading by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var hasMore by mutableStateOf(false)
    var loadMore: () -> Unit = {}
}

@Composable
private fun rememberPaged(
    name: String, hide: HideHere, api: Api?, vararg keys: Any?, fetch: suspend (Api, Int, Int) -> List<StorePrice>,
): Paged {
    // A new list comes from the server already without what was hidden.
    val paged = rememberKept(name, api, *keys) { hide.clear(); Paged() }
    val scope = rememberCoroutineScope()
    fun load(offset: Int) {
        val client = api ?: run { paged.error = "אין חיבור לשרת"; paged.loading = false; return }
        paged.loading = true
        scope.launch {
            try {
                val page = fetch(client, offset, PAGE + 1)      // one extra: is there more?
                paged.items = (paged.items + page.take(PAGE)).distinctBy { it.itemCode }
                paged.hasMore = page.size > PAGE
                paged.error = null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                paged.error = friendlyError(e)
            } finally {
                paged.loading = false
            }
        }
    }
    // The server skips what was hidden meanwhile, so count only what is still listed.
    paged.loadMore = { if (!paged.loading) load(paged.items.count { it.hideId !in hide.rows && it.name !in hide.names }) }
    androidx.compose.runtime.LaunchedEffect(paged) { if (paged.items.isEmpty()) load(0) }
    return paged
}

@Composable
private fun YourProductsHere(
    personal: Boolean, alerts: List<Alert>, at: LazyListState, hide: HideHere, api: Api?, onProduct: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    if (!personal) {
        Text("צלמו קבלה או הוסיפו מוצרים במסך \"הקניות שלנו\", ונראה כאן אילו מהם זולים בחנות הזו.",
            Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge)
        return
    }
    if (alerts.isEmpty()) {
        Text("אף אחד מהמוצרים שלכם לא זול כאן במיוחד כרגע.", Modifier.padding(24.dp),
            style = MaterialTheme.typography.bodyLarge)
        return
    }
    LazyColumn(state = at, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("מהמוצרים שאתם קונים: זולים כאן בשקל לפחות מבכל שאר החנויות שלכם, או במבצע גדול ששווה להצטייד בו", style = MaterialTheme.typography.bodySmall)
        }
        items(alerts, key = { it.product ?: it.itemCode }) { a ->
            val id = a.product ?: a.gtin ?: "${a.chain}:${a.itemCode}"
            val title = a.name ?: a.yourName ?: a.itemCode
            if (id in hide.rows) HiddenRow(title, { hide.undo(scope, api, id) }, { hide.similarTo = title })
            else PriceCard(a.asStorePrice(), title, highlight = true, note = alertNote(a), compact = true,
                onHide = { hide.hide(scope, api, id, title) },
                onClick = a.gtin?.let { g -> { onProduct(g.trimStart('0').padStart(13, '0')) } })
        }
    }
}

@Composable
private fun PriceList(
    state: Paged, at: LazyListState, nothing: String, hide: HideHere, api: Api?, retry: () -> Unit,
    onProduct: (String) -> Unit, explain: String,
) {
    val scope = rememberCoroutineScope()
    val err = state.error
    when {
        state.items.isEmpty() && state.loading -> LoadingBox()
        state.items.isEmpty() && err != null -> ErrorBox(err, retry)
        else -> {
            // Hidden by word: gone. One by one: the row stays as "hidden · undo".
            val rows = state.items.filter { p -> p.name !in hide.names || p.hideId in hide.rows }
            LazyColumn(Modifier.closesKeyboardOnScroll(), state = at, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { Text(explain, style = MaterialTheme.typography.bodySmall) }
                if (rows.isEmpty()) item { Text(nothing) }
                items(rows, key = { it.itemCode }) { p ->
                    val title = p.name ?: p.itemCode
                    if (p.hideId in hide.rows) HiddenRow(title, { hide.undo(scope, api, p.hideId) }, { hide.similarTo = title })
                    else PriceCard(p, title, note = leadNote(p), compact = true,
                        onHide = { hide.hide(scope, api, p.hideId, title) },
                        onClick = { onProduct(p.gtin?.trimStart('0')?.padStart(13, '0') ?: p.itemCode) })
                }
                if (state.hasMore) item {
                    Box(Modifier.fillMaxWidth(), contentAlignment = androidx.compose.ui.Alignment.Center) {
                        if (state.loading) androidx.compose.material3.CircularProgressIndicator()
                        else androidx.compose.material3.OutlinedButton(onClick = state.loadMore) { Text("הצג עוד") }
                    }
                }
            }
        }
    }
}

/** How the server knows this product when hiding it. */
private val StorePrice.hideId: String get() = gtin ?: "$chain:$itemCode"

/** "₪2.40 פחות מחביב (16%)": the store this one beats, and by how much; and the usually-cheapest store, if beaten. */
private fun leadNote(p: StorePrice): String? = p.lead?.let { l ->
    val next = l.cheapestOther.store ?: l.cheapestOther.chain
    val beats = l.beatsCheapestStore?.takeIf { shortName(it) != shortName(next) }?.let { " · זול גם מ${shortName(it)}" } ?: ""
    "${shekel(l.saving)} פחות מ${shortName(next)} (${pct(l.pctBelow)})$beats"
}

/** "₪2.00 פחות מרמי לוי (12%)": the cheapest of the user's other stores for this product.
 *  "₪2.00 פחות ממוצר דומה ברמי לוי (12%)" when that store sells a similar one, not the same barcode. */
fun cheaperThan(a: Alert): String? = a.nearby?.takeIf { it.isDeal }?.let { n ->
    val store = shortName(n.cheapestOther.store ?: n.cheapestOther.chain)
    val than = if (n.cheapestOther.similar != null) "ממוצר דומה ב$store" else "מ$store"
    "${shekel(n.cheapestOther.price - a.effectivePrice)} פחות $than (${pct(n.pctBelow)})"
}

fun alertNote(a: Alert): String? = listOfNotNull(
    cheaperThan(a),
    a.nearby?.takeIf { it.isDeal }?.cheapestOther?.similar?.takeIf { it != a.name }?.let { "שם: $it" },
    a.yourName?.takeIf { a.match == "approximate" && it != a.name }?.let { "בקבלה: $it" },
    a.timesBought.takeIf { it > 1 }?.let { "קניתם $it פעמים" },
    "ברשימה שלכם".takeIf { a.watched },
).joinToString(" · ").ifEmpty { null }
