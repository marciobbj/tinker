package com.pdfreader.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Generates and caches high-DPI cover thumbnails (page 0) for PDF documents.
 * Uses Android's native PdfRenderer so covers always render in true original colors
 * (independent of dark mode) without contending with MuPDF's render thread.
 */
object CoverCache {

    private const val TARGET_WIDTH_PX = 320
    private const val MAX_HEIGHT_PX = 520

    private val memoryCache = object : LruCache<String, Bitmap>(40) {}

    fun uriHash(uri: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    fun getPersistedPdfFile(context: Context, uri: String): File {
        val pdfDir = File(context.filesDir, "pdfs").apply { mkdirs() }
        return File(pdfDir, "${uriHash(uri)}.pdf")
    }

    private fun getCoverFile(context: Context, uri: String): File {
        val coverDir = File(context.filesDir, "covers").apply { mkdirs() }
        return File(coverDir, "${uriHash(uri)}.jpg")
    }

    fun getFromMemory(uri: String): Bitmap? {
        val bmp = memoryCache.get(uri)
        return bmp?.takeUnless { it.isRecycled }
    }

    suspend fun getOrCreateCover(context: Context, uri: String): Bitmap? = withContext(Dispatchers.IO) {
        getFromMemory(uri)?.let { return@withContext it }

        val appCtx = context.applicationContext
        val coverFile = getCoverFile(appCtx, uri)

        // 1. Try disk cache
        if (coverFile.exists() && coverFile.length() > 0) {
            val decoded = try {
                BitmapFactory.decodeFile(coverFile.absolutePath)
            } catch (_: Exception) {
                null
            }
            if (decoded != null) {
                memoryCache.put(uri, decoded)
                return@withContext decoded
            }
        }

        // 2. Render page 0 via PdfRenderer from persisted local copy or ContentResolver URI
        val rendered = renderFirstPage(appCtx, uri) ?: return@withContext null

        // 3. Persist JPEG thumbnail atomically
        try {
            val tmp = File(coverFile.parentFile, "${coverFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                rendered.compress(Bitmap.CompressFormat.JPEG, 86, out)
            }
            if (!tmp.renameTo(coverFile)) {
                tmp.copyTo(coverFile, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {}

        memoryCache.put(uri, rendered)
        rendered
    }

    private fun renderFirstPage(context: Context, uriStr: String): Bitmap? {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        var page: PdfRenderer.Page? = null
        return try {
            val localFile = getPersistedPdfFile(context, uriStr)
            pfd = if (localFile.exists() && localFile.length() > 0) {
                ParcelFileDescriptor.open(localFile, ParcelFileDescriptor.MODE_READ_ONLY)
            } else {
                context.contentResolver.openFileDescriptor(Uri.parse(uriStr), "r")
            }
            if (pfd == null) return null

            renderer = PdfRenderer(pfd)
            if (renderer.pageCount <= 0) return null

            page = renderer.openPage(0)
            val pageW = page.width.coerceAtLeast(1)
            val pageH = page.height.coerceAtLeast(1)
            val scale = minOf(
                TARGET_WIDTH_PX.toFloat() / pageW.toFloat(),
                MAX_HEIGHT_PX.toFloat() / pageH.toFloat()
            )
            val bmpW = (pageW * scale).toInt().coerceAtLeast(1)
            val bmpH = (pageH * scale).toInt().coerceAtLeast(1)

            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        } catch (_: Exception) {
            null
        } finally {
            try { page?.close() } catch (_: Exception) {}
            try { renderer?.close() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
        }
    }

    fun deleteCover(context: Context, uri: String) {
        memoryCache.remove(uri)
        try {
            val f = getCoverFile(context.applicationContext, uri)
            if (f.exists()) f.delete()
        } catch (_: Exception) {}
    }
}
