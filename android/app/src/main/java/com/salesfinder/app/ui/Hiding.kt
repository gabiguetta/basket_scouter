package com.salesfinder.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.HidePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Counts every change to what is hidden, so lists loaded before it are loaded again. */
object HiddenChanges {
    var count by mutableIntStateOf(0)
}

/**
 * Hiding products from one list. The row just hidden stays in place as "hidden · undo", so a
 * wrong tap is easy to take back and the list doesn't jump; the server leaves it out from now on.
 */
class HideHere {
    /** Rows hidden in this list since it was loaded: product id -> the name shown. */
    val rows = mutableStateMapOf<String, String>()
    /** Names taken out by a word rule: those rows just disappear. */
    var names by mutableStateOf<Set<String>>(emptySet())
    /** Changes made in this list itself, which it already shows. */
    private var own by mutableIntStateOf(HiddenChanges.count)
    /** Changes made elsewhere: the list has to be loaded again. */
    val outside: Int get() = HiddenChanges.count - own
    var error by mutableStateOf<String?>(null)
    /** The product whose name the "hide similar" dialog is open for. */
    var similarTo by mutableStateOf<String?>(null)

    fun changed() { own++; HiddenChanges.count++ }

    fun clear() { rows.clear(); names = emptySet() }

    fun hide(scope: CoroutineScope, api: Api?, id: String, name: String) {
        rows[id] = name
        change(scope, onError = { rows.remove(id) }) { (api ?: error("אין חיבור")).hideProduct(id, name) }
    }

    fun undo(scope: CoroutineScope, api: Api?, id: String) = change(scope) {
        (api ?: error("אין חיבור")).restoreHidden("product", id)
        rows.remove(id)
    }

    private fun change(scope: CoroutineScope, onError: () -> Unit = {}, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
                changed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError()
                error = friendlyError(e)
            }
        }
    }
}

@Composable
fun HideButton(onHide: () -> Unit) = IconButton(onClick = onHide) {
    Icon(Icons.Filled.VisibilityOff, "לא מעניין, להסתיר", tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** In place of a row the user just hid. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HiddenRow(name: String, onUndo: () -> Unit, onSimilar: () -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp)) {
            Text("הוסתר: $name", style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onUndo) { Text("ביטול") }
                TextButton(onClick = onSimilar) { Text("להסתיר גם דומים…") }
            }
        }
    }
}

/** Errors and the "hide similar" dialog of one list. */
@Composable
fun HideDialogs(state: HideHere, api: Api?, favorites: Set<String>) {
    state.similarTo?.let { name ->
        HideByWordDialog(api, favorites, name, preselect = false, onDismiss = { state.similarTo = null }) { gone ->
            state.names = state.names + gone
            state.similarTo = null
            state.changed()
        }
    }
    state.error?.let {
        AlertDialog(onDismissRequest = { state.error = null }, text = { Text(it) },
            confirmButton = { TextButton(onClick = { state.error = null }) { Text("סגירה") } })
    }
}

/**
 * Hide every product whose name has a word (or all of several words). Literal on purpose, not by
 * category: it shows exactly which products go before they go.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HideByWordDialog(
    api: Api?, favorites: Set<String>, name: String, preselect: Boolean, onDismiss: () -> Unit, onHidden: (Set<String>) -> Unit,
) {
    var words by remember(name) { mutableStateOf<List<String>?>(null) }
    var chosen by remember(name) { mutableStateOf<Set<String>>(emptySet()) }
    var preview by remember(name, chosen) { mutableStateOf<HidePreview?>(null) }
    var error by remember(name, chosen) { mutableStateOf<String?>(null) }
    var saving by remember(name) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(name, chosen) {
        try {
            val client = api ?: error("אין חיבור")
            if (words == null) {
                val all = client.hidePreview(name, favorites).words
                words = all
                if (preselect && all.isNotEmpty()) { chosen = all.toSet(); return@LaunchedEffect }
            }
            if (chosen.isNotEmpty()) preview = client.hidePreview(chosen.joinToString(" "), favorites)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = friendlyError(e)
        }
    }

    val p = preview
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("הסתרה לפי מילה") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (words?.isEmpty() == true) "אין כאן מילה שאפשר להסתיר לפיה."
                    else "כל מוצר שהמילה מופיעה בשמו לא יוצג. אם תבחרו כמה מילים, יוסתרו רק מוצרים שיש בהם את כולן.",
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    words.orEmpty().forEach { w ->
                        FilterChip(w in chosen, onClick = { chosen = if (w in chosen) chosen - w else chosen + w }, label = { Text(w) })
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (chosen.isNotEmpty() && p == null && error == null) Text("בודק מה יוסתר…", style = MaterialTheme.typography.bodySmall)
                if (p != null) {
                    Text(when (p.total) {
                        0 -> "כרגע אין מוצרים כאלה ברשימות."
                        1 -> "יוסתר מוצר אחד:"
                        else -> "יוסתרו ${p.total} מוצרים:"
                    }, style = MaterialTheme.typography.titleSmall)
                    LazyColumn(Modifier.heightIn(max = 220.dp)) {
                        items(p.names) { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp)) }
                    }
                    if (p.kept.isNotEmpty()) Text("יישארו, כי אתם קונים אותם: ${p.kept.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            Button(enabled = p != null && !saving, onClick = {
                saving = true
                scope.launch {
                    try {
                        (api ?: error("אין חיבור")).hideWords(chosen.joinToString(" "))
                        onHidden(p?.names.orEmpty().toSet())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        error = friendlyError(e)
                    }
                    saving = false
                }
            }) { Text("הסתרה") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("ביטול") } },
    )
}
