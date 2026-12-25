package com.salesfinder.app.ui

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.Box
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.salesfinder.app.alerts.AlertsWorker
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ShoppingStore
import com.salesfinder.app.data.Settings
import com.salesfinder.app.data.StoreInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The user's stores (add / remove) and the deal-notifications switch. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StoresScreen(api: Api?, store: ShoppingStore, favorites: Set<String>, settings: Settings, onAddStore: () -> Unit,
                 onHidden: () -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var attempt by remember { mutableIntStateOf(0) }
    val state by rememberLoad(api, attempt) { (api ?: error("אין חיבור לשרת")).stores() }
    val all = (state as? Load.Ok)?.value
    // No favorites used to mean "every store": make that explicit, so removing one is possible.
    LaunchedEffect(all) {
        if (all != null && favorites.isEmpty()) settings.setFavorites(all.map { it.key }.toSet())
    }
    // A store just added is downloading its prices: check again until it's ready.
    val loading = all?.any { it.key in favorites && it.status == "loading" } == true
    LaunchedEffect(loading, attempt) {
        if (loading) { delay(4000); attempt++ }
    }
    val notify by settings.notifyAlerts.collectAsStateWithLifecycle(initialValue = false)
    fun enable() = scope.launch {
        settings.setNotifyAlerts(true)
        AlertsWorker.schedule(context, now = true)
    }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) enable()
    }

    fun remove(store: StoreInfo) {
        if (favorites.size <= 1) {
            Toast.makeText(context, "צריך להשאיר לפחות חנות אחת", Toast.LENGTH_SHORT).show()
            return
        }
        scope.launch {
            settings.setFavorites(favorites - store.key)
            val r = snackbar.showSnackbar("${shortName(store.label)} הוסרה", "ביטול", duration = SnackbarDuration.Long)
            if (r == SnackbarResult.ActionPerformed) settings.addFavorite(store.key)
            else runCatching { api?.removeStore(store.chain, store.storeId) }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text("הגדרות") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                val change: (Boolean) -> Unit = { on ->
                    when {
                        !on -> scope.launch { settings.setNotifyAlerts(false); AlertsWorker.cancel(context) }
                        Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                            context, Manifest.permission.POST_NOTIFICATIONS,
                        ) != PackageManager.PERMISSION_GRANTED -> askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        else -> enable()
                    }
                }
                Row(Modifier.fillMaxWidth().toggleable(notify, role = Role.Switch, onValueChange = change).padding(bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("התראות על מבצעים", style = MaterialTheme.typography.titleMedium)
                        Text("פעמיים ביום: מוצרים שאתם קונים שהוזלו בחנויות שלכם", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = notify, onCheckedChange = null)       // the whole row is the switch
                }
                HorizontalDivider()
            }
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("מוצרים מוסתרים", style = MaterialTheme.typography.titleMedium)
                        Text("מוצרים שלא מעניינים אתכם במבצעים, ואיך להחזיר אותם", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedButton(onClick = onHidden) { Text("ניהול") }
                }
                HorizontalDivider()
            }
            item {
                Box(Modifier.padding(vertical = 12.dp)) { HouseholdSection(api, store, favorites, settings) }
            }
            item {
                Text("החנויות שלכם", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 4.dp))
                Text("המחירים, המבצעים וההשוואות באפליקציה הם של החנויות האלה", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onAddStore, modifier = Modifier.padding(top = 8.dp)) {
                    Icon(Icons.Filled.Add, null)
                    Text("הוספת חנות", modifier = Modifier.padding(start = 6.dp))
                }
            }
            (state as? Load.Ok)?.value?.filter { it.key in favorites }?.takeIf { it.size > 1 }?.let { mine ->
                item(key = "usual") { UsualStoreSection(api, mine); HorizontalDivider() }
            }
            when (val s = state) {
                Load.Loading -> item { Text("טוען...") }
                is Load.Failed -> item { ErrorBox(s.message) { attempt++ } }
                is Load.Ok -> items(s.value.filter { it.key in favorites }, key = { it.key }) { store ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(store.label, style = MaterialTheme.typography.bodyLarge)
                            val problem = store.stale || store.status == "failed" || store.status == "missing"
                            Text(
                                when {
                                    store.status == "loading" -> "מורידים מחירים, זה לוקח עד כמה דקות..."
                                    store.status == "failed" -> "הורדת המחירים נכשלה, ננסה שוב בעדכון הבא"
                                    store.status == "missing" || store.stale -> "אין נתונים עדכניים"
                                    else -> "מחירים מ-${store.pricesAsOf?.let(::dateTime) ?: "?"}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        IconButton(onClick = { remove(store) }) { Icon(Icons.Filled.Close, "הסרת ${shortName(store.label)}") }
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}
