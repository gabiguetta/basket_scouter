package com.salesfinder.app.receipt

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.math.max

/**
 * Receipt files from outside the camera: gallery photos, files shared from other
 * apps, and PDF receipts (online shops send those). Everything is copied into the
 * app's cache right away, because a shared file's read permission ends with the
 * sharing screen.
 */
object ReceiptFiles {
    fun isPdf(context: Context, uri: Uri): Boolean =
        context.contentResolver.getType(uri) == "application/pdf" ||
            uri.lastPathSegment?.lowercase()?.endsWith(".pdf") == true

    /**
     * A copy (in the cache) of [uri]. A PDF stays a PDF: the server reads its text
     * exactly (an online shop's invoice), and renders it only if it is a scan.
     */
    fun import(context: Context, uri: Uri): Uri {
        val dir = File(context.cacheDir, "receipt-in").apply { mkdirs() }
        val copy = File(dir, UUID.randomUUID().toString())
        (context.contentResolver.openInputStream(uri) ?: throw IOException("לא ניתן לפתוח את הקובץ")).use { input ->
            copy.outputStream().use { input.copyTo(it) }
        }
        if (!isPdf(context, uri) && !isPdfFile(copy)) return Uri.fromFile(copy)
        val pdf = File(dir, "${copy.name}.pdf")
        copy.renameTo(pdf)
        // Fail here (not at upload) if it can't be opened, e.g. a password.
        firstPage(pdf, 64)?.recycle() ?: throw IOException("לא הצלחנו לפתוח את ה-PDF")
        return Uri.fromFile(pdf)
    }

    fun isPdfFile(f: File) = f.exists() && f.inputStream().use { s ->
        val head = ByteArray(5); s.read(head) == 5 && String(head) == "%PDF-"
    }

    fun isPdf(uri: Uri) = uri.scheme == "file" && uri.path?.endsWith(".pdf") == true

    /** The first page as an image, long side [longSide] px (thumbnails); null if it can't be opened. */
    fun firstPage(pdf: File, longSide: Int): Bitmap? = try {
        PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
            if (r.pageCount == 0) null else r.openPage(0).use { page ->
                val scale = longSide.toFloat() / max(page.width, page.height)
                Bitmap.createBitmap((page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1),
                    Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(Color.WHITE)
                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    } catch (e: SecurityException) {
        throw IOException("ה-PDF מוגן בסיסמה. פתחו אותו ושמרו עותק בלי סיסמה.")
    } catch (e: IOException) {
        null
    }

    /** Drop imported files no longer in use. */
    fun cleanUp(context: Context, keep: Collection<Uri>) {
        val keepPaths = keep.mapNotNull { it.path }.toSet()
        File(context.cacheDir, "receipt-in").listFiles()?.forEach { if (it.path !in keepPaths) it.delete() }
    }
}
