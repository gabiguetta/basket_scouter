package com.salesfinder.app.ui

import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddShoppingCart
import androidx.compose.material.icons.filled.ShoppingCartCheckout
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import com.salesfinder.app.data.MyProduct
import com.salesfinder.app.data.ReceiptSummary
import com.salesfinder.app.data.SearchHit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * What the app knows the user buys, and where it came from:
 *  - Products: from receipts and marked "I buy this"; add by name or by scan, remove.
 *  - Receipts: each one, with the lines as read (misread lines can be dropped).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyProductsScreen(
    api: Api?, store: ShoppingStore, favorites: Set<String>, onProduct: (String) -> Unit, onScan: () -> Unit,
    onReceipt: (Long) -> Unit, onNewReceipt: () -> Unit = {},
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var attempt by remember { mutableIntStateOf(0) }
    val products by rememberLoadKept("products", api, attempt = attempt) { (api ?: error("אין חיבור")).myProducts() }
    val receipts by rememberLoadKept("receipts", api, attempt = attempt) { (api ?: error("אין חיבור")).receipts() }
    val snackbar = remember { SnackbarHostState() }

    Scaffold(
        topBar = { TopAppBar(title = { Text("הקניות שלנו") }) },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            NewReceiptButton(onNewReceipt, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            LabelTabs(tab) {
                LabelTab((products as? Load.Ok)?.value?.let { "מוצרים (${it.size})" } ?: "מוצרים", tab == 0) { tab = 0 }
                LabelTab((receipts as? Load.Ok)?.value?.let { "קבלות (${it.size})" } ?: "קבלות", tab == 1) { tab = 1 }
            }
            Box(Modifier.weight(1f)) {
                if (tab == 0) Products(api, store, products, snackbar, refresh = { attempt++ }, onProduct, onScan)
                else Receipts(api, favorites, receipts, retry = { attempt++ }, onReceipt)
            }
        }
    }
}

/** The tab's main action: every trip's receipt goes in here. Shows the upload while it runs. */
@Composable
private fun NewReceiptButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val job = com.salesfinder.app.receipt.ReceiptJob
    androidx.compose.material3.Button(onClick = onClick, modifier = modifier.fillMaxWidth().height(56.dp)) {
        if (job.busy) {
            androidx.compose.material3.CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary)
            Spacer(Modifier.width(10.dp))
            Text("מעבדים את הקבלה…", style = MaterialTheme.typography.titleMedium)
        } else {
            Icon(androidx.compose.material.icons.Icons.Filled.PhotoCamera, null)
            Spacer(Modifier.width(10.dp))
            Text(if (job.unseen) "הקבלה מוכנה: לתוצאה" else "צילום קבלה", style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun Products(
    api: Api?, store: ShoppingStore, state: Load<List<MyProduct>>, snackbar: SnackbarHostState,
    refresh: () -> Unit, onProduct: (String) -> Unit, onScan: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<SearchHit>?>(null) }
    LaunchedEffect(query) {
        if (query.trim().length < 2) { hits = null; return@LaunchedEffect }
        delay(300)   // wait for the user to stop typing
        hits = runCatching { api?.search(query.trim()) }.getOrNull()
    }
    val mine = (state as? Load.Ok)?.value.orEmpty()
    val mineBarcodes = mine.mapNotNull { it.barcode }.toSet()

    // What's already on the shopping list (not yet bought), so a product shows as added.
    val onList = store.items.filter { !it.checked }.flatMap { listOfNotNull(it.product?.trimStart('0'), it.text) }.toSet()
    fun isOnList(p: MyProduct) = p.barcode?.trimStart('0') in onList || p.name in onList
    fun addToList(p: MyProduct) = scope.launch {
        val name = p.name ?: return@launch
        val gtin = p.barcode
        store.add(listOf(name), gtin, name.takeIf { gtin != null })
        snackbar.showSnackbar("$name נוסף לרשימת הקניות")
    }

    fun remove(p: MyProduct) = scope.launch {
        val client = api ?: return@launch
        val keys = listOf(p.product) + p.also     // the product and its variants
        if (runCatching { keys.forEach { client.removeMyProduct(it) } }.isFailure) return@launch
        refresh()
        val undo = snackbar.showSnackbar("${p.name ?: "המוצר"} הוסר", actionLabel = "ביטול", withDismissAction = true)
        if (undo == SnackbarResult.ActionPerformed) {
            runCatching { keys.forEach { client.restoreMyProduct(it, watch = p.watched && it == p.product) } }
            refresh()
        }
    }

    LazyColumn(Modifier.closesKeyboardOnScroll(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text("הוספת מוצר לפי שם") },
                leadingIcon = { Icon(Icons.Filled.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Filled.Close, "ניקוי") }
                    else IconButton(onClick = onScan) { Icon(Icons.Filled.QrCodeScanner, "הוספה בסריקה") }
                },
                modifier = Modifier.fillMaxWidth().padding(16.dp),
            )
        }
        hits?.let { found ->
            if (found.isEmpty()) item { Text("לא נמצא מוצר בשם הזה", Modifier.padding(horizontal = 16.dp)) }
            items(found, key = { "hit:${it.barcode}" }) { h ->
                val added = h.barcode in mineBarcodes
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(h.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull(h.manufacturer?.takeIf { it.isNotBlank() && it != "General" },
                            "נמכר ב-${h.chains} רשתות").joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                    if (added) Text("ברשימה", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    else IconButton(onClick = {
                        scope.launch {
                            if (runCatching { api?.setWatched(h.barcode.trimStart('0').padStart(13, '0'), true) }.isSuccess) {
                                refresh()
                                snackbar.showSnackbar("${h.name} נוסף")
                            }
                        }
                    }) { Icon(Icons.Filled.Add, "הוספה") }
                }
            }
            item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
        }
        when (state) {
            Load.Loading -> item { Text("טוען...", Modifier.padding(16.dp)) }
            is Load.Failed -> item { ErrorBox(state.message, refresh) }
            is Load.Ok -> {
                item {
                    Text(
                        if (mine.isEmpty()) "עדיין אין מוצרים. צלמו קבלה, חפשו מוצר למעלה או סרקו ברקוד."
                        else "על המוצרים האלה נתריע כשאחת החנויות שלכם זולה מהאחרות, או כשיש מבצע גדול",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                items(mine, key = { it.product }) { p ->
                    ProductRow(p, onProduct, onList = isOnList(p), onAddToList = { addToList(p) }) { remove(p) }
                }
            }
        }
    }
}

@Composable
private fun ProductRow(
    p: MyProduct, onProduct: (String) -> Unit, onList: Boolean, onAddToList: () -> Unit, onRemove: () -> Unit,
) {
    val barcode = p.barcode
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = barcode != null) { onProduct(barcode!!.trimStart('0').padStart(13, '0')) }
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(p.name ?: p.product, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val source = listOfNotNull(
                p.timesBought.takeIf { it > 0 }?.let { if (it == 1) "מקבלה" else "ב-$it קבלות" },
                "סימנתם".takeIf { p.watched },
                p.lastPaid?.let { "שילמתם ${shekel(it)}${if (p.perKg) " לק\"ג" else ""}" },
                p.lastStore?.let { "ב${shortName(it)}" },
            )
            Text(source.joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (p.variants.isNotEmpty()) Text("גם: ${p.variants.joinToString(", ")}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onList) Icon(Icons.Filled.ShoppingCartCheckout, "ברשימת הקניות",
            Modifier.padding(12.dp), tint = MaterialTheme.colorScheme.primary)
        else IconButton(onClick = onAddToList, enabled = p.name != null) {
            Icon(Icons.Filled.AddShoppingCart, "הוספה לרשימת הקניות")
        }
        IconButton(onClick = onRemove) { Icon(Icons.Filled.Close, "הסרה מהמוצרים שלי") }
    }
}

@Composable
private fun Receipts(api: Api?, favorites: Set<String>, state: Load<List<ReceiptSummary>>, retry: () -> Unit, onReceipt: (Long) -> Unit) {
    when (state) {
        Load.Loading -> LoadingBox()
        is Load.Failed -> ErrorBox(state.message, retry)
        is Load.Ok -> {
            if (state.value.isEmpty()) {
                Text("עדיין לא צילמתם קבלות. צלמו אחת בכפתור \"צילום קבלה\" למעלה.", Modifier.padding(24.dp))
                return
            }
            // Months that have receipts, newest first
            val months = state.value.mapNotNull { it.purchasedAt?.take(7) }.distinct().sortedDescending()
            LazyColumn(contentPadding = PaddingValues(16.dp)) {
                if (months.isNotEmpty()) item { MonthSummaryCard(api, favorites, months) }
                item {
                    Text("הקישו על קבלה לראות מה קראנו ממנה ולהסיר שורות שגויות",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 8.dp))
                }
                item {
                    Card {
                        state.value.forEachIndexed { i, r ->
                            if (i > 0) HorizontalDivider()
                            Row(
                                Modifier.fillMaxWidth().clickable { onReceipt(r.receiptId) }
                                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(shortName(r.store ?: r.chain), style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold)
                                    Text(listOfNotNull(r.purchasedAt?.take(16), "${r.lines} שורות").joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall)
                                }
                                r.total?.let { Text(shekel(it), style = MaterialTheme.typography.titleMedium) }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null)
                            }
                        }
                    }
                }
            }
        }
    }
}

private val HEBREW_MONTHS = listOf("ינואר", "פברואר", "מרץ", "אפריל", "מאי", "יוני", "יולי", "אוגוסט", "ספטמבר",
    "אוקטובר", "נובמבר", "דצמבר")

private fun monthName(ym: String) = ym.split("-").let { (y, m) -> "${HEBREW_MONTHS[m.toInt() - 1]} $y" }

/** The month's receipts: what they cost, and what moving them to other stores would save. */
@Composable
private fun MonthSummaryCard(api: Api?, favorites: Set<String>, months: List<String>) {
    var i by rememberSaveable { mutableIntStateOf(0) }
    val month = months[i.coerceIn(months.indices)]
    val summary by rememberLoad(api, favorites, month) { (api ?: error("אין חיבור")).summary(month, favorites) }
    Card(Modifier.padding(bottom = 12.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("סיכום ${monthName(month)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f))
                // "< >" on screen: the previous month on the left, the next on the right (user, 2026-12-25)
                IconButton(onClick = { i-- }, enabled = i > 0) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "חודש הבא") }
                IconButton(onClick = { i++ }, enabled = i < months.size - 1) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "חודש קודם") }
            }
            when (val s = summary) {
                Load.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is Load.Failed -> Text(s.message, style = MaterialTheme.typography.bodySmall)
                is Load.Ok -> {
                    val m = s.value
                    Text("${m.receipts} ${if (m.receipts == 1) "קבלה" else "קבלות"}, ${shekel(m.spent)} בסך הכל",
                        style = MaterialTheme.typography.bodyLarge)
                    m.bestSingleStore?.let {
                        Text("אותן קניות ב${shortName(it.store)} היו עולות ${shekel(it.saving)} פחות.",
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    }
                    if (m.splitSaving > (m.bestSingleStore?.saving ?: 0.0) + 1) {
                        Text("ואם קונים כל מוצר איפה שהוא הכי זול: ${shekel(m.splitSaving)} פחות.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (m.topOverpaid.isNotEmpty()) {
                        Text("שילמתם הכי הרבה יותר על:", style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp))
                        m.topOverpaid.take(3).forEach { o ->
                            Text("• ${o.name}: ${shekel(o.overpaid)} יותר" + (o.cheaperAt?.let { " (זול יותר ב${shortName(it)})" } ?: ""),
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Text("לפי המחירים היום בחנויות שלכם.", style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
