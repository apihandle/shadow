package com.shadow.agent.study

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import com.shadow.agent.ocr.NovaOcrEngine
import com.shadow.agent.ocr.OcrLogic
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * RAM-only Study PDF page reader (v1.5.10).
 *
 * The user picks one PDF through SAF (OpenDocument,
 * application/pdf); it is opened seekable via
 * contentResolver.openFileDescriptor(uri, "r") straight into
 * [PdfRenderer] — zero bytes are copied to filesDir/cacheDir and
 * no storage permission is involved. A coroutine [Mutex]
 * serializes page access so strictly ONE [PdfRenderer.Page] is
 * open at a time, always inside `page.use {}`; renders happen on
 * Dispatchers.Default only when the user turns a page or taps
 * Explain/Flashcards.
 *
 * Page content for Gemini ([preparePage]): on API 35+ native
 * Page.getTextContents() text is preferred; on API 26-34 (or a
 * scanned page) the v1.5.7 on-device [NovaOcrEngine] reads the
 * rendered page in RAM; when neither yields usable text
 * (diagram/math/scanned page, OCR model not downloaded) the
 * fallback is one <=720px JPEG 60 frame of the active page.
 * Extracted text is OTP/card-redacted via [PdfStudyLogic]
 * before it can leave the phone.
 *
 * Bitmap ownership: [renderDisplay] hands the bitmap to the
 * caller, who must recycle it when replaced/disposed. Every
 * internal bitmap is recycled in finally {} (the OCR engine
 * recycles the one it is handed). [close] deterministically
 * closes the renderer and its file descriptor; call it from
 * DisposableEffect.onDispose.
 */
class NovaPdfStudyReader private constructor(
    private val descriptor: ParcelFileDescriptor,
    private val renderer: PdfRenderer
) {

    /** Total pages in the opened PDF (>= 1). */
    val pageCount: Int = renderer.pageCount

    /** Serializes page opens: one PdfRenderer.Page at a time. */
    private val pageMutex = Mutex()

    @Volatile
    private var closed = false

    /**
     * One active page prepared for Gemini: either redacted
     * [text] (TEXT route, [jpeg] null) or one bounded [jpeg]
     * frame (VISION route, [text] null). Never both, never a
     * whole document.
     */
    data class PreparedPage(
        val route: PdfStudyLogic.SendRoute,
        val text: String?,
        val jpeg: ByteArray?
    ) {
        // ByteArray needs content equality for a sane data class.
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PreparedPage) return false
            return route == other.route && text == other.text &&
                jpeg.contentEquals(other.jpeg)
        }

        override fun hashCode(): Int {
            var result = route.hashCode()
            result = 31 * result + (text?.hashCode() ?: 0)
            result = 31 * result +
                (jpeg?.contentHashCode() ?: 0)
            return result
        }
    }

    /**
     * Renders page [index] (clamped) white-backed at
     * <= [PdfStudyLogic.MAX_DISPLAY_PX] for Compose display.
     * The CALLER owns the returned bitmap and must recycle it.
     * Null when closed or the page cannot be rendered.
     */
    suspend fun renderDisplay(index: Int): Bitmap? {
        if (closed) return null
        val pageIndex = PdfStudyLogic.clampPage(index, pageCount)
        return pageMutex.withLock {
            if (closed) return@withLock null
            withContext(Dispatchers.Default) {
                runCatching {
                    renderer.openPage(pageIndex).use { page ->
                        renderPageBitmap(
                            page, PdfStudyLogic.MAX_DISPLAY_PX
                        )
                    }
                }.getOrNull()
            }
        }
    }

    /**
     * Prepares the single active page for Gemini. Native text
     * (API 35+) first, on-device OCR ([script]) next, bounded
     * vision JPEG last. The JPEG fallback bytes are rendered in
     * the same single page opening (before OCR consumes its
     * bitmap) but are only returned — and only sent by the
     * caller — on the VISION route. Null when closed or the
     * page cannot be read at all.
     */
    suspend fun preparePage(
        index: Int,
        script: OcrLogic.Script
    ): PreparedPage? {
        if (closed) return null
        val pageIndex = PdfStudyLogic.clampPage(index, pageCount)

        // Phase 1 (mutex, one page open): native text + the two
        // bounded bitmaps (OCR/display-size and JPEG-size).
        var nativeText: String? = null
        var ocrBitmap: Bitmap? = null
        var jpegBytes: ByteArray? = null
        pageMutex.withLock {
            if (closed) return null
            withContext(Dispatchers.Default) {
                runCatching {
                    renderer.openPage(pageIndex).use { page ->
                        if (PdfStudyLogic.nativeTextAvailable(
                                Build.VERSION.SDK_INT
                            )
                        ) {
                            nativeText = runCatching {
                                page.textContents
                                    .joinToString("\n") { it.text }
                            }.getOrNull()
                        }
                        if (!PdfStudyLogic.isUsableText(
                                nativeText
                            )
                        ) {
                            // Vision fallback bytes first, while
                            // the page is open; discarded unused
                            // when OCR text wins.
                            val jpegBitmap = renderPageBitmap(
                                page, PdfStudyLogic.MAX_GEMINI_PX
                            )
                            try {
                                val out = ByteArrayOutputStream()
                                jpegBitmap.compress(
                                    Bitmap.CompressFormat.JPEG,
                                    PdfStudyLogic.JPEG_QUALITY,
                                    out
                                )
                                jpegBytes = out.toByteArray()
                            } finally {
                                jpegBitmap.recycle()
                            }
                            ocrBitmap = renderPageBitmap(
                                page, PdfStudyLogic.MAX_DISPLAY_PX
                            )
                        }
                    }
                }.onFailure {
                    ocrBitmap?.recycle()
                    ocrBitmap = null
                    jpegBytes = null
                }
            }
        }

        // Native text route: no OCR, no image tokens.
        if (PdfStudyLogic.routeFor(nativeText) ==
            PdfStudyLogic.SendRoute.TEXT
        ) {
            ocrBitmap?.recycle()
            return PreparedPage(
                route = PdfStudyLogic.SendRoute.TEXT,
                text = PdfStudyLogic.redactPageText(
                    nativeText.orEmpty()
                ),
                jpeg = null
            )
        }

        // Phase 2 (page already closed): on-device OCR in RAM.
        // NovaOcrEngine always recycles the bitmap it is handed.
        val bitmapForOcr = ocrBitmap
        if (bitmapForOcr != null) {
            val ocr = NovaOcrEngine.recognize(bitmapForOcr, script)
            if (ocr.kind == OcrLogic.OutcomeKind.TEXT &&
                PdfStudyLogic.routeFor(ocr.text) ==
                PdfStudyLogic.SendRoute.TEXT
            ) {
                return PreparedPage(
                    route = PdfStudyLogic.SendRoute.TEXT,
                    text = PdfStudyLogic.redactPageText(ocr.text),
                    jpeg = null
                )
            }
            // EMPTY / MODEL_UNAVAILABLE / FAILED / too-short
            // text: diagram or scanned page — vision fallback.
        }

        val jpeg = jpegBytes
        return if (jpeg != null && jpeg.isNotEmpty()) {
            PreparedPage(
                route = PdfStudyLogic.SendRoute.VISION,
                text = null,
                jpeg = jpeg
            )
        } else {
            null
        }
    }

    /** Renders [page] white-backed, longest side <= [maxPx]. */
    private fun renderPageBitmap(
        page: PdfRenderer.Page,
        maxPx: Int
    ): Bitmap {
        val (width, height) = PdfStudyLogic.scaledSize(
            page.width, page.height, maxPx
        )
        val bitmap = Bitmap.createBitmap(
            width, height, Bitmap.Config.ARGB_8888
        )
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(
                bitmap, null, null,
                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
            )
        } catch (error: Exception) {
            bitmap.recycle()
            throw error
        }
        return bitmap
    }

    /**
     * Closes the renderer and its file descriptor. Idempotent;
     * safe to call from DisposableEffect.onDispose. A render
     * already holding the mutex finishes first in practice —
     * callers stop launching new work before closing.
     */
    fun close() {
        if (closed) return
        closed = true
        runCatching { renderer.close() }
        runCatching { descriptor.close() }
    }

    /**
     * Mutex-guarded [close]: waits for an in-flight page render
     * to finish instead of closing the renderer under it. The
     * UI launches this on the application scope from onDispose
     * (the composition scope is already cancelled by then).
     */
    suspend fun closeAndWait() {
        pageMutex.withLock { close() }
    }

    companion object {
        /**
         * Opens the SAF-picked [uri] seekable on Dispatchers.IO
         * with zero disk copies. Null when the document cannot
         * be opened as a PDF or has no pages (descriptor closed
         * on every failure path).
         */
        suspend fun open(
            context: Context,
            uri: Uri
        ): NovaPdfStudyReader? = withContext(Dispatchers.IO) {
            val descriptor = runCatching {
                context.contentResolver
                    .openFileDescriptor(uri, "r")
            }.getOrNull() ?: return@withContext null
            val renderer = runCatching {
                PdfRenderer(descriptor)
            }.getOrElse {
                runCatching { descriptor.close() }
                return@withContext null
            }
            if (renderer.pageCount <= 0) {
                runCatching { renderer.close() }
                runCatching { descriptor.close() }
                return@withContext null
            }
            NovaPdfStudyReader(descriptor, renderer)
        }
    }
}
