package com.salesfinder.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.PlanItem
import com.salesfinder.app.data.PlanPrice
import com.salesfinder.app.data.PlanStore
import com.salesfinder.app.data.ShoppingItem
import com.salesfinder.app.data.ShoppingPlan
import com.salesfinder.app.data.ShoppingStore

/**
 * "Where to buy": the list's open items priced at each of the user's stores. Items the user didn't
 * tie to a product are priced as what they bought before, else the cheapest similar product of a
 * usual pack size; each price says which.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShoppingPlanScreen(api: Api?, store: ShoppingStore, favorites: Set<String>, onProduct: (String) -> Unit, onBack: () -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    val plan by rememberLoad(api, favorites, attempt) {
        store.sync()     // price the list as it is on this phone
        (api ?: error("אין חיבור")).listPlan(favorites)
    }
    var linking by remember { mutableStateOf<PlanItem?>(null) }
    Scaffold(topBar = {
        TopAppBar(
            title = { Text("איפה לקנות את הרשימה") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "חזרה") } },
        )
    }) { padding ->
        when (val p = plan) {
            Load.Loading -> LoadingBox()
            is Load.Failed -> ErrorBox(p.message) { attempt++ }
            is Load.Ok -> PlanList(p.value, Modifier.padding(padding), onProduct, onLink = { linking = it })
        }
    }
    linking?.let { pi ->
        val asItem = ShoppingItem(pi.id, pi.text, pi.product,
            productName = pi.cheapest?.takeIf { pi.product != null }?.name)
        EditItemDialog(api, favorites, asItem, serverId = { pi.id }, onDismiss = { linking = null }) { text, product, name, unlink ->
            linking = null
            store.set(pi.id, text = text.takeIf { it != pi.text }, product = product, productName = name, unlink = unlink)
            attempt++
        }
    }
}

@Composable
private fun PlanList(plan: ShoppingPlan, modifier: Modifier, onProduct: (String) -> Unit, onLink: (PlanItem) -> Unit) {
    val n = plan.items.size
    if (n == 0) {
        Column(modifier.fillMaxSize().padding(32.dp)) { Text("אין פריטים פתוחים ברשימה.") }
        return
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
        if (plan.stores.any { it.itemsFound > 0 }) item(key = "bottom-line") { BottomLineCard(plan) }
        if (plan.staleStores.isNotEmpty()) item(key = "stale") { StaleNote(plan.staleStores, Modifier.padding(top = 8.dp)) }
        if (plan.unmatched.isNotEmpty()) item(key = "unmatched") {
            Text("לא מצאנו באף חנות, ולכן לא נספר: ${plan.unmatched.joinToString(", ")}", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
        item(key = "items-h") {
            Header("מחירים לפי פריט")
            Text("לחצו על פריט כדי לבחור מוצר מסוים. בלי בחירה, נלקחת האפשרות הזולה שמתאימה למילים.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        items(plan.items, key = { "i-${it.id}" }) { pi -> ItemPrices(pi, onProduct) { onLink(pi) } }
    }
}

/** The whole list's bottom line, in words: where it's worth buying, and compared with what. */
internal class BottomLine(val title: String, val sum: Double?, val made: String?, val versus: String?, val extra: String?)

internal fun bottomLine(plan: ShoppingPlan): BottomLine {
    val best = plan.best?.takeIf { it.enough }
        ?: return BottomLine("אין חנות אחת עם לפחות חצי מהרשימה", null, null, null, null)
    fun name(s: PlanStore) = shortName(s.store ?: s.chain)
    val parts = listOfNotNull(
        "${shekel(best.estimated - best.missingCost)} על ${best.itemsFound} מתוך ${best.ofItems} הפריטים"
            .takeIf { best.missing.isNotEmpty() || best.delivery > 0 },
        "כ-${shekel(best.missingCost)} על מה שחסר שם (${best.missing.joinToString(", ")}), בחנות אחרת".takeIf { best.missing.isNotEmpty() },
        "כ-${shekel(best.delivery)} משלוח".takeIf { best.delivery > 0 },
    )
    val next = plan.stores.filter { it.enough && it.itemsFound > 0 && (it.chain != best.chain || it.storeId != best.storeId) }
        .minByOrNull { it.sum }
    val versus = next?.let { n ->
        val d = n.sum - best.sum
        when {
            d >= 1 -> "${shekel(d)} פחות מ${name(n)}, הבאה בתור"
            d > -1 -> "כמעט אותו מחיר ב${name(n)}"
            else -> "ב${name(n)} יוצא ${shekel(-d)} פחות, אבל חסר שם: ${n.missing.joinToString(", ")}"
        }
    }
    // "Cheapest" only when it is: a store with more of the list can lead over a slightly cheaper one
    val cheapest = next == null || next.sum >= best.sum - 0.005
    val tie = next?.takeIf { cheapest && it.sum <= best.sum + 0.005 }
    val lead = when {
        next == null -> "רק שם יש לפחות חצי מהרשימה: "
        cheapest -> "הכי זול סך הכול: "
        else -> "הכי כדאי, כי יש שם יותר מהרשימה: "
    }
    return BottomLine(lead + name(best) +
        (tie?.let { ", ובאותו מחיר ${name(it)}" } ?: ""), best.sum,
        if (parts.isEmpty()) "כל הפריטים נמצאים שם" else parts.joinToString(" + "), versus.takeIf { tie == null },
        "בקופה תשלמו עוד ${shekel(best.extra)}, כי חלק מהמבצעים דורשים לקנות יותר מהמתוכנן".takeIf { best.extra >= 0.5 })
}

@Composable
private fun BottomLineCard(plan: ShoppingPlan) {
    val b = bottomLine(plan)
    var open by rememberSaveable { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(b.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                b.sum?.let { Text(shekel(it), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            }
            b.versus?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            b.made?.let { Text(it, style = small) }
            b.extra?.let { Text(it, style = small) }
            val (full, partial) = plan.stores.filter { it.itemsFound > 0 }.partition { it.enough }
            val tooSmall = partial.filter { it.minOrder != null }
            val out = partial - tooSmall.toSet() + plan.stores.filter { it.itemsFound == 0 }
            if (plan.stores.size > 1) Row(Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("השוואה בין החנויות", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, null)
            }
            if (open) {
                full.forEach { s ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(shortName(s.store ?: s.chain) + if (s.delivery > 0) ", עם משלוח" else "", style = MaterialTheme.typography.bodyMedium)
                            if (s.missing.isNotEmpty()) Text("חסר: ${s.missing.joinToString(", ")}", style = small,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(shekel(s.sum), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (out.isNotEmpty()) Text("לא בהשוואה, כי יש בהן פחות מחצי מהרשימה: ${out.joinToString(", ") { shortName(it.store ?: it.chain) }}", style = small)
                tooSmall.forEach { Text(belowMinimum(it), style = small) }
                if (full.any { it.missing.isNotEmpty() }) Text("הסכומים הם לכל הרשימה: מה שחסר בחנות נספר לפי מחירו בחנויות האחרות.", style = small)
                val loose = plan.items.mapNotNull { it.cheapest }.filter { it.isWeighted }
                if (loose.any { it.kg == null }) Text("מוצרים במשקל בלי כמות נספרו לפי 1 ק\"ג.", style = small)
                if (loose.any { it.kg != null }) Text("כמה יחידות של ירק או פרי נספרו לפי משקל משוער.", style = small)
            }
        }
    }
}

/** "Victory takes orders from ₪250; the list there comes to ₪120." */
internal fun belowMinimum(s: PlanStore) =
    "ב${shortName(s.store ?: s.chain)} אפשר להזמין רק מ-${shekel(s.minOrder ?: 0.0)}, והרשימה מגיעה שם ל-${shekel(s.total)}"

@Composable
private fun Header(text: String) =
    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 18.dp, bottom = 4.dp))

/** "Cheaper here, but you'd buy more than you planned." */
internal fun buyMoreText(planned: Int, buy: Int, pay: Double) =
    "שימו לב: צריך לקנות $buy (תכננתם $planned), ${shekel(pay)} ביחד"

private fun matchLabel(m: String, linked: Boolean) = when (m) {
    "exact" -> "המוצר שבחרתם"
    "bought" -> "מה שקניתם בעבר"
    else -> if (linked) "מוצר דומה" else "לפי המילים שכתבתם"
}

@Composable
private fun ItemPrices(pi: PlanItem, onProduct: (String) -> Unit, onLink: () -> Unit) {
    var open by rememberSaveable(pi.id) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.clickable(onClick = onLink).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(pi.text, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                pi.cheapest?.let { Text(shekel(if (it.buyMore) it.pay ?: it.price else it.price), style = MaterialTheme.typography.titleSmall) }
                if (pi.prices.size > 1) IconButton(onClick = { open = !open }, Modifier.size(32.dp)) {
                    Icon(if (open) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (open) "הסתרת החנויות" else "המחיר של ${pi.text} בכל החנויות")
                }
            }
            val c = pi.cheapest
            if (c == null) {
                Text("לא מצאנו בחנויות שלכם. לחצו כדי לבחור מוצר.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            } else {
                val where = if (pi.tied.isEmpty()) "הכי זול ב${shortName(c.store ?: "")}"
                    else "אותו מחיר ב" + (listOf(c.store ?: "") + pi.tied).joinToString(" וב") { shortName(it) }
                Text("$where · ${matchLabel(c.match, pi.product != null)}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                if (c.buyMore) Text(buyMoreText(c.qty, c.buy ?: c.qty, c.pay ?: c.price) +
                    (pi.asPlanned?.let { ". בכמות שתכננתם: ${shekel(it.price)} ב${shortName(it.store ?: "")}" } ?: ""),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                PriceLine(c, onProduct, showStore = false)
            }
            if (open) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                val own = pi.prices.any { it.match != "similar" }
                pi.prices.forEach { PriceLine(it, onProduct, showStore = true, standIn = own && it.match == "similar") }
            }
        }
    }
}

/** How much the price is for: "×2", "price per kg", or for pieces of a vegetable "×4 · about 0.4 kg (estimate) · ₪9.90 per kg". */
internal fun amountText(p: PlanPrice): String? = listOfNotNull(
    p.qty.takeIf { it > 1 }?.let { "×$it" },
    p.kg?.let { "כ-${kilos(it)} ק\"ג (הערכה)" },
    if (p.kg != null && p.unitPrice != null) "${shekel(p.unitPrice)} לק\"ג" else "מחיר לק\"ג".takeIf { p.isWeighted },
).joinToString(" · ").ifEmpty { null }

private fun kilos(v: Double) = String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')

@Composable
private fun PriceLine(p: PlanPrice, onProduct: (String) -> Unit, showStore: Boolean, standIn: Boolean = false) {
    val mod = p.gtin?.let { g -> Modifier.clickable { onProduct(g) } } ?: Modifier
    Row(mod.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (showStore) Text(shortName(p.store ?: ""), style = MaterialTheme.typography.bodyMedium)
            Text(
                listOfNotNull(if (standIn) "אין שם את המוצר שלכם. דומה: ${p.name ?: ""}" else p.name, amountText(p),
                    p.offer?.let { "מבצע: $it" },
                    "לקנות ${p.buy} ב-${shekel(p.pay ?: p.price)}".takeIf { showStore && p.buyMore },
                    p.tip?.let { t -> "מבצע: ${shekel(t.unitPrice)}" + (if (t.buy > 1) " ליח' בקניית ${t.buy}" else "") +
                        (t.condition?.let { " $it" } ?: "") }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        if (showStore) {
            Spacer(Modifier.width(8.dp))
            Text(shekel(p.price), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
