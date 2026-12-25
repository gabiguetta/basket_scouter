package com.salesfinder.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ReceiptResult
import kotlinx.coroutines.launch

/** A saved receipt: the comparison, and its lines as read, which the user can drop. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiptDetailScreen(api: Api?, id: Long, favorites: Set<String>, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableIntStateOf(0) }
    val loaded by rememberLoad(api, id, favorites, attempt) { (api ?: error("אין חיבור")).receipt(id, favorites) }
    // Kept after the first load, so a line edit updates in place instead of reloading the page.
    var shown by remember { mutableStateOf<ReceiptResult?>(null) }
    (loaded as? Load.Ok)?.value?.let { if (shown == null) shown = it }
    var pending by remember { mutableStateOf(emptySet<Int>()) }
    var confirmDelete by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("קבלה") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
                actions = { IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Filled.Delete, "מחיקת הקבלה") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding)) {
            val r = shown
            when {
                r != null -> ResultList(r, onAddPhoto = null, onAnother = null, pendingLines = pending,
                    onToggleLine = { line ->
                        val client = api ?: return@ResultList
                        pending = pending + line.lineNo
                        scope.launch {
                            runCatching {
                                client.setLineExcluded(id, line.lineNo, !line.excluded)
                                shown = client.receipt(id, favorites)
                            }
                            pending = pending - line.lineNo
                        }
                    })
                loaded is Load.Failed -> ErrorBox((loaded as Load.Failed).message) { attempt++ }
                else -> LoadingBox()
            }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("למחוק את הקבלה?") },
            text = { Text("המוצרים שנקנו רק בה ייצאו מהמוצרים שלכם.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    scope.launch { if (runCatching { api?.deleteReceipt(id) }.isSuccess) onBack() }
                }) { Text("מחיקה") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("ביטול") } },
        )
    }
}
