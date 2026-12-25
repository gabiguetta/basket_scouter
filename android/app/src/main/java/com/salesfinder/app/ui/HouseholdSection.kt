package com.salesfinder.app.ui

import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ShoppingStore
import com.salesfinder.app.data.HouseholdInvite
import com.salesfinder.app.data.HouseholdSync
import com.salesfinder.app.data.Settings
import kotlinx.coroutines.launch

/**
 * Share with a partner: both phones see the same receipts, products, stores and
 * alerts. One phone shows a code, the other enters it. Either can stop sharing at
 * any time and keeps a copy of everything shared so far.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun HouseholdSection(api: Api?, store: ShoppingStore, favorites: Set<String>, settings: Settings) {
    val scope = rememberCoroutineScope()
    val status = HouseholdSync.status
    var invite by remember { mutableStateOf<HouseholdInvite?>(null) }
    var joining by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmLeave by remember { mutableStateOf(false) }

    fun run(block: suspend (Api) -> Unit) {
        val client = api ?: return
        busy = true; error = null
        scope.launch {
            try { block(client) } catch (e: Exception) { error = friendlyError(e) } finally { busy = false }
        }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("להפסיק את השיתוף?") },
            text = {
                Text("הטלפון הזה יקבל עותק של כל הקבלות, המוצרים והחנויות שמשותפים עכשיו, ומכאן ימשיך בנפרד. " +
                    "הטלפון השני לא מאבד כלום. אפשר להצטרף שוב בכל עת עם קוד חדש.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    run { client ->
                        store.sync()      // what's still only on this phone goes to the shared list first
                        HouseholdSync.status = client.householdLeave()
                        store.sync()      // the same list, but this phone's own copy of it
                        invite = null
                    }
                }) { Text("הפסקת שיתוף") }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("ביטול") } },
        )
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("שיתוף עם בן/בת הזוג", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            when {
                status == null -> Text(if (HouseholdSync.failed) "אין חיבור כרגע. אפשר לשתף או להצטרף כשהחיבור יחזור." else "בודקים...", style = MaterialTheme.typography.bodySmall)
                status.inHousehold -> Text(
                    "משותף: ${status.members} טלפונים רואים את אותן קבלות, מוצרים, חנויות והתראות.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                else -> Text(
                    "שני טלפונים, תמונה אחת: קבלה שאחד מצלם מופיעה גם אצל השני, וכך גם המוצרים, החנויות וההתראות.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            invite?.let { inv ->
                Text("הקלידו בטלפון השני:", style = MaterialTheme.typography.bodySmall)
                Text(inv.code.chunked(3).joinToString(" "), fontSize = 34.sp, fontWeight = FontWeight.Bold,
                    letterSpacing = 4.sp, modifier = Modifier.padding(vertical = 4.dp))
                Text("הקוד בתוקף ${inv.minutes} דקות ולפעם אחת.", style = MaterialTheme.typography.bodySmall)
            }
            if (joining) {
                OutlinedTextField(
                    value = code, onValueChange = { v -> code = v.filter(Char::isDigit).take(6) },
                    label = { Text("הקוד מהטלפון השני") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = code.length == 6 && !busy, onClick = {
                        run { client ->
                            store.sync()
                            val st = client.householdJoin(code, favorites)
                            store.sync()
                            HouseholdSync.status = st
                            st.stores?.toSet()?.takeIf { it.isNotEmpty() }?.let { settings.setFavorites(it) }
                            joining = false; code = ""
                        }
                    }) { Text("הצטרפות") }
                    TextButton(onClick = { joining = false; code = "" }) { Text("ביטול") }
                }
            } else if (status != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy, onClick = { run { client ->
                        invite = client.householdInvite()
                        HouseholdSync.pull(client, settings, favorites)      // shares this phone's stores before the other one joins
                    } }) {
                        Text(if (status.inHousehold) "קוד לטלפון נוסף" else "יצירת קוד לשיתוף")
                    }
                    if (!status.inHousehold) {
                        OutlinedButton(enabled = !busy, onClick = { joining = true; invite = null }) { Text("יש לי קוד") }
                    } else {
                        OutlinedButton(enabled = !busy, onClick = { confirmLeave = true }) { Text("הפסקת שיתוף") }
                    }
                }
                if (!status.inHousehold) {
                    Text("בהצטרפות, הקבלות והמוצרים שכבר יש בטלפון הזה מצטרפים לרשימה המשותפת.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
