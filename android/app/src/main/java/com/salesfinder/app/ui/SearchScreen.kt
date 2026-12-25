package com.salesfinder.app.ui

import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.text.KeyboardOptions
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.SearchResult
import kotlinx.coroutines.delay

/** The entry on home: looks like a search field, opens the search screen (or the scanner). */
@Composable
fun SearchEntry(onSearch: () -> Unit, onScan: () -> Unit, modifier: Modifier = Modifier) {
    Card(onClick = onSearch, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Search, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(12.dp))
            Text("כמה עולה...?", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            IconButton(onClick = onScan) { Icon(Icons.Filled.QrCodeScanner, "סריקת ברקוד") }
        }
    }
}

/** Type a name, see what it costs and where it's cheapest. Opening a result only looks. */
@Composable
fun SearchScreen(
    api: Api?,
    favorites: Set<String>,
    onProduct: (String) -> Unit,
    onNamed: (String) -> Unit,
    onScan: () -> Unit,
    onBack: () -> Unit,
) {
    var q by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SearchResult>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    // Not when coming back from a result: the keyboard would cover the list.
    LaunchedEffect(Unit) { if (q.isEmpty()) runCatching { focus.requestFocus() } }
    LaunchedEffect(q, favorites) {
        val text = q.trim()
        if (text.length < 2 || api == null) { results = null; failed = null; return@LaunchedEffect }
        delay(200)
        loading = true
        tryLoad { api.searchPrices(text, favorites) }
            .onSuccess { results = it; failed = null }
            .onFailure { failed = friendlyError(it) }
        loading = false
    }
    Scaffold { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Row(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") }
                OutlinedTextField(
                    value = q, onValueChange = { q = it },
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    placeholder = { Text("כמה עולה...? (במבה, עגבניות, חלב 3%)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    trailingIcon = {
                        if (q.isNotEmpty()) IconButton(onClick = { q = "" }) { Icon(Icons.Filled.Clear, "ניקוי") }
                        else IconButton(onClick = onScan) { Icon(Icons.Filled.QrCodeScanner, "סריקת ברקוד") }
                    },
                )
                Spacer(Modifier.width(8.dp))
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth()) else Spacer(Modifier.padding(top = 4.dp))
            val r = results
            when {
                failed != null -> Text(failed!!, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
                q.trim().length < 2 -> Text(
                    "הקלידו שם של מוצר, ירק או מותג. נראה כמה הוא עולה בכל אחת מהחנויות שלכם. החיפוש רק מציג: שום דבר לא נוסף לרשימה.",
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                r != null && r.isEmpty() -> Text("לא מצאנו. נסו מילה אחרת, או סרקו את הברקוד.", Modifier.padding(16.dp))
                r != null -> LazyColumn(Modifier.closesKeyboardOnScroll(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(r, key = { "${it.kind}-${it.key}" }) { hit ->
                        ResultRow(hit) { if (hit.kind == "product") onProduct(hit.key) else onNamed(hit.key) }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

@Composable
private fun ResultRow(r: SearchResult, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(r.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val about = listOfNotNull(
                r.size?.takeIf { !r.isWeighted },
                "ב-${r.stores} מתוך ${r.ofStores} החנויות שלכם",
                r.paid?.let { "שילמתם ${shekel(it)}" },
            ).joinToString(" · ")
            Text(about, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            r.offer?.let { o ->
                Text("מבצע: ${o.description ?: ""}".trim(), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(12.dp))
        // Large text: the store's name wraps instead of squeezing out the product's
        Column(Modifier.widthIn(max = 140.dp), horizontalAlignment = Alignment.End) {
            Text(shekel(r.price) + if (r.isWeighted) " לק\"ג" else "", style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold)
            Text("ב${shortName(r.store ?: r.chain)}", style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.End, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
