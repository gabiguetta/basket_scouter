package com.salesfinder.app

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import android.content.Intent
import android.os.Bundle
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.dp
import com.salesfinder.app.receipt.ReceiptJob
import androidx.lifecycle.lifecycleScope
import com.salesfinder.app.alerts.AlertsWorker
import com.salesfinder.app.alerts.ListSyncWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Receipt
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ShoppingStore
import com.salesfinder.app.data.Settings
import android.net.Uri
import androidx.navigation.NavType
import androidx.navigation.navArgument
import com.salesfinder.app.ui.AddStoreScreen
import com.salesfinder.app.ui.HiddenScreen
import com.salesfinder.app.ui.HomeScreen
import com.salesfinder.app.ui.ShoppingPlanScreen
import com.salesfinder.app.ui.ShoppingListScreen
import com.salesfinder.app.ui.MyProductsScreen
import com.salesfinder.app.ui.ReceiptDetailScreen
import com.salesfinder.app.ui.StoreScreen
import com.salesfinder.app.ui.LoadingBox
import com.salesfinder.app.ui.ProductScreen
import com.salesfinder.app.ui.ReceiptScreen
import com.salesfinder.app.ui.SalesFinderTheme
import com.salesfinder.app.ui.ScanScreen
import com.salesfinder.app.ui.StockUpScreen
import com.salesfinder.app.ui.SearchScreen
import com.salesfinder.app.ui.StoresScreen
import com.salesfinder.app.data.HouseholdSync
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.content.IntentCompat

class MainActivity : ComponentActivity() {
    /** A screen to open, from a notification tap. */
    private val openRoute = mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRoute.value = intent.getStringExtra(ReceiptJob.EXTRA_OPEN)
        takeShared(intent)
    }

    /** A receipt shared from another app (a photo, or a PDF from an online shop): start it in the receipt tab. */
    private fun takeShared(intent: Intent?) {
        val uris = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        ReceiptJob.addFiles(this, uris, fresh = true)
        openRoute.value = ReceiptJob.OPEN_RECEIPT
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            openRoute.value = intent?.getStringExtra(ReceiptJob.EXTRA_OPEN)
            takeShared(intent)
        }
        enableEdgeToEdge()
        val settings = Settings(applicationContext)
        lifecycleScope.launch {
            if (settings.notifyAlerts.first()) AlertsWorker.schedule(applicationContext)
            ListSyncWorker.schedule(applicationContext)
        }
        setContent {
            SalesFinderTheme {
                // Hebrew UI: right-to-left even when the phone's language is English.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    App(settings, openRoute.value) { openRoute.value = null }
                }
            }
        }
    }
}

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val tabs = listOf(
    Tab("home", "בית", Icons.Filled.Home),
    Tab("list", "רשימה", Icons.Filled.ShoppingCart),
    Tab("mine", "הקניות שלנו", Icons.Filled.Receipt),
)

/** The tab a screen belongs to, for highlighting it in the bottom bar. */
private fun tabOf(route: String?): String? = when {
    route == null -> null
    route.startsWith("store/") || route.startsWith("stores") -> "home"
    route.startsWith("receipts/") || route == "receipt" -> "mine"
    route.startsWith("list/") -> "list"
    route == "search" || route == "stock-up" -> "home"
    tabs.any { it.route == route } -> route
    else -> null      // a product, the scanner, hidden products: opened from any tab
}

@Composable
private fun App(settings: Settings, openRoute: String?, onOpened: () -> Unit) {
    val favorites by settings.favorites.collectAsStateWithLifecycle(initialValue = null)
    val deviceId by produceState<String?>(null) { value = settings.deviceId() }
    val favs = favorites
    val device = deviceId
    if (favs == null || device == null) {
        LoadingBox()
        return
    }
    val api = remember(device) { Api(BuildConfig.SERVER, device) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val store = remember(api) { ShoppingStore.get(context, api) }
    // Household: pull the shared store list whenever the app comes to the front; push the user's changes.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val currentFavs by androidx.compose.runtime.rememberUpdatedState(favs)
    androidx.compose.runtime.LaunchedEffect(api) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) { HouseholdSync.pull(api, settings, currentFavs) }
    }
    androidx.compose.runtime.LaunchedEffect(favs) { HouseholdSync.push(api, favs) }
    val nav = rememberNavController()
    val backStack by nav.currentBackStackEntryAsState()
    // A product page belongs to the tab it was opened from: that tab stays lit, and tapping it goes back to its start.
    var lastTab by rememberSaveable { mutableStateOf("home") }
    val ownTab = tabOf(backStack?.destination?.route)
    LaunchedEffect(ownTab) { if (ownTab != null) lastTab = ownTab }
    val current = ownTab ?: lastTab
    fun goTab(route: String) {
        if (route == current) {
            // Tapping the tab you're in goes back to its first screen (e.g. from a store page to home).
            if (backStack?.destination?.route != route && !nav.popBackStack(route, inclusive = false)) {
                nav.navigate(route) { popUpTo(nav.graph.findStartDestination().id); launchSingleTop = true }
            }
            return
        }
        lastTab = route      // the screen it comes back to may be a product, which doesn't say which tab it is in
        nav.navigate(route) {
            popUpTo(nav.graph.findStartDestination().id) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    /** The receipt screen sits on top of "הקניות שלנו", so back returns there. */
    fun openReceipt() {
        if (backStack?.destination?.route == "receipt") return
        goTab("mine")
        nav.navigate("receipt") { launchSingleTop = true }
    }

    Scaffold(
        // Each screen's own Scaffold/TopAppBar handles the status bar; don't pad for it twice.
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            NavigationBar {
                tabs.forEach { tab ->
                    NavigationBarItem(
                        selected = current == tab.route,
                        onClick = { goTab(tab.route) },
                        icon = {
                            BadgedBox(badge = {
                                if (tab.route == "mine") when {
                                    // The receipt upload continues in the background; show it on the tab.
                                    ReceiptJob.busy -> Badge(containerColor = MaterialTheme.colorScheme.primary) {
                                        CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 2.dp,
                                            color = MaterialTheme.colorScheme.onPrimary)
                                    }
                                    ReceiptJob.unseen -> Badge()
                                }
                            }) { Icon(tab.icon, contentDescription = null) }
                        },
                        label = { Text(tab.label, textAlign = TextAlign.Center) },
                    )
                }
            }
        },
    ) { padding ->
        NavHost(nav, startDestination = "home", modifier = Modifier.padding(padding).consumeWindowInsets(padding)) {
            composable("home") {
                HomeScreen(
                    api, store, favs, settings,
                    onStore = { s ->
                        nav.navigate("store/${s.chain}/${s.storeId}?name=${Uri.encode(s.name)}&index=${s.index ?: -1.0}")
                    },
                    onProduct = { code -> nav.navigate("product/$code") },
                    onSettings = { nav.navigate("stores") },
                    onSearch = { nav.navigate("search") },
                    onScan = { nav.navigate("scan") },
                    onReceipt = { openReceipt() },
                    onMyProducts = { goTab("mine") },
                    onList = { goTab("list") },
                    onPlan = { goTab("list"); nav.navigate("list/plan") },
                    onStockUp = { nav.navigate("stock-up") },
                )
            }
            composable("list") { ShoppingListScreen(api, store, favs, onReceipt = ::openReceipt, onPlan = { nav.navigate("list/plan") }) }
            composable("list/plan") {
                ShoppingPlanScreen(api, store, favs, onProduct = { code -> nav.navigate("product/$code") }) { nav.popBackStack() }
            }
            composable("scan") { ScanScreen(onBack = { nav.popBackStack() }) { code -> nav.navigate("product/$code") } }
            composable("stock-up") {
                StockUpScreen(api, store, favs, onProduct = { code -> nav.navigate("product/$code") }, onHidden = { nav.navigate("hidden") }) { nav.popBackStack() }
            }
            composable("receipt") { ReceiptScreen(api, favs) { if (!nav.popBackStack()) goTab("mine") } }
            composable("mine") {
                MyProductsScreen(
                    api, store, favs,
                    onProduct = { code -> nav.navigate("product/$code") },
                    onScan = { nav.navigate("scan") },
                    onReceipt = { id -> nav.navigate("receipts/$id") },
                    onNewReceipt = { openReceipt() },
                )
            }
            composable("stores") {
                StoresScreen(api, store, favs, settings, onAddStore = { nav.navigate("stores/add") },
                    onHidden = { nav.navigate("hidden") }) { nav.popBackStack() }
            }
            composable("hidden") { HiddenScreen(api, favs) { nav.popBackStack() } }
            composable("stores/add") { AddStoreScreen(api, favs, settings) { nav.popBackStack() } }
            composable(
                "store/{chain}/{storeId}?name={name}&index={index}",
                arguments = listOf(
                    navArgument("name") { type = NavType.StringType; defaultValue = "" },
                    navArgument("index") { type = NavType.FloatType; defaultValue = -1f },
                ),
            ) { e ->
                val args = e.arguments
                StoreScreen(
                    api, favs, settings,
                    chain = args?.getString("chain").orEmpty(),
                    storeId = args?.getString("storeId").orEmpty(),
                    name = args?.getString("name").orEmpty(),
                    index = args?.getFloat("index")?.takeIf { it >= 0 }?.toDouble(),
                    onProduct = { code -> nav.navigate("product/$code") },
                    onHidden = { nav.navigate("hidden") },
                    onBack = { nav.popBackStack() },
                )
            }
            composable("receipts/{id}") { e ->
                ReceiptDetailScreen(api, e.arguments?.getString("id")?.toLongOrNull() ?: -1, favs) { nav.popBackStack() }
            }
            composable("search") {
                SearchScreen(api, favs,
                    onProduct = { nav.navigate("product/$it") },
                    onNamed = { nav.navigate("product-name?key=${Uri.encode(it)}") },
                    onScan = { nav.navigate("scan") },
                ) { nav.popBackStack() }
            }
            composable("product-name?key={key}") { entry ->
                ProductScreen(api, store, "", favs, onProduct = { nav.navigate("product/$it") },
                    nameKey = entry.arguments?.getString("key").orEmpty()) { nav.popBackStack() }
            }
            composable("product/{code}") { entry ->
                val scanned = remember(entry) { nav.previousBackStackEntry?.destination?.route == "scan" }
                ProductScreen(api, store, entry.arguments?.getString("code").orEmpty(), favs, onProduct = { nav.navigate("product/$it") },
                    onScan = { if (scanned) nav.popBackStack() else nav.navigate("scan") }, scanned = scanned,
                    onSearch = { nav.navigate("search") }) { nav.popBackStack() }
            }
        }
    }
    LaunchedEffect(openRoute) {
        when {
            openRoute == null -> Unit
            openRoute == ReceiptJob.OPEN_RECEIPT -> { openReceipt(); onOpened() }
            openRoute == "scan" -> { nav.navigate("scan") { launchSingleTop = true }; onOpened() }     // icon shortcut
            tabs.any { it.route == openRoute } -> {
                nav.navigate(openRoute) {
                    popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
                onOpened()
            }
        }
    }
}
