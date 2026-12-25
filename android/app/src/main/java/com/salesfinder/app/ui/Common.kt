package com.salesfinder.app.ui

import androidx.compose.ui.semantics.semantics
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.salesfinder.app.data.StorePrice
import kotlinx.coroutines.CancellationException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale

// --- theme ---------------------------------------------------------------------

private val Green = Color(0xFF1B7F4B)

@Composable
fun SalesFinderTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme(primary = Color(0xFF7FD8A4))
        else -> lightColorScheme(primary = Green, secondary = Color(0xFFE0822A))
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

// --- async loading -------------------------------------------------------------

sealed interface Load<out T> {
    data object Loading : Load<Nothing>
    data class Ok<T>(val value: T) : Load<T>
    data class Failed(val message: String) : Load<Nothing>
}

@Composable
fun <T> rememberLoad(vararg keys: Any?, block: suspend () -> T): State<Load<T>> =
    produceState<Load<T>>(Load.Loading, *keys) {
        value = Load.Loading
        value = try {
            Load.Ok(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Load.Failed(friendlyError(e))
        }
    }

/** What a screen has loaded, kept while another screen is on top of it, so going back
 *  shows the same thing at the same place instead of loading from the start. */
class Kept : androidx.lifecycle.ViewModel() {
    val values = mutableMapOf<String, Pair<List<Any?>, Any>>()
}

/** Like remember(keys), but survives opening another screen and coming back. */
@Suppress("UNCHECKED_CAST")
@Composable
fun <T : Any> rememberKept(name: String, vararg keys: Any?, create: () -> T): T {
    val kept: Kept = androidx.lifecycle.viewmodel.compose.viewModel()
    val k = keys.toList()
    return androidx.compose.runtime.remember(kept, name, k) {
        val old = kept.values[name]
        if (old != null && old.first == k) old.second as T
        else create().also { kept.values[name] = k to it }
    }
}

/** rememberLoad that keeps the last answer: shown at once when coming back, and while [attempt]
 *  or a return to the screen refreshes it. A failed refresh leaves the last answer in place. */
@Composable
fun <T> rememberLoadKept(name: String, vararg keys: Any?, attempt: Int = 0, block: suspend () -> T): State<Load<T>> {
    val state = rememberKept(name, *keys) { androidx.compose.runtime.mutableStateOf<Load<T>>(Load.Loading) }
    androidx.compose.runtime.LaunchedEffect(state, attempt) {
        if (state.value !is Load.Ok) state.value = Load.Loading
        try {
            state.value = Load.Ok(block())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (state.value !is Load.Ok) state.value = Load.Failed(friendlyError(e))
        }
    }
    return state
}

/** runCatching for screens: a load that was cancelled (the user kept typing, or left) stays silent
 *  instead of coming back later as an error over the newer answer. */
suspend fun <T> tryLoad(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

fun friendlyError(e: Throwable): String = when (e) {
    is ConnectException, is UnknownHostException, is SocketTimeoutException ->
        "אין חיבור לשרת. ודאו שאפליקציית Tailscale מחוברת בטלפון ושהמחשב דלוק."
    else -> e.message ?: "שגיאה לא צפויה"
}

@Composable
fun LoadingBox() = Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }

@Composable
fun ErrorBox(message: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.padding(8.dp))
        Button(onClick = onRetry) { Text("נסו שוב") }
    }
}

// --- formatting ----------------------------------------------------------------

/** "רמי לוי לא בהשוואה: ...": without it, another store would look like the cheapest. */
internal fun staleText(stores: List<com.salesfinder.app.data.StaleStore>): String? = when (stores.size) {
    0 -> null
    1 -> stores[0].let { s -> "${shortName(s.store ?: s.chain)} לא בהשוואה: המחירים שלה לא התעדכנו" + (s.since?.let { " מאז ${shortDate(it)}" } ?: "") + "." }
    else -> stores.joinToString(", ") { shortName(it.store ?: it.chain) } + " לא בהשוואה: המחירים שלהן לא התעדכנו."
}

@Composable
fun StaleNote(stores: List<com.salesfinder.app.data.StaleStore>, modifier: Modifier = Modifier) {
    staleText(stores)?.let { Text(it, modifier, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
}

fun shekel(v: Double): String = "₪" + String.format(Locale.US, "%.2f", v)

fun pct(v: Double): String = String.format(Locale.US, "%.0f%%", v)

fun qty(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString() else String.format(Locale.US, "%.1f", v)

// --- price card ----------------------------------------------------------------

@Composable
fun Badge(text: String, color: Color) {
    Surface(color = color.copy(alpha = 0.06f), contentColor = color, shape = RoundedCornerShape(50)) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * One product at one store. [title] is the store (scan screen) or the
 * product name (store deal lists).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PriceCard(
    p: StorePrice, title: String, highlight: Boolean = false, note: String? = null,
    /** Store lists: the note already says why it's listed, so skip the comparison badges. */
    compact: Boolean = false,
    /** "Not interested": takes the product out of the deal lists. */
    onHide: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = if (highlight) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
    else CardDefaults.cardColors()
    val content: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                note?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary)
                }
                p.offer?.let { o ->
                    Text(o.description ?: "מבצע", style = MaterialTheme.typography.bodyMedium)
                    if (o.buyQty > 1) Text("בקנייה של ${qty(o.buyQty)} יח'", style = MaterialTheme.typography.bodySmall)
                    o.conditions.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    endsLabel(o.ends)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
                p.membersOffer?.let { m ->
                    Text("במועדון: ${shekel(m.unitPrice)} · ${m.description ?: ""}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                    if (!compact) {
                        p.nearby?.takeIf { it.isDeal }?.let { Badge("${pct(it.pctBelow)} פחות מהבאה בתור", MaterialTheme.colorScheme.primary) }
                    }
                    p.history?.takeIf { it.isDeal }?.let { h -> h.pctBelow?.let { Badge("${pct(it)} מתחת למחיר הרגיל כאן", MaterialTheme.colorScheme.primary) } }
                    if (p.possibleCodeCollision) Badge("ייתכן שזה מוצר אחר", MaterialTheme.colorScheme.error)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(shekel(p.effectivePrice), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (p.effectivePrice < p.regularPrice) {
                    Text(shekel(p.regularPrice), style = MaterialTheme.typography.bodySmall,
                        textDecoration = TextDecoration.LineThrough)
                }
                if (p.isWeighted) Text("לק\"ג", style = MaterialTheme.typography.bodySmall)
                p.unitPrice?.let { Text("${shekel(it.price)} ל-${it.per}", style = MaterialTheme.typography.bodySmall) }
                onHide?.let { HideButton(it) }
            }
        }
    }
    if (onClick != null) Card(onClick = onClick, colors = colors, modifier = Modifier.fillMaxWidth()) { content() }
    // One stop for TalkBack: the store with its price, not ten loose texts
    else Card(colors = colors, modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) { content() }
}

/** A signed amount ("-₪12.60") kept left-to-right inside Hebrew text, so the sign stays in front. */
fun ltr(s: String) = "\u2066$s\u2069"

/** "נגמר היום" / "נגמר מחר" / "עד 3/1" for an offer's end ("2027-01-03 23:59"). */
fun endsLabel(ends: String?, today: java.time.LocalDate = java.time.LocalDate.now()): String? {
    val day = ends?.take(10)?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: return null
    return when (java.time.temporal.ChronoUnit.DAYS.between(today, day)) {
        in Long.MIN_VALUE..-1L -> null
        0L -> "נגמר היום"
        1L -> "נגמר מחר"
        else -> "עד\u00A0${day.dayOfMonth}/${day.monthValue}"
    }
}

/** "2026-12-20" -> "20/12". */
fun shortDate(iso: String): String =
    runCatching { java.time.LocalDate.parse(iso.take(10)).let { "${it.dayOfMonth}/${it.monthValue}" } }.getOrDefault(iso)

/** "2026-12-24 10:00" -> "24/12 10:00", with the year only when it isn't this one. */
fun dateTime(iso: String, today: java.time.LocalDate = java.time.LocalDate.now()): String {
    val day = runCatching { java.time.LocalDate.parse(iso.take(10)) }.getOrNull() ?: return iso
    val year = if (day.year == today.year) "" else "/${day.year}"
    return "${day.dayOfMonth}/${day.monthValue}$year ${iso.drop(11).take(5)}".trim()
}

/** Tabs whose selected one is bold, colored and underlined. Each tab draws its own line: the
 *  component's shared one disappears under the second tab in right-to-left. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun LabelTabs(selected: Int, tabs: @Composable () -> Unit) =
    androidx.compose.material3.PrimaryTabRow(selectedTabIndex = selected, indicator = {}, tabs = tabs)

@Composable
fun LabelTab(label: String, selected: Boolean, onClick: () -> Unit) = androidx.compose.material3.Tab(
    selected = selected, onClick = onClick,
    modifier = MaterialTheme.colorScheme.primary.let { line ->
        Modifier.drawBehind {
            if (selected) {
                val w = 96.dp.toPx().coerceAtMost(size.width); val h = 3.dp.toPx()
                drawRect(line, androidx.compose.ui.geometry.Offset((size.width - w) / 2, size.height - h),
                    androidx.compose.ui.geometry.Size(w, h))
            }
        }
    },
    selectedContentColor = MaterialTheme.colorScheme.primary,
    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    text = { Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal) },
)
