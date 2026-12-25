package com.salesfinder.app.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.unit.Dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Card
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.AddShoppingCart
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ShoppingStore
import com.salesfinder.app.data.ScanResult

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProductScreen(
    api: Api?, store: ShoppingStore, barcode: String, favorites: Set<String>, onProduct: (String) -> Unit = {},
    /** Set for produce and other items without a barcode, found by name ("עגבניה|1"). */
    nameKey: String? = null,
    /** To the scanner; [scanned]: this product was just scanned, so the next one probably will be too. */
    onScan: () -> Unit = {}, scanned: Boolean = false,
    onSearch: () -> Unit = {},
    onBack: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    val state by rememberLoad(api, barcode, nameKey, favorites, attempt) {
        val client = api ?: error("כתובת השרת לא תקינה")
        if (nameKey != null) client.lookupName(nameKey, favorites) else client.scan(barcode, favorites)
    }
    val scope = rememberCoroutineScope()
    var watched by remember(state) { mutableStateOf((state as? Load.Ok)?.value?.watched) }
    val snackbar = remember { androidx.compose.material3.SnackbarHostState() }
    Scaffold(
        snackbarHost = { androidx.compose.material3.SnackbarHost(snackbar) },
        floatingActionButton = {
            if (scanned && (state as? Load.Ok)?.value?.found == true) ExtendedFloatingActionButton(
                onClick = onScan, icon = { Icon(Icons.Filled.QrCodeScanner, null) }, text = { Text("סריקה נוספת") })
        },
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
                actions = {
                    val found = (state as? Load.Ok)?.value?.takeIf { it.found }
                    if (found != null && api != null) {
                        IconButton(onClick = {
                            scope.launch {
                                val name = found.product?.name ?: barcode
                                val gtin = barcode.takeIf { found.barcode.kind == "gtin" }
                                store.add(listOf(name), gtin, name.takeIf { gtin != null })
                                snackbar.showSnackbar("נוסף לרשימת הקניות")
                            }
                        }) { Icon(Icons.Filled.AddShoppingCart, "הוספה לרשימת הקניות") }
                    }
                    val w = watched
                    val canWatch = (state as? Load.Ok)?.value?.let { it.found && it.barcode.kind == "gtin" } == true
                    if (w != null && canWatch && api != null) {
                        TextButton(onClick = {
                            watched = !w
                            scope.launch {
                                runCatching { api.setWatched(barcode, !w) }
                                    .onSuccess {
                                        snackbar.showSnackbar(if (w) "הוסר מהמעקב"
                                            else "במעקב: המוצר יופיע ב\"שלכם\" כשיהיה זול יותר באחת החנויות שלכם")
                                    }
                                    .onFailure { watched = w }
                            }
                        }) {
                            Icon(if (w) Icons.Filled.Star else Icons.Filled.StarBorder, null)
                            Spacer(Modifier.width(4.dp))
                            Text(if (w) "במעקב" else "מעקב")
                        }
                    }
                },
            )
        },
    ) { padding ->
        when (val s = state) {
            Load.Loading -> LoadingBox()
            is Load.Failed -> ErrorBox(s.message) { attempt++ }
            is Load.Ok -> ScanResultList(s.value, Modifier.padding(padding), if (scanned) 88.dp else 16.dp, onScan, onSearch, onProduct)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScanResultList(
    r: ScanResult, modifier: Modifier, bottom: Dp, onScan: () -> Unit, onSearch: () -> Unit, onProduct: (String) -> Unit,
) {
    LazyColumn(
        modifier.fillMaxSize(),      // as wide as its text, it would sit on the wrong side
        contentPadding = PaddingValues(start = 16.dp, top = 16.dp, end = 16.dp, bottom = bottom),     // clear of the button
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!r.found) {
            item {
                val why = when {
                    r.barcode.kind == "invalid" -> "הברקוד לא נקרא נכון (${r.barcode.error ?: ""}). נסו לסרוק שוב."
                    r.note != null -> "תווית מחיר של החנות (מוצר שקיל) - אין לה מחיר להשוואה בין חנויות."
                    r.staleStores.isNotEmpty() -> "לא מצאנו את המוצר, אבל חסרים לנו מחירים. " + staleText(r.staleStores)
                    else -> "המוצר לא נמצא באף אחת מהחנויות שלכם."
                }
                Text(why, style = MaterialTheme.typography.bodyLarge)
            }
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onScan) { Text("סריקה נוספת") }
                    OutlinedButton(onClick = onSearch) { Text("חיפוש לפי שם") }
                }
            }
            return@LazyColumn
        }
        item {
            val p = r.product
            Text(p?.name ?: "מוצר", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            val size = listOfNotNull(
                p?.quantity?.let { q -> p.unit?.let { "${qty(q)} $it" } },
                "לק\"ג".takeIf { p?.isWeighted == true },
                p?.manufacturer?.takeIf { it.isNotBlank() && it != "לא ידוע" },
                r.barcode.digits.trimStart('0').takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            if (size.isNotEmpty()) Text(size, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Is this a fair price? Against what you paid, and your usual store.
        val usual = r.usualStore?.let { u -> r.stores.firstOrNull { it.chain == u.chain && it.storeId == u.storeId } }
        if (r.paid != null || (usual != null && usual != r.cheapest)) {
            item {
                Column {
                    r.paid?.let { paid ->
                        Text("שילמתם ${shekel(paid.price)}${paid.date?.let { " ב-${shortDate(it)}" } ?: ""}",
                            style = MaterialTheme.typography.bodyLarge)
                    }
                    if (usual != null && usual != r.cheapest) {
                        Text("בחנות הרגילה שלכם (${shortName(usual.store ?: usual.chain)}): ${shekel(usual.effectivePrice)}",
                            style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        if (r.staleStores.isNotEmpty()) item { StaleNote(r.staleStores) }
        fun title(p: com.salesfinder.app.data.StorePrice) = shortName(p.store ?: p.chain) + if (p === usual) " (הרגילה)" else ""
        fun note(p: com.salesfinder.app.data.StorePrice) = if (p.match == "similar") "מוצר דומה: ${p.name ?: ""}" else null
        r.cheapest?.let { best ->
            item { Text("הכי זול", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
            item { PriceCard(best, title(best), highlight = true, note = note(best)) }
        }
        val rest = r.stores.filter { it != r.cheapest }
        if (rest.isNotEmpty()) {
            item { Text("בשאר החנויות", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp)) }
            items(rest) { PriceCard(it, title(it), note = note(it)) }
        }
        if (r.notCarriedAt.isNotEmpty()) {
            item {
                Text(
                    "לא מופיע במחירון של: " + r.notCarriedAt.joinToString(", ") { shortName(it.store ?: it.chain) },
                    style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
                )
            }
        }
    }
}
