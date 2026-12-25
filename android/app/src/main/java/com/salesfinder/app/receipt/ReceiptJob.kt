package com.salesfinder.app.receipt

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.salesfinder.app.MainActivity
import com.salesfinder.app.R
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.ReceiptLine
import com.salesfinder.app.data.ReceiptResult
import com.salesfinder.app.ui.Load
import com.salesfinder.app.ui.friendlyError
import com.salesfinder.app.ui.prepareReceiptJpeg
import com.salesfinder.app.ui.shekel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The receipt being worked on: its photos, the upload and the result.
 *
 * It lives for the whole app process, not inside the receipt screen, so
 * switching tabs (or apps) doesn't cancel an upload. When it finishes while
 * the receipt screen isn't showing, a notification says so.
 */
object ReceiptJob {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    /** Photos of one receipt, top to bottom. A long receipt takes several. */
    val pages = mutableStateListOf<Uri>()
    var state by mutableStateOf<Load<ReceiptResult>?>(null)
        private set

    /** A result arrived while the user was elsewhere and hasn't been looked at. */
    var unseen by mutableStateOf(false)
        private set

    /** Set by the receipt screen while it is on screen. */
    var screenVisible = false
        set(value) {
            field = value
            if (value) {
                unseen = false
                NotificationManagerCompat.from(appContext ?: return).cancel(NOTIFICATION_ID)
            }
        }

    private var appContext: Context? = null

    val busy get() = state == Load.Loading

    fun analyze(context: Context, api: Api, favorites: Set<String>) {
        if (busy || pages.isEmpty()) return
        val app = context.applicationContext.also { appContext = it }
        val photos = pages.toList()
        state = Load.Loading
        job = scope.launch {
            val result = try {
                val files = withContext(Dispatchers.Default) {
                    photos.map { uri ->
                        if (ReceiptFiles.isPdf(uri)) Api.ReceiptFile(java.io.File(uri.path!!).readBytes(), pdf = true)
                        else Api.ReceiptFile(prepareReceiptJpeg(app, uri), pdf = false)
                    }
                }
                Load.Ok(api.uploadReceipt(files, favorites))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Load.Failed(friendlyError(e))
            }
            state = result
            if (!screenVisible) {
                unseen = true
                notifyDone(app, result)
            }
        }
    }

    /** Lines being removed/restored right now. */
    var pendingLines by mutableStateOf(emptySet<Int>())
        private set

    /** Remove a misread line from the saved receipt (or restore it), then show the updated comparison. */
    fun toggleLine(api: Api, favorites: Set<String>, line: ReceiptLine) {
        val current = (state as? Load.Ok)?.value ?: return
        val id = current.receiptId ?: return
        if (line.lineNo in pendingLines) return
        pendingLines = pendingLines + line.lineNo
        scope.launch {
            try {
                api.setLineExcluded(id, line.lineNo, !line.excluded)
                val updated = api.receipt(id, favorites)
                if ((state as? Load.Ok)?.value?.receiptId == id) {
                    state = Load.Ok(updated.copy(completeness = current.completeness, newReceipt = current.newReceipt,
                        duplicateOf = current.duplicateOf))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Leave the line as it was; the button can be tapped again.
            } finally {
                pendingLines = pendingLines - line.lineNo
            }
        }
    }

    /** Back to the photos (after an error, or to add the rest of the receipt). */
    fun backToPhotos() {
        if (!busy) state = null
    }

    /** Files being imported (a PDF is rendered page by page). */
    var importing by mutableStateOf(false)
        private set
    /** Why the last import failed, for the receipt screen to show once. */
    var importError by mutableStateOf<String?>(null)

    /**
     * Add gallery photos, shared files or PDFs (one page each) to the receipt, in order.
     * [fresh]: a file shared from another app starts a new receipt.
     */
    fun addFiles(context: Context, uris: List<Uri>, fresh: Boolean = false) {
        if (uris.isEmpty() || importing) return
        val app = context.applicationContext.also { appContext = it }
        if (fresh && !busy) { pages.clear(); state = null }
        if (state != null) return              // showing a result or uploading: not mid-receipt
        importing = true
        importError = null
        scope.launch {
            try {
                for (uri in uris) {
                    if (pages.size >= MAX_PAGES) break
                    pages.add(withContext(Dispatchers.IO) { ReceiptFiles.import(app, uri) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                importError = e.message ?: "לא הצלחנו לפתוח את הקובץ"
            } finally {
                importing = false
            }
        }
    }

    /** Start a new receipt; cancels an upload in progress. */
    fun startOver() {
        job?.cancel()
        pages.clear()
        appContext?.let { ReceiptFiles.cleanUp(it, emptyList()) }
        state = null
        unseen = false
    }

    // --- notification ---------------------------------------------------------------

    private const val CHANNEL = "receipts"
    private const val NOTIFICATION_ID = 2
    const val EXTRA_OPEN = "open"
    /** The server takes at most this many photos (pages) per receipt. */
    const val MAX_PAGES = 6
    const val OPEN_RECEIPT = "receipt"

    private fun notifyDone(ctx: Context, result: Load<ReceiptResult>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "עיבוד קבלות", NotificationManager.IMPORTANCE_DEFAULT),
        )
        val (title, text) = when (result) {
            is Load.Ok -> {
                val r = result.value
                val best = r.comparisons.firstOrNull()
                when {
                    r.store == null -> "הקבלה עובדה" to "לא זיהינו מאיזו חנות היא"
                    best != null && best.saving > 0.005 ->
                        "הקבלה מוכנה" to "ב${best.store ?: best.chain} הייתם חוסכים ${shekel(best.saving)}"
                    else -> "הקבלה מוכנה" to "שילמתם את המחיר הזול ביותר בחנויות שלכם"
                }
            }
            is Load.Failed -> "לא הצלחנו לעבד את הקבלה" to result.message
            else -> return
        }
        val open = PendingIntent.getActivity(
            ctx, NOTIFICATION_ID,
            Intent(ctx, MainActivity::class.java).putExtra(EXTRA_OPEN, OPEN_RECEIPT)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        NotificationManagerCompat.from(ctx).notify(
            NOTIFICATION_ID,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build(),
        )
    }
}
