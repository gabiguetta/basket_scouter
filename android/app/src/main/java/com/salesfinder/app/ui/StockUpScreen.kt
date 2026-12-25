package com.salesfinder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddShoppingCart
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ShoppingStore
import com.salesfinder.app.data.CategoryCount
import com.salesfinder.app.data.StockUp
import kotlinx.coroutines.launch

private const val STOCK_PAGE = 30

/** Everything worth stocking up on now: the user's own products first, then long-lasting
 *  products on a big promotion that leaves the store the cheapest of theirs. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StockUpScreen(api: Api?, store: ShoppingStore, favorites: Set<String>, onProduct: (String) -> Unit,
                  onHidden: () -> Unit, onBack: () -> Unit) {
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    var attempt by rememberSaveable { mutableIntStateOf(0) }
    val hide = rememberKept("hide") { HideHere() }
    HideDialogs(hide, api, favorites)
    // Kept while a product is open, so back returns to the same place in the list.
    var items by rememberKept("items", favorites, category, attempt, hide.outside) {
        hide.clear()      // the server leaves out what was hidden
        mutableStateOf<List<StockUp>>(emptyList())
    }
    var chips by rememberKept("chips", favorites) { mutableStateOf<List<CategoryCount>>(emptyList()) }
    var allCount by rememberKept("allCount", favorites) { mutableStateOf<Int?>(null) }
    var stale by rememberKept("stale", favorites) { mutableStateOf(emptyList<com.salesfinder.app.data.StaleStore>()) }
    var total by rememberKept("total", favorites, category, attempt, hide.outside) { mutableIntStateOf(0) }
    var loading by remember(category, attempt, hide.outside) { mutableStateOf(items.isEmpty()) }
    var error by remember(category, attempt) { mutableStateOf<String?>(null) }
    val at = rememberSaveable(category, saver = LazyListState.Saver) { LazyListState() }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    fun load(offset: Int) = scope.launch {
        val client = api ?: run { error = "אין חיבור"; loading = false; return@launch }
        loading = true
        runCatching { client.stockUp(favorites, offset, STOCK_PAGE, category) }
            .onSuccess { page ->
                items = if (offset == 0) page.items else (items + page.items).distinctBy { "${it.chain}:${it.storeId}:${it.itemCode}" }
                total = page.total
                stale = page.staleStores
                if (category == null) { chips = page.categories; allCount = page.total }
                error = null
            }
            .onFailure { error = friendlyError(it) }
        loading = false
    }
    LaunchedEffect(category, attempt, hide.outside) { if (items.isEmpty()) load(0) }

    // What is already on the shopping list (open items), so the cart shows it.
    val onList = store.items.filter { !it.checked }.mapNotNull { it.product?.trimStart('0') }.toSet()
    fun addToList(p: StockUp) = scope.launch {
        val name = p.name ?: return@launch
        store.add(listOf(name), p.gtin, name.takeIf { p.gtin != null })
        snackbar.showSnackbar("$name נוסף לרשימת הקניות")
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("כדאי להצטייד")
                        allCount?.let {
                            Text("$it מוצרים שנשמרים זמן רב, זולים ב-30% ומעלה מהמחיר הרגיל",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
                actions = { IconButton(onClick = onHidden) { Icon(Icons.Filled.VisibilityOff, "מוצרים מוסתרים") } },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (chips.isNotEmpty()) {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 8.dp)) {
                    item { FilterChip(category == null, onClick = { category = null }, label = { Text("הכל") }) }
                    items(chips, key = { it.id }) { c ->
                        FilterChip(category == c.id, onClick = { category = if (category == c.id) null else c.id },
                            label = { Text("${c.label} (${c.count})") })
                    }
                }
            }
            StaleNote(stale, Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            val err = error
            when {
                items.isEmpty() && loading -> LoadingBox()
                items.isEmpty() && err != null -> ErrorBox(err) { attempt++ }
                items.isEmpty() -> Text("אין כרגע מבצעי הצטיידות בחנויות שלכם.", Modifier.padding(24.dp),
                    style = MaterialTheme.typography.bodyLarge)
                else -> LazyColumn(state = at, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Hidden by word: gone. One by one: the row stays as "hidden · undo".
                    val shown = items.filter { it.yours || it.name !in hide.names || it.hideId in hide.rows }
                    // The server's answers skip what was hidden meanwhile.
                    val listed = shown.count { it.hideId !in hide.rows }
                    val firstOther = shown.indexOfFirst { !it.yours }
                    shown.forEachIndexed { i, p ->
                        if (i == 0 && p.yours) item(key = "h-yours") { SectionTitle("מוצרים שלכם") }
                        if (i == firstOther) item(key = "h-all") {
                            SectionTitle(if (firstOther == 0) "הזולים ביותר בחנויות שלכם" else "עוד מבצעים בחנויות שלכם")
                        }
                        item(key = "${p.chain}:${p.storeId}:${p.itemCode}") {
                            val title = p.name ?: p.itemCode
                            if (p.hideId in hide.rows) HiddenRow(title, { hide.undo(scope, api, p.hideId) }, { hide.similarTo = title })
                            else StockUpRow(p, onList = p.gtin?.trimStart('0') in onList,
                                onClick = p.gtin?.let { g -> { onProduct(g.trimStart('0').padStart(13, '0')) } },
                                onAdd = { addToList(p) }, onHide = { hide.hide(scope, api, p.hideId, title) })
                        }
                    }
                    if (listed < total) item(key = "more") {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            if (loading) CircularProgressIndicator()
                            else OutlinedButton(onClick = { load(listed) }) { Text("הצג עוד") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

@Composable
fun StockUpRow(p: StockUp, onList: Boolean, onClick: (() -> Unit)?, onAdd: (() -> Unit)?, onHide: (() -> Unit)? = null) {
    Card(
        Modifier.fillMaxWidth().let { m -> onClick?.let { m.clickable(onClick = it) } ?: m },
        colors = CardDefaults.cardColors(
            containerColor = if (p.yours) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(p.name ?: p.itemCode, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(stockUpPriceLine(p), style = MaterialTheme.typography.bodyMedium)
                Text(listOfNotNull(shortName(p.store ?: p.chain), endsLabel(p.ends),
                    if (p.variants > 1) "${p.variants} סוגים במחיר הזה" else null).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                StockUpConditions(p)
            }
            Text(ltr("-${pct(p.offPct)}"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                onAdd?.let { AddToListButton(onList, it) }
                onHide?.let { HideButton(it) }
            }
        }
    }
}

/** Puts a product on the shopping list; a filled cart once it's there. */
@Composable
fun AddToListButton(onList: Boolean, onAdd: () -> Unit) {
    if (onList) Icon(Icons.Filled.ShoppingCart, "ברשימת הקניות", Modifier.padding(12.dp), tint = MaterialTheme.colorScheme.primary)
    else IconButton(onClick = onAdd) { Icon(Icons.Filled.AddShoppingCart, "הוספה לרשימת הקניות") }
}

/** How the server knows this product when hiding it. */
internal val StockUp.hideId: String get() = product ?: gtin ?: "$chain:$itemCode"

/** What the price depends on: "בקנייה מעל 75 ש"ח · מוגבל ל-3". */
@Composable
fun StockUpConditions(p: StockUp) {
    val c = p.offer?.conditions.orEmpty()
    if (c.isNotEmpty()) Text(c.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}

/** "₪21.90 במקום ₪34.50" (the cheapest normal price at the user's stores), or for a multi-buy "₪5.00 ליח' בקניית 3 (במקום ₪8.90)". */
fun stockUpPriceLine(p: StockUp): String =
    if (p.buyQty > 1) "${shekel(p.price)} ליח' בקניית ${qty(p.buyQty)} (במקום ${shekel(p.regular)})"
    else "${shekel(p.price)} במקום ${shekel(p.regular)}"
