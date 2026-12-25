package com.salesfinder.app.ui

import androidx.compose.foundation.layout.height
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.IconButton
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.salesfinder.app.data.Completeness
import com.salesfinder.app.data.DuplicateOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.DisposableEffect
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ReceiptLine
import com.salesfinder.app.receipt.ReceiptJob
import com.salesfinder.app.receipt.ReceiptFiles
import com.salesfinder.app.data.GapItem
import com.salesfinder.app.data.ReceiptResult
import com.salesfinder.app.data.StoreComparison
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.math.max

/** Photograph a receipt: what the same basket costs at the user's other stores. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiptScreen(api: Api?, favorites: Set<String>, onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val job = ReceiptJob
    val pages = job.pages
    var pendingPhoto by rememberSaveable { mutableStateOf<Uri?>(null) }

    // The upload belongs to ReceiptJob, so it continues when the user leaves this tab;
    // while the tab is showing, no "done" notification is needed.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> job.screenVisible = true
                Lifecycle.Event.ON_PAUSE -> job.screenVisible = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            job.screenVisible = false
        }
    }

    // Asked once, when a comparison starts: needed to say "done" if the user leaves.
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    fun analyze() {
        val client = api ?: return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        job.analyze(context, client, favorites)
    }

    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        pendingPhoto?.takeIf { ok }?.let { if (pages.size < MAX_PHOTOS) pages.add(it) }
        pendingPhoto = null
    }
    val pickImages = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_PHOTOS),
    ) { uris -> job.addFiles(context, uris) }   // in the order they were tapped
    val pickPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { job.addFiles(context, listOf(it)) }
    }
    val pdf = { pickPdf.launch(arrayOf("application/pdf")) }
    job.importError?.let { msg ->
        AlertDialog(onDismissRequest = { job.importError = null }, text = { Text(msg) },
            confirmButton = { TextButton(onClick = { job.importError = null }) { Text("הבנתי") } })
    }
    val capture = {
        val uri = newReceiptUri(context)
        pendingPhoto = uri
        takePicture.launch(uri)
    }
    val pick = { pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("צילום קבלה") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack, "חזרה")
                }
            },
        )
    }) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (val s = job.state) {
                null -> if (job.importing && pages.isEmpty()) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                } else if (pages.isEmpty()) Intro(capture, pick, pdf)
                    else Pages(pages, canAdd = pages.size < MAX_PHOTOS, capture, pick,
                        remove = { pages.removeAt(it) }, analyze = ::analyze)
                Load.Loading -> Column(
                    Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Text("קוראים את הקבלה ומשווים מחירים...", Modifier.padding(top = 16.dp))
                    Text("אפשר לעבור למסך אחר בינתיים. נודיע כשזה מוכן.",
                        style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    TextButton(onClick = job::startOver, modifier = Modifier.padding(top = 8.dp)) { Text("ביטול") }
                }
                is Load.Failed -> ErrorBox(s.message, job::backToPhotos)   // back to the photos, to retake one
                is Load.Ok -> ResultList(
                    s.value, onAddPhoto = job::backToPhotos, onAnother = job::startOver, onRetake = job::startOver,
                    onToggleLine = api?.let { a -> { line -> job.toggleLine(a, favorites, line) } },
                    pendingLines = job.pendingLines,
                )
            }
        }
    }
}

private const val MAX_PHOTOS = ReceiptJob.MAX_PAGES


@Composable
private fun Intro(capture: () -> Unit, pick: () -> Unit, pdf: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("כמה הייתה עולה הקנייה בחנויות אחרות?", style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Text(
            "צלמו את הקבלה כשהיא ישרה ומוארת, מהשורה הראשונה ועד הסכום לתשלום.",
            textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp),
        )
        Text(
            "קבלה ארוכה? צלמו אותה בכמה חלקים, מלמעלה למטה.",
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
        )
        Button(onClick = capture, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Filled.PhotoCamera, null)
            Spacer(Modifier.width(8.dp))
            Text("צילום קבלה")
        }
        OutlinedButton(onClick = pick, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Icon(Icons.Filled.PhotoLibrary, null)
            Spacer(Modifier.width(8.dp))
            Text("בחירה מהגלריה")
        }
        TextButton(onClick = pdf, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Icon(Icons.Filled.PictureAsPdf, null)
            Spacer(Modifier.width(8.dp))
            Text("קבלה בקובץ PDF")
        }
        Text(
            "קיבלתם קבלה במייל או בהודעה? אפשר גם לשתף אותה לאפליקציה.",
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** The photos taken so far, with the option to add the next part of the receipt. */
@Composable
private fun Pages(
    pages: List<Uri>, canAdd: Boolean, capture: () -> Unit, pick: () -> Unit,
    remove: (Int) -> Unit, analyze: () -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        val pdfs = pages.count { ReceiptFiles.isPdf(it) }
        Text(
            when {
                pdfs == pages.size -> if (pdfs == 1) "קובץ PDF" else "$pdfs קובצי PDF"
                pdfs > 0 -> "${pages.size} קבצים"
                pages.size == 1 -> "צילום אחד"
                else -> "${pages.size} צילומים"
            },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
        )
        Text(
            if (pdfs == pages.size) "כל העמודים בקובץ ייקראו. אין צורך בצילום נוסף."
            else "אם הקבלה לא נכנסה כולה, צלמו את ההמשך כך שהצילום יתחיל בשתיים-שלוש השורות האחרונות של הקודם.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 8.dp),
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.height(260.dp)) {
            itemsIndexed(pages, key = { _, uri -> uri.toString() }) { i, uri -> PageThumb(i, uri) { remove(i) } }
        }
        if (canAdd && pdfs < pages.size) {
            OutlinedButton(onClick = capture, modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Icon(Icons.Filled.AddAPhoto, null)
                Spacer(Modifier.width(8.dp))
                Text("צילום המשך הקבלה")
            }
            TextButton(onClick = pick, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.PhotoLibrary, null)
                Spacer(Modifier.width(8.dp))
                Text("הוספה מהגלריה")
            }
        }
        Button(onClick = analyze, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
            Text("השוואת מחירים")
        }
    }
}

@Composable
private fun PageThumb(index: Int, uri: Uri, onRemove: () -> Unit) {
    val context = LocalContext.current
    val thumb by produceState<ImageBitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (ReceiptFiles.isPdf(uri)) ReceiptFiles.firstPage(java.io.File(uri.path!!), 600)!!.asImageBitmap()
                else decodeSampled(context, uri, maxSide = 600).asImageBitmap()
            }.getOrNull()
        }
    }
    Box(Modifier.width(130.dp).fillMaxHeight()) {
        Card(Modifier.fillMaxSize()) {
            thumb?.let {
                Image(it, contentDescription = "צילום ${index + 1}", contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize())
            } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
        Text("${index + 1}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), CircleShape)
                .padding(horizontal = 8.dp, vertical = 2.dp))
        IconButton(onClick = onRemove, modifier = Modifier.align(Alignment.TopEnd)) {
            Icon(Icons.Filled.Close, contentDescription = "הסרת צילום ${index + 1}",
                modifier = Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), CircleShape))
        }
    }
}

/** The receipt in one sentence, over the stores that sell at least half of it. Null when there's nothing clear
 *  to say, or the receipt is older than two weeks: the comparison is with today's prices. */
internal fun receiptBottomLine(r: ReceiptResult, today: java.time.LocalDate): String? {
    val day = r.purchasedAt?.take(10)?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() } ?: return null
    if (day.isBefore(today.minusDays(14))) return null
    val best = r.comparisons.filter { it.itemsMatched * 2 >= it.itemsTotal }.maxByOrNull { it.saving } ?: return null
    val store = shortName(best.store ?: best.chain)
    return when {
        best.saving >= 5 -> (if (best.itemsMatched == best.itemsTotal) "כל ${best.itemsTotal} המוצרים" else "${best.itemsMatched} מתוך ${best.itemsTotal} המוצרים") +
            " נמכרים גם ב$store, ושם הם עולים היום ${shekel(best.saving)} פחות."
        best.saving <= 0 -> "על המוצרים שנמכרים גם בחנויות האחרות שלכם, לא הייתם משלמים פחות באף אחת מהן."
        else -> null
    }
}

@Composable
fun ResultList(
    r: ReceiptResult,
    onAddPhoto: (() -> Unit)?,
    onAnother: (() -> Unit)?,
    onToggleLine: ((ReceiptLine) -> Unit)? = null,
    pendingLines: Set<Int> = emptySet(),
    onRetake: (() -> Unit)? = null,
) {
    var showFew by rememberSaveable { mutableStateOf(false) }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (r.error != null || r.store == null) {
            item {
                Text("לא זיהינו מאיזו חנות הקבלה. אפשר לקרוא קבלות רק מהחנויות שלכם. הוספת חנות: בהגדרות.",
                    style = MaterialTheme.typography.bodyLarge)
            }
            onAnother?.let { item { TextButton(onClick = it) { Text("קבלה אחרת") } } }
            return@LazyColumn
        }
        item {
            Text(r.store.label ?: r.store.chain, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                listOfNotNull(r.purchasedAt?.let(::dateTime), r.total?.let { "סה\"כ ${shekel(it)}" }).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
            )
            if (r.lines.isNotEmpty()) {
                val dropped = r.lines.count { it.excluded }
                Text("${r.lines.size} שורות נקראו" + (if (dropped > 0) ", $dropped הוסרו" else "") +
                    " · הרשימה המלאה בסוף העמוד", style = MaterialTheme.typography.bodySmall)
            } else if (r.unrecognizedLines.isNotEmpty()) {
                Text("${r.unrecognizedLines.size} שורות לא זוהו", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
        }
        r.duplicateOf?.let { d -> item { DuplicateNotice(d) } }
        if (onAddPhoto != null) r.completeness?.takeIf { !it.complete }?.let { c ->
            item { IncompleteNotice(c, onAddPhoto, onRetake ?: onAddPhoto) }
        }
        if (r.comparisons.isEmpty()) {
            item { Text("אף אחד מהמוצרים לא נמצא בחנויות האחרות שלכם.") }
        }
        receiptBottomLine(r, java.time.LocalDate.now())?.let { line ->
            item {
                Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Text(line, Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        val (main, few) = r.comparisons.partition { it.itemsMatched * 2 >= it.itemsTotal }
        items(main, key = { "${it.chain}:${it.storeId}" }) { ComparisonCard(it) }
        if (few.isNotEmpty()) {
            if (main.isNotEmpty()) item(key = "few") {
                TextButton(onClick = { showFew = !showFew }) {
                    Text(if (showFew) "פחות חנויות" else "עוד ${few.size} חנויות, עם פחות מחצי מהמוצרים".takeIf { few.size > 1 } ?: "עוד חנות, עם פחות מחצי מהמוצרים")
                }
            }
            if (showFew || main.isEmpty()) items(few, key = { "${it.chain}:${it.storeId}" }) { ComparisonCard(it) }
        }
        if (r.lines.isNotEmpty()) {
            item {
                Column(Modifier.padding(top = 12.dp)) {
                    Text("מה קראנו מהקבלה", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    if (onToggleLine != null) {
                        Text("שורה שנקראה לא נכון? הסירו אותה, והיא תצא מההשוואה ומהמוצרים שלכם.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                Card {
                    r.lines.forEachIndexed { i, l ->
                        if (i > 0) HorizontalDivider()
                        LineRow(l, onToggleLine, pending = l.lineNo in pendingLines)
                    }
                }
            }
        }
        onAnother?.let { item { TextButton(onClick = it) { Text("קבלה אחרת") } } }
    }
}

@Composable
private fun LineRow(l: ReceiptLine, onToggle: ((ReceiptLine) -> Unit)?, pending: Boolean) {
    val dim = if (l.excluded) 0.45f else 1f
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).alpha(dim)) {
            Text(l.name ?: l.code, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                textDecoration = if (l.excluded) TextDecoration.LineThrough else null)
            val amount = when {
                l.weightKg != null -> "${String.format(java.util.Locale.US, "%.3f", l.weightKg).trimEnd('0').trimEnd('.')} ק\"ג × ${l.unitPrice?.let(::shekel) ?: "?"}"
                (l.qty ?: 1.0) != 1.0 -> "${qty(l.qty ?: 1.0)} יח'"
                else -> null
            }
            Text(listOfNotNull(amount, "קוד ${l.code}", "לא נמצא במחירון החנות".takeIf { !l.recognized })
                .joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = if (l.recognized) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
        }
        l.total?.let { Text(shekel(it), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.alpha(dim)) }
        if (onToggle != null) {
            if (pending) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            } else IconButton(onClick = { onToggle(l) }) {
                if (l.excluded) Icon(Icons.AutoMirrored.Filled.Undo, "החזרת השורה")
                else Icon(Icons.Filled.RemoveCircleOutline, "הסרת השורה")
            }
        }
    }
}

/** This receipt was uploaded before: it is saved once, and the better-read copy is kept. */
@Composable
private fun DuplicateNotice(d: DuplicateOf) {
    val day = d.firstUploadedAt?.take(10)?.split("-")?.takeIf { it.size == 3 }?.let { (y, m, dd) -> "$dd/$m/$y" }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Text(
            "כבר צילמתם את הקבלה הזו" + (day?.let { " ב-$it" } ?: "") + ". " +
                if (d.replaced) "שמרנו את הצילום הזה, שנקרא טוב יותר, במקום הקודם." else "היא שמורה פעם אחת בלבד.",
            Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

/**
 * The lines read don't add up to the printed total. If the bottom of the receipt wasn't
 * photographed, ask for the rest; if top and bottom are both there, lines were misread:
 * ask for a clearer photo instead.
 */
@Composable
private fun IncompleteNotice(c: Completeness, onAddPhoto: () -> Unit, onRetake: () -> Unit) {
    val missing = c.missingAmount
    // "11 of 13 items": only when items are missing (a misread price can leave the count right)
    val counted = c.printedItems?.let { n -> c.linesRead?.takeIf { it < n }?.let { " (קראנו $it מתוך $n פריטים)" } } ?: ""
    val text = when {
        c.suggest == "add_rest" -> "לא מצאנו את הסכום לתשלום. אם הקבלה לא צולמה עד סופה, הוסיפו צילום של ההמשך."
        missing == null -> "לא הצלחנו לקרוא את הסכום לתשלום. אפשר לצלם שוב, ישר ובאור טוב."
        missing > 0 -> "קראנו פריטים בסך ${shekel(c.linesSum)} מתוך ${shekel(c.printedTotal ?: 0.0)}$counted. " +
            "כנראה חלק מהשורות לא נקראו טוב: צלמו שוב, ישר ובאור טוב."
        else -> "סכום הפריטים (${shekel(c.linesSum)}) גבוה מהסכום לתשלום (${shekel(c.printedTotal ?: 0.0)}). " +
            "ייתכן ששורה נקראה פעמיים: אפשר להסיר אותה ברשימה למטה, או לצלם שוב."
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
        Column(Modifier.padding(14.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
            Row {
                if (c.suggest == "add_rest") {
                    TextButton(onClick = onAddPhoto) {
                        Text("הוספת צילום של ההמשך", color = MaterialTheme.colorScheme.onErrorContainer, fontWeight = FontWeight.Bold)
                    }
                }
                TextButton(onClick = onRetake) {
                    Text("צילום מחדש", color = MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = if (c.suggest == "add_rest") FontWeight.Normal else FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun ComparisonCard(c: StoreComparison) {
    var expanded by rememberSaveable(c.chain, c.storeId) { mutableStateOf(false) }
    val cheaper = c.saving > 0.005
    // Dearer elsewhere is good news about this shopping, not an error
    val accent = if (cheaper) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Card(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth().animateContentSize(),
        colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.store ?: c.chain, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(
                    if (cheaper) "${shekel(c.saving)} פחות" else "${shekel(-c.saving)} יותר",
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = accent,
                )
            }
            Text(
                "${c.itemsMatched} מתוך ${c.itemsTotal} המוצרים: ${shekel(c.costThere)} במקום ${shekel(c.paidForMatched)}" +
                    " (${pct(kotlin.math.abs(c.savingPct))} ${if (cheaper) "זול" else "יקר"} יותר)",
                style = MaterialTheme.typography.bodyMedium,
            )
            c.biggestGap?.let { g ->
                Text("הכי משתלם שם: ${g.name ?: g.itemCode}", style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp))
                Text("שילמתם ${shekel(g.paid)}, שם ${shekel(g.costThere)} (${amountText(g)})" +
                    if (g.match == "approximate") " · הותאם לפי שם: ${g.nameThere}" else "",
                    style = MaterialTheme.typography.bodySmall)
            }
            if (expanded) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                c.items.forEach { GapRow(it) }
            } else {
                Text("הקישו לפירוט", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun GapRow(g: GapItem) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(g.name ?: g.itemCode, style = MaterialTheme.typography.bodyMedium)
            Text(
                amountText(g) + (if (g.match == "approximate") " · שם: ${g.nameThere}" else "") +
                    (g.offerThere?.let { " · מבצע: $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text("${shekel(g.paid)} → ${shekel(g.costThere)}", style = MaterialTheme.typography.bodyMedium)
            Text(
                ltr(if (g.gap >= 0) "-${shekel(g.gap)}" else "+${shekel(-g.gap)}"),
                style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
                color = if (g.gap >= 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}

private fun amountText(g: GapItem) =
    if (g.unit == "kg") "${qty(g.amount)} ק\"ג" else "${qty(g.amount)} יח'"

// --- image handling --------------------------------------------------------------

private fun newReceiptUri(context: Context): Uri {
    val dir = File(context.cacheDir, "receipts").apply { mkdirs() }
    val file = File(dir, "receipt-${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(context, "${context.packageName}.files", file)
}

private const val MAX_SIDE = 2400  // enough for OCR of receipt digits; keeps uploads ~1 MB

/**
 * Decode, apply EXIF rotation (camera photos are often stored sideways),
 * downscale and re-encode as JPEG for upload.
 */
fun prepareReceiptJpeg(context: Context, uri: Uri): ByteArray {
    val decoded = decodeSampled(context, uri, MAX_SIDE)
    val rotation = context.contentResolver.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
    val longSide = max(decoded.width, decoded.height)
    val scale = if (longSide > MAX_SIDE) MAX_SIDE.toFloat() / longSide else 1f
    val matrix = Matrix().apply {
        if (scale != 1f) postScale(scale, scale)
        if (rotation != 0) postRotate(rotation.toFloat())
    }
    val bitmap = if (matrix.isIdentity) decoded
    else Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)

    return ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        out.toByteArray()
    }
}

/** Decode at the smallest power-of-two reduction that keeps the long side >= [maxSide]. */
private fun decodeSampled(context: Context, uri: Uri, maxSide: Int): Bitmap {
    val resolver = context.contentResolver
    // A bounds-only decode returns null by design; the result is in [bounds].
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    (resolver.openInputStream(uri) ?: throw IOException("לא ניתן לפתוח את התמונה"))
        .use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("הקובץ אינו תמונה")
    var sample = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
    return resolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: throw IOException("לא ניתן לקרוא את התמונה")
}
