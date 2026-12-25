package com.salesfinder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.CatalogStore
import com.salesfinder.app.data.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Search every branch of the chains that publish prices, and add one to "my stores". */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddStoreScreen(api: Api?, favorites: Set<String>, settings: Settings, onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<Load<List<CatalogStore>>?>(null) }
    var adding by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    LaunchedEffect(query) {
        if (query.trim().length < 2) { results = null; return@LaunchedEffect }
        delay(300)
        results = Load.Loading
        results = try {
            Load.Ok((api ?: error("אין חיבור לשרת")).searchStores(query.trim()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Failed(friendlyError(e))
        }
    }

    fun add(s: CatalogStore) {
        val client = api ?: return
        if (adding != null) return
        adding = "${s.chain}:${s.storeId}"
        error = null
        scope.launch {
            try {
                val info = client.addStore(s.chain, s.storeId)
                // No favorites means "all stores": keep showing those, plus the new one.
                if (favorites.isEmpty()) settings.setFavorites(client.stores().map { it.key }.toSet() + info.key)
                else settings.addFavorite(info.key)
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                adding = null
            }
        }
    }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("הוספת חנות") },
            navigationIcon = { IconButton(onClick = onDone) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
        )
    }) { padding ->
        LazyColumn(Modifier.padding(padding).closesKeyboardOnScroll(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                OutlinedTextField(
                    value = query, onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    placeholder = { Text("עיר, רשת או סניף - למשל \"שופרסל רעננה\"") },
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp)) }
            }
            when (val r = results) {
                null -> item {
                    Text(
                        "כל הסניפים של הרשתות שמפרסמות מחירים לפי חוק המזון. חנויות אונליין בלבד וחנויות קטנות לא כלולות.",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp),
                    )
                }
                Load.Loading -> item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
                is Load.Failed -> item { Text(r.message, color = MaterialTheme.colorScheme.error) }
                is Load.Ok -> {
                    if (r.value.isEmpty()) item { Text("לא נמצאו סניפים. נסו שם עיר או רשת אחר.", modifier = Modifier.padding(top = 8.dp)) }
                    items(r.value, key = { "${it.chain}:${it.storeId}" }) { s ->
                        val key = "${s.chain}:${s.storeId.trimStart('0').ifEmpty { "0" }}"
                        val mine = key in favorites
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !mine) { add(s) }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(s.label, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    listOfNotNull(s.chainName, s.city, "אונליין".takeIf { s.online }, "כבר ברשימה שלכם".takeIf { mine })
                                        .joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                            when {
                                adding == "${s.chain}:${s.storeId}" -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                mine -> Icon(Icons.Filled.Check, "ברשימה", tint = MaterialTheme.colorScheme.primary)
                                else -> IconButton(onClick = { add(s) }) { Icon(Icons.Filled.Add, "הוספה") }
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
