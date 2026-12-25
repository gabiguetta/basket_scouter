package com.salesfinder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.AddShoppingCart
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Alert
import com.salesfinder.app.data.AlertsResult
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ShoppingStore
import com.salesfinder.app.data.Overview
import com.salesfinder.app.data.Settings
import com.salesfinder.app.location.StoreLocator
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

/** A store as the home screen lists it. */
data class StoreRow(
    val chain: String,
    val storeId: String,
    val name: String,
    /** 100 = typical prices; 88 = 12% cheaper. Null when not enough overlap. */
    val index: Double?,
    val yours: Int,
) {
    val key get() = "$chain:$storeId"
}

/**
 * Home, in the order the household uses it: look up a price (search / scan); "you're in X"
 * when in a store; what's worth stocking up on now; the shopping list and where it's cheapest;
 * then the stores, cheapest first (a store's deals live on its own page).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    api: Api?,
    store: ShoppingStore,
    favorites: Set<String>,
    settings: Settings,
    onStore: (StoreRow) -> Unit,
    onProduct: (String) -> Unit,
    onSettings: () -> Unit,
    onReceipt: () -> Unit,
    onMyProducts: () -> Unit,
    onSearch: () -> Unit = {},
    onScan: () -> Unit = {},
    onList: () -> Unit = {},
    onPlan: () -> Unit = {},
    onStockUp: () -> Unit = {},
) {
    var attempt by remember { mutableIntStateOf(0) }
    // The last data shown: kept on screen while refreshing, and when a refresh fails.
    var shown by rememberKept("home") { mutableStateOf<Pair<Overview, AlertsResult?>?>(null) }
    var refreshFailed by remember { mutableStateOf(false) }
    val hide = rememberKept("hide") { HideHere() }
    HideDialogs(hide, api, favorites)
    // Hiding by word can take out several rows: load the card again so others take their place
    LaunchedEffect(hide.names) { if (hide.names.isNotEmpty()) attempt++ }
    // Both answers arrive together, so the page draws once instead of shifting as the second lands.
    val loaded by rememberLoad(api, favorites, attempt) {
        val client = api ?: error("אין חיבור לשרת")
        coroutineScope {
            val alerts = async { runCatching { client.home(favorites) }.getOrNull() }
            client.overview(favorites) to alerts.await()
        }
    }

    // Which store am I in? Checked each time the app comes to the front, only with permission.
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(StoreLocator.hasPermission(context)) }
    val promptDismissed by settings.locationPromptDismissed.collectAsStateWithLifecycle(initialValue = true)
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        granted = r.values.any { it }
        if (!granted) scope.launch { settings.dismissLocationPrompt() }
    }
    // The open items of the shared list, refreshed whenever home comes back to the front.
    val listOpen = if (store.everSynced || store.items.isNotEmpty()) store.items.filter { !it.checked }.map { it.text } else null
    LaunchedEffect(store) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { store.sync() } }
    var hereKey by remember { mutableStateOf<String?>(null) }
    var notHere by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(api, granted, favorites) {
        val client = api ?: return@LaunchedEffect
        if (!granted) return@LaunchedEffect
        val mine = runCatching { client.stores() }.getOrNull()
            ?.filter { !it.online && (favorites.isEmpty() || it.key in favorites) } ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val coords = StoreLocator.storeCoords(context, settings, mine)
            val here = StoreLocator.currentLocation(context) ?: return@repeatOnLifecycle
            hereKey = StoreLocator.storeHere(here, coords, mine.map { it.key })?.first
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("מה משתלם היום") },
                actions = {
                    IconButton(onClick = { attempt++ }) { Icon(Icons.Filled.Refresh, "רענון") }
                    IconButton(onClick = onSettings) { Icon(Icons.Filled.Settings, "הגדרות") }
                },
            )
        },
    ) { padding ->
        LaunchedEffect(loaded) {
            when (val o = loaded) {
                is Load.Ok -> { shown = o.value; refreshFailed = false; hide.clear() }   // the server leaves out what was hidden
                is Load.Failed -> refreshFailed = shown != null
                Load.Loading -> Unit
            }
        }
        Column(Modifier.padding(padding)) {
          SearchEntry(onSearch, onScan, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
          Box(Modifier.weight(1f)) {
            val data = (loaded as? Load.Ok)?.value ?: shown
            when {
                data == null && loaded is Load.Failed -> Column {
                    Box(Modifier.weight(1f)) { ErrorBox((loaded as Load.Failed).message) { attempt++ } }
                    // The list is on the phone and opens without the server: in a store it's what's needed
                    if (!listOpen.isNullOrEmpty()) androidx.compose.material3.OutlinedButton(
                        onClick = onList, modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) { Text("רשימת הקניות זמינה גם בלי חיבור (${listOpen.size})") }
                }
                data == null -> LoadingBox()
                else -> HomeContent(
                    data.first, data.second,
                    refreshFailed = refreshFailed && loaded is Load.Failed,
                    onRetry = { attempt++ },
                    hereKey = hereKey?.takeIf { it != notHere },
                    onNotHere = { notHere = hereKey },
                    askLocation = !granted && !promptDismissed,
                    onAllowLocation = {
                        askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    },
                    onNoLocation = { scope.launch { settings.dismissLocationPrompt() } },
                    onStore, onProduct, onReceipt, onMyProducts,
                    listOpen = listOpen, onList = onList, onPlan = onPlan, onStockUp = onStockUp,
                    hide = hide, onHide = { p -> hide.hide(scope, api, p.hideId, p.name ?: p.itemCode) },
                    onUndoHide = { p -> hide.undo(scope, api, p.hideId) },
                    onShoppingList = store.items.filter { !it.checked }.mapNotNull { it.product?.trimStart('0') }.toSet(),
                    onAddToList = { name, gtin -> name?.let { n -> store.add(listOf(n), gtin, n.takeIf { gtin != null }) } },
                )
            }
            // Over the list, not in it: a row that comes and goes would move the list on every return
            if (data != null && loaded == Load.Loading) LinearProgressIndicator(Modifier.fillMaxWidth())
          }
        }
    }
}

@Composable
private fun HomeContent(
    o: Overview,
    alerts: AlertsResult?,
    refreshFailed: Boolean,
    onRetry: () -> Unit,
    hereKey: String?,
    onNotHere: () -> Unit,
    askLocation: Boolean,
    onAllowLocation: () -> Unit,
    onNoLocation: () -> Unit,
    onStore: (StoreRow) -> Unit,
    onProduct: (String) -> Unit,
    onReceipt: () -> Unit,
    onMyProducts: () -> Unit,
    listOpen: List<String>?,
    onList: () -> Unit,
    onPlan: () -> Unit,
    onStockUp: () -> Unit,
    hide: HideHere,
    onHide: (com.salesfinder.app.data.StockUp) -> Unit,
    onUndoHide: (com.salesfinder.app.data.StockUp) -> Unit,
    onShoppingList: Set<String>,
    onAddToList: (name: String?, gtin: String?) -> Unit,
) {
    val index = o.priceIndex.stores.associateBy { "${it.chain}:${it.storeId}" }
    val yours = alerts?.stores.orEmpty().associate { "${it.chain}:${it.storeId}" to it.alerts.size }
    // Cheapest first: each store is compared with the cheapest one ("18% יקרה מרמי לוי").
    val rows = o.stores.map { s ->
        val k = "${s.chain}:${s.storeId}"
        StoreRow(s.chain, s.storeId, s.store ?: s.chain, index[k]?.index, if (alerts?.personal == true) yours[k] ?: 0 else 0)
    }.sortedWith(compareBy<StoreRow> { it.index == null }.thenBy { it.index ?: 0.0 })
    val cheapest = rows.firstOrNull { it.index != null }
    val byKey = rows.associateBy { it.key }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (refreshFailed) item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("לא הצלחנו לרענן. מוצגים הנתונים הקודמים.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = onRetry) { Text("ניסיון נוסף") }
            }
        }
        alerts?.staleStores?.takeIf { it.isNotEmpty() }?.let { item { StaleNote(it) } }
        hereKey?.let { byKey[it] }?.let { here ->
            item {
                HereCard(here, alerts, onShoppingList, onAddToList, onStore = { onStore(here) }, onProduct = onProduct, onNotHere = onNotHere)
            }
        }
        if (alerts != null && !alerts.personal) item { GetStarted(onReceipt, onMyProducts) }
        alerts?.stockUp?.takeIf { it.isNotEmpty() }?.let { picks -> item {
            StockUpCard(picks, alerts.stockUpTotal, onList = onShoppingList, onAdd = { onAddToList(it.name, it.gtin) }, onProduct = onProduct,
                onAll = onStockUp, hide = hide, onHide = onHide, onUndoHide = onUndoHide)
        } }
        listOpen?.let { open -> item { ListCard(open, onList, onPlan) } }
        if (askLocation) item { LocationPrompt(onAllowLocation, onNoLocation) }
        item {
            Text("החנויות שלכם, מהזולה ליקרה", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 4.dp))
            Text("לחצו על חנות לראות מה זול בה.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (rows.isEmpty()) item { Text("אין נתונים עדכניים לחנויות שבחרתם.") }
        else item {
            Card {
                rows.forEachIndexed { i, r ->
                    if (i > 0) HorizontalDivider()
                    StoreRowItem(r, cheapest) { onStore(r) }
                }
            }
        }
    }
}

/** The shared shopping list at a glance, and the way to where it's cheapest. */
@Composable
private fun ListCard(open: List<String>, onList: () -> Unit, onPlan: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onList)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (open.isEmpty()) "רשימת הקניות ריקה" else "ברשימת הקניות: ${open.size} ${if (open.size == 1) "פריט" else "פריטים"}",
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (open.isNotEmpty()) {
                Text(open.take(6).joinToString(" · ") + if (open.size > 6) " …" else "",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                OutlinedButton(onClick = onPlan) { Text("איפה הכי כדאי לקנות את הרשימה?") }
            } else {
                Text("מוסיפים ברשימה, ושניכם רואים אותה.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** What's worth a look in the store they're standing in: a real offer on the very product, at least ₪2 below
 *  their other stores, that isn't on the list already and wasn't bought in the last two weeks. */
internal fun worthTakingHere(alerts: List<com.salesfinder.app.data.Alert>, onList: Set<String>, today: java.time.LocalDate) = alerts.filter { a ->
    a.offer != null && a.gtin != null && a.match == "exact" && a.nearby?.cheapestOther?.similar == null && a.saving >= 2 &&
        a.gtin.trimStart('0') !in onList &&
        (a.lastBought?.take(10)?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }?.isBefore(today.minusDays(14)) ?: true)
}.sortedByDescending { it.saving }.take(3)

/** "You're in X": shown when the phone is inside one of the user's stores. */
@Composable
private fun HereCard(store: StoreRow, alerts: AlertsResult?, onList: Set<String>, onAdd: (name: String?, gtin: String?) -> Unit,
                     onStore: () -> Unit, onProduct: (String) -> Unit, onNotHere: () -> Unit) {
    // Decided once per visit: a product added from here stays, with a filled cart
    val here = remember(alerts, store.key) {
        worthTakingHere(alerts?.stores?.firstOrNull { "${it.chain}:${it.storeId}" == store.key }?.alerts.orEmpty(), onList, java.time.LocalDate.now())
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.LocationOn, null, tint = MaterialTheme.colorScheme.onTertiaryContainer)
                Spacer(Modifier.width(6.dp))
                Column {
                    Text("אתם ב${shortName(store.name)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("זיהינו לפי המיקום שלכם", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (here.isNotEmpty()) Text(if (alerts?.personal == true) "מוצרים שאתם קונים, במבצע כאן:" else "מבצעים בולטים כאן:",
                style = MaterialTheme.typography.bodyMedium)
            here.forEach { t ->
                Row(
                    Modifier.fillMaxWidth().clickable { t.gtin?.let { onProduct(it.trimStart('0').padStart(13, '0')) } ?: onStore() },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(t.name ?: t.yourName ?: t.itemCode, style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${shekel(t.effectivePrice)}${perKg(t)}" +
                            (t.offer?.buyQty?.takeIf { it > 1 }?.let { " ליח' בקניית ${qty(it)}" } ?: "") +
                            (cheaperThan(t)?.let { " · $it" } ?: ""), style = MaterialTheme.typography.bodySmall)
                        t.offer?.conditions?.takeIf { it.isNotEmpty() }?.let {
                            Text(it.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    AddToListButton(t.gtin?.trimStart('0') in onList) { onAdd(t.name ?: t.yourName, t.gtin) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onStore) { Text("מה זול כאן") }
                TextButton(onClick = onNotHere, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onTertiaryContainer)) { Text("אני לא שם") }
            }
        }
    }
}

/** Ask (once) to use location while the app is open. */
@Composable
private fun LocationPrompt(onAllow: () -> Unit, onNo: () -> Unit) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.LocationOn, null)
                Spacer(Modifier.width(6.dp))
                Text("לזהות באיזו חנות אתם?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            Text("כשתפתחו את האפליקציה בתוך אחת החנויות שלכם, נציג מיד את המבצעים בה. " +
                "המיקום נבדק רק כשהאפליקציה פתוחה, ולא יוצא מהטלפון.", style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAllow) { Text("אפשר") }
                TextButton(onClick = onNo) { Text("לא עכשיו") }
            }
        }
    }
}

/** No receipts or marked products yet: how to get personal deals. */
@Composable
private fun GetStarted(onReceipt: () -> Unit, onMyProducts: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("מבצעים על המוצרים שאתם קונים", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("צלמו קבלה או הוסיפו מוצרים, ונראה לכם איפה הם הכי זולים ומתי הם במבצע.",
                style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onReceipt) {
                    Icon(Icons.Filled.PhotoCamera, null); Spacer(Modifier.width(6.dp)); Text("צילום קבלה")
                }
                OutlinedButton(onClick = onMyProducts) {
                    Icon(Icons.Filled.AddShoppingCart, null); Spacer(Modifier.width(6.dp)); Text("הוספת מוצרים")
                }
            }
        }
    }
}

@Composable
private fun StoreRowItem(r: StoreRow, cheapest: StoreRow?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(shortName(r.name), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            address(r.name)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val (label, color) = rankLabel(r, cheapest)
            Text(label, style = MaterialTheme.typography.bodySmall, color = color)
        }
        if (r.yours > 0) {
            Badge("${r.yours} ${if (r.yours == 1) "מוצר" else "מוצרים"} שלכם", MaterialTheme.colorScheme.primary)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** "הכי זולה" / "יקרה ב-18% מרמי לוי": compared with the user's cheapest store. */
@Composable
private fun rankLabel(r: StoreRow, cheapest: StoreRow?): Pair<String, Color> {
    val idx = r.index ?: return "אין מספיק מוצרים להשוואה" to MaterialTheme.colorScheme.onSurfaceVariant
    val base = cheapest?.index ?: return indexLabel(idx)
    if (r.key == cheapest.key) return "הכי זולה מבין החנויות שלכם" to MaterialTheme.colorScheme.primary
    val d = 100 * (idx / base - 1)
    return if (d < 1) "בערך כמו ${shortName(cheapest.name)}" to MaterialTheme.colorScheme.primary
    else "יקרה ב-${pct(d)} מ${shortName(cheapest.name)}" to
        (if (d >= 10) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Long-lasting products on a big promotion (the user's own first): buy several now. Opens the whole list. */
@Composable
private fun StockUpCard(picks: List<com.salesfinder.app.data.StockUp>, total: Int, onList: Set<String>,
                        onAdd: (com.salesfinder.app.data.StockUp) -> Unit, onProduct: (String) -> Unit,
                        onAll: () -> Unit, hide: HideHere,
                        onHide: (com.salesfinder.app.data.StockUp) -> Unit,
                        onUndoHide: (com.salesfinder.app.data.StockUp) -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth().clickable(onClick = onAll), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("כדאי להצטייד", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text("מוצרים שנשמרים זמן רב, במבצע גדול עכשיו. כדאי לקנות כמה.",
                        style = MaterialTheme.typography.bodySmall)
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "כל המוצרים")
            }
            picks.take(5).filter { it.yours || it.name !in hide.names }.forEach { p ->
                val title = p.name ?: p.itemCode
                if (p.hideId in hide.rows) HiddenRow(title, { onUndoHide(p) }, { hide.similarTo = title })
                else Row(
                    Modifier.fillMaxWidth().clickable { p.gtin?.let { onProduct(it.trimStart('0').padStart(13, '0')) } },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(p.name ?: p.itemCode, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(listOfNotNull("${ltr("-${pct(p.offPct)}")} · ${stockUpPriceLine(p)} ב${shortName(p.store ?: p.chain)}",
                            endsLabel(p.ends)).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        StockUpConditions(p)
                    }
                    AddToListButton(p.gtin?.trimStart('0') in onList) { onAdd(p) }
                    HideButton { onHide(p) }
                }
            }
            if (total > picks.size) {
                androidx.compose.material3.FilledTonalButton(onClick = onAll, modifier = Modifier.fillMaxWidth()) {
                    Text("לכל $total המוצרים במבצע")
                }
            }
        }
    }
}

/** "זולה ב-12% מהממוצע" and its color. */
@Composable
fun indexLabel(index: Double?): Pair<String, Color> {
    val d = (index ?: return "אין מספיק נתוני השוואה" to MaterialTheme.colorScheme.onSurfaceVariant) - 100
    return when {
        abs(d) < 1 -> "מחירים כמו הממוצע" to MaterialTheme.colorScheme.onSurfaceVariant
        d < 0 -> "זולה ב-${pct(-d)} מהממוצע" to MaterialTheme.colorScheme.primary
        else -> "יקרה ב-${pct(d)} מהממוצע" to MaterialTheme.colorScheme.error
    }
}

private fun perKg(a: Alert) = if (a.isWeighted) " לק\"ג" else ""

/** Store labels carry the address in parentheses; drop it where space is short. */
fun shortName(label: String) = label.substringBefore(" (").trim()

/** The address part of a store label ("הסיבים 37"), if any. */
fun address(label: String): String? = label.substringAfter(" (", "").removeSuffix(")").trim().ifEmpty { null }
