package com.salesfinder.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.StoreInfo
import com.salesfinder.app.data.UsualStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Which store they usually go to: the list and the product page compare the others with it. */
@Composable
fun UsualStoreSection(api: Api?, stores: List<StoreInfo>) {
    val scope = rememberCoroutineScope()
    var usual by remember { mutableStateOf<UsualStore?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    LaunchedEffect(api) {
        usual = try { api?.usualStore() } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
    }
    val now = usual ?: return      // an older server, or no connection: nothing to set
    fun choose(key: String?) {
        picking = false
        scope.launch {
            error = null
            try { usual = api?.setUsualStore(key) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = friendlyError(e) }
        }
    }
    val name = stores.firstOrNull { it.key == now.store }?.let { shortName(it.label) }
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text("החנות הרגילה שלכם", style = MaterialTheme.typography.titleMedium)
            Text(when {
                name == null -> "לא נבחרה. נראה מתי שווה לכם ללכת לחנות אחרת"
                now.chosen -> name
                else -> "$name, לפי הקבלות שלכם"
            }, style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        OutlinedButton(onClick = { picking = true }) { Text(if (name == null) "בחירה" else "שינוי") }
    }
    if (picking) AlertDialog(
        onDismissRequest = { picking = false },
        title = { Text("לאן אתם הולכים בדרך כלל?") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                (stores.map { it.key to shortName(it.label) } + (null to "לפי הקבלות שלנו")).forEach { (key, label) ->
                    val on = if (key == null) !now.chosen else now.chosen && key == now.store
                    Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { choose(key) }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(on, onClick = null)
                        Text(label, Modifier.padding(start = 12.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { picking = false }) { Text("ביטול") } },
    )
}
