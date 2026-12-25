package com.salesfinder.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.HiddenRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** What the user hid from the deal lists, to bring back some of it or all of it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HiddenScreen(api: Api?, favorites: Set<String>, onBack: () -> Unit) {
    // Kept on screen while it reloads after a change, instead of blinking.
    val state by rememberLoadKept("hidden", api, attempt = HiddenChanges.count) { (api ?: error("אין חיבור")).hidden() }
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var askAll by remember { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    var hideBy by remember { mutableStateOf<String?>(null) }

    fun restore(rule: HiddenRule?) = scope.launch {
        try {
            val client = api ?: error("אין חיבור")
            if (rule == null) client.restoreAllHidden() else client.restoreHidden(rule.kind, rule.value)
            error = null
            HiddenChanges.count++
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = friendlyError(e)
        }
    }

    hideBy?.let { text ->
        HideByWordDialog(api, favorites, text, preselect = true, onDismiss = { hideBy = null }) {
            hideBy = null
            typed = ""
            HiddenChanges.count++
        }
    }
    if (askAll) AlertDialog(
        onDismissRequest = { askAll = false },
        text = { Text("להחזיר את כל המוצרים המוסתרים לרשימות?") },
        confirmButton = { Button(onClick = { askAll = false; restore(null) }) { Text("להחזיר הכל") } },
        dismissButton = { TextButton(onClick = { askAll = false }) { Text("ביטול") } },
    )

    Scaffold(topBar = {
        TopAppBar(title = { Text("מוצרים מוסתרים") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } })
    }) { padding ->
        LazyColumn(Modifier.padding(padding).closesKeyboardOnScroll(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("מה שכאן לא יוצע לכם באף חנות. בחיפוש, בסריקה וברשימת הקניות רואים הכל.",
                        style = MaterialTheme.typography.bodyMedium)
                    val check = { if (typed.isNotBlank()) hideBy = typed.trim() }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(typed, { typed = it }, Modifier.weight(1f), singleLine = true,
                            label = { Text("הסתרה לפי מילה") }, placeholder = { Text("למשל: וויסקי") },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions { check() })
                        OutlinedButton(onClick = check, enabled = typed.isNotBlank()) { Text("בדיקה") }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
            when (val s = state) {
                Load.Loading -> item { Text("טוען...") }
                is Load.Failed -> item { Text(s.message, color = MaterialTheme.colorScheme.error) }
                is Load.Ok -> if (s.value.isEmpty()) item {
                    Text("עוד לא הסתרתם כלום. כדי להסתיר מוצר, הקישו על סימן העין שלידו ברשימה.", Modifier.padding(top = 16.dp))
                } else {
                    val (words, products) = s.value.partition { it.kind == "words" }
                    section("לפי מילה", words, { "כל מוצר עם: ${(it.name ?: it.value).replace(" ", " + ")}" }) { restore(it) }
                    section("מוצרים", products, { it.name ?: it.value }) { restore(it) }
                    item { OutlinedButton(onClick = { askAll = true }, Modifier.padding(top = 16.dp)) { Text("להחזיר הכל") } }
                }
            }
        }
    }
}

private fun LazyListScope.section(
    title: String, rules: List<HiddenRule>, label: (HiddenRule) -> String, onRestore: (HiddenRule) -> Unit,
) {
    if (rules.isEmpty()) return
    item(key = title) {
        Text("$title (${rules.size})", Modifier.padding(top = 16.dp), style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold)
    }
    items(rules, key = { "${it.kind}:${it.value}" }) { r ->
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(label(r), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                TextButton(onClick = { onRestore(r) }) { Text("להחזיר") }
            }
            HorizontalDivider()
        }
    }
}
