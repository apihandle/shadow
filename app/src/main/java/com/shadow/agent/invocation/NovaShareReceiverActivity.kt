package com.shadow.agent.invocation

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.shadow.agent.ShadowApplication
import com.shadow.agent.ui.theme.AppearanceMode
import com.shadow.agent.ui.theme.ShadowTheme
import com.shadow.agent.ocr.OcrFrameHolder
import com.shadow.agent.ocr.OcrLogic
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Share-sheet receiver (v1.5.4): Share -> Nova for text/URLs,
 * homework images and PDFs. Zero-storage: content:// URIs are
 * streamed via ContentResolver on Dispatchers.IO, decoded/rendered
 * in RAM only (image max 720px JPEG 60, PDF max 10 pages), bitmaps
 * recycled in finally {}, and not one byte is copied to
 * filesDir/cacheDir. No storage permission is ever requested.
 *
 * Image/PDF shares route into Interactive Teacher Study Mode;
 * text/URL shares go to normal Nova. Shared text is capped and
 * OTP/card-redacted before it can reach Gemini.
 */
class NovaShareReceiverActivity : androidx.appcompat.app.AppCompatActivity() {

    private var preview by mutableStateOf("")
    private var status by mutableStateOf<String?>("Share mil gaya...")
    private var replyBaseline by mutableStateOf<Int?>(null)

    /**
     * Share awaiting explicit user confirmation (v1.5.22):
     * this activity is exported, so nothing connects to
     * Gemini Live or sends content until the user taps
     * "Gemini ko bhejo" on the sheet.
     */
    private var pendingShare by mutableStateOf<PendingShare?>(null)

    private data class PendingShare(
        val kind: TextShareLogic.ShareKind,
        val sharedText: TextShareLogic.Sanitized,
        val streamUri: Uri?
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as ShadowApplication).container
        setContent {
            val messages by container.geminiLiveClient.messages
                .collectAsState()
            val baseline = replyBaseline
            val reply = if (baseline == null) {
                null
            } else {
                messages.size
                latestReplyAfter(container, baseline)
            }
            ShadowTheme(appearance = AppearanceMode.DARK) {
                TextShareSheet(
                    title = "Nova ko share kiya",
                    preview = preview,
                    status = status,
                    reply = reply,
                    chips = emptyList(),
                    approveLabel = if (pendingShare != null) {
                        "Gemini ko bhejo"
                    } else {
                        null
                    },
                    onApprove = { confirmPendingShare() },
                    onDismiss = { finish() }
                )
            }
        }
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        val container = (application as ShadowApplication).container
        val kind = TextShareLogic.shareKind(intent?.type)
        if (intent?.action != Intent.ACTION_SEND ||
            kind == TextShareLogic.ShareKind.UNSUPPORTED
        ) {
            status = "Ye share Nova abhi nahi le sakta " +
                "(text, photo ya PDF bhejo)."
            return
        }
        if (!container.apiKeyStore.hasApiKey()) {
            status = "Pehle Nova me apni Gemini API key add karo, " +
                "phir dobara share karo."
            return
        }
        val sharedText = TextShareLogic.sanitize(
            intent.getStringExtra(Intent.EXTRA_TEXT)
        )
        preview = when (kind) {
            TextShareLogic.ShareKind.TEXT -> sharedText.text
            TextShareLogic.ShareKind.IMAGE ->
                "Photo share hui hai — Study Mode me samjhata hun."
            TextShareLogic.ShareKind.PDF ->
                "PDF share hui hai — Study Mode me samjhata hun."
            TextShareLogic.ShareKind.UNSUPPORTED -> ""
        }
        val streamUri = IntentCompat.getParcelableExtra(
            intent, Intent.EXTRA_STREAM, Uri::class.java
        )
        // Wait for the user's explicit tap; no Live connect,
        // no sendText, no image/PDF read before that.
        pendingShare = PendingShare(kind, sharedText, streamUri)
        status = "Gemini ko bhejne se pehle confirm karo."
    }

    /** User tapped "Gemini ko bhejo": now connect + send. */
    private fun confirmPendingShare() {
        val pending = pendingShare ?: return
        pendingShare = null
        val container = (application as ShadowApplication).container
        val kind = pending.kind
        val sharedText = pending.sharedText
        val streamUri = pending.streamUri
        status = "Nova taiyaar kar raha hai..."
        replyBaseline = container.geminiLiveClient.messages.value.size
        lifecycleScope.launch {
            val study = TextShareLogic.routesToStudy(kind)
            if (!ensureLiveConnected(container, study)) {
                status = "Connect nahi ho paya. Internet check " +
                    "karke dobara share karo."
                return@launch
            }
            val ok = when (kind) {
                TextShareLogic.ShareKind.TEXT -> {
                    if (!sharedText.isUsable) {
                        false
                    } else {
                        container.geminiLiveClient.sendText(
                            TextShareLogic.shareTextPrompt(
                                sharedText.text
                            )
                        )
                        true
                    }
                }
                TextShareLogic.ShareKind.IMAGE ->
                    sendSharedImage(streamUri)
                TextShareLogic.ShareKind.PDF ->
                    sendSharedPdf(streamUri)
                TextShareLogic.ShareKind.UNSUPPORTED -> false
            }
            status = if (ok) {
                null
            } else {
                "Share padh nahi paya. Dobara try karo."
            }
        }
    }

    /** Decodes the shared image in RAM and sends one JPEG frame. */
    private suspend fun sendSharedImage(uri: Uri?): Boolean {
        if (uri == null) return false
        val jpeg = withContext(Dispatchers.IO) {
            runCatching { decodeImageJpeg(uri) }.getOrNull()
        } ?: return false
        // v1.5.7: one-shot RAM frame for
        // extract_text_from_image(source=shared); consumed by
        // first OCR, expires in 5 min, never written to disk.
        OcrFrameHolder.deposit(OcrLogic.Source.SHARED, jpeg)
        val container = (application as ShadowApplication).container
        if (!container.geminiLiveClient.sendScreenImage(jpeg)) {
            return false
        }
        container.geminiLiveClient.sendText(
            TextShareLogic.SHARE_IMAGE_PROMPT
        )
        return true
    }

    /**
     * Two-pass decode: bounds first, inSampleSize downscale, exact
     * scale to max 720px height, JPEG 60 into a RAM byte array.
     * Every bitmap is recycled; nothing touches disk.
     */
    private fun decodeImageJpeg(uri: Uri): ByteArray? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, bounds)
        } ?: return null
        if (bounds.outHeight <= 0 || bounds.outWidth <= 0) {
            return null
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize =
                TextShareLogic.sampleSizeFor(bounds.outHeight)
        }
        var bitmap = contentResolver.openInputStream(uri)?.use {
            input -> BitmapFactory.decodeStream(input, null, options)
        } ?: return null
        try {
            val (targetW, targetH) = TextShareLogic.scaledSize(
                bitmap.width, bitmap.height
            )
            if (targetW != bitmap.width ||
                targetH != bitmap.height
            ) {
                val scaled = Bitmap.createScaledBitmap(
                    bitmap, targetW, targetH, true
                )
                if (scaled !== bitmap) {
                    bitmap.recycle()
                    bitmap = scaled
                }
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(
                Bitmap.CompressFormat.JPEG,
                TextShareLogic.IMAGE_JPEG_QUALITY, out
            )
            return out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Renders up to 10 PDF pages in RAM (one page at a time) and
     * sends them as JPEG frames; on API 35+ extracted page text is
     * included (bounded) so the tutor can quote it exactly.
     */
    private suspend fun sendSharedPdf(uri: Uri?): Boolean {
        if (uri == null) return false
        val pages = withContext(Dispatchers.IO) {
            runCatching { renderPdfPages(uri) }.getOrNull()
        } ?: return false
        if (pages.first.isEmpty() && pages.second.isBlank()) {
            return false
        }
        val container = (application as ShadowApplication).container
        pages.first.forEach { jpeg ->
            container.geminiLiveClient.sendScreenImage(jpeg)
        }
        val prompt = if (pages.second.isNotBlank()) {
            TextShareLogic.SHARE_PDF_PROMPT +
                "\nPDF text:\n" + TextShareLogic.sanitize(
                    pages.second
                ).text
        } else {
            TextShareLogic.SHARE_PDF_PROMPT
        }
        container.geminiLiveClient.sendText(prompt)
        return true
    }

    /** Returns (page JPEGs, extracted text) — RAM only. */
    private fun renderPdfPages(
        uri: Uri
    ): Pair<List<ByteArray>, String> {
        val descriptor = contentResolver
            .openFileDescriptor(uri, "r") ?: return emptyList<ByteArray>() to ""
        descriptor.use { fd ->
            PdfRenderer(fd).use { renderer ->
                val count = TextShareLogic.pdfPagesToRead(
                    renderer.pageCount
                )
                val jpegs = mutableListOf<ByteArray>()
                val text = StringBuilder()
                for (index in 0 until count) {
                    renderer.openPage(index).use { page ->
                        if (Build.VERSION.SDK_INT >= 35) {
                            runCatching {
                                page.textContents.forEach { part ->
                                    text.append(part.text)
                                        .append('\n')
                                }
                            }
                        }
                        val scale = TextShareLogic
                            .MAX_IMAGE_HEIGHT_PX.toFloat() /
                            page.height.coerceAtLeast(1)
                        val width = (page.width * scale).toInt()
                            .coerceAtLeast(1)
                        val height = TextShareLogic
                            .MAX_IMAGE_HEIGHT_PX
                        val bitmap = Bitmap.createBitmap(
                            width, height, Bitmap.Config.ARGB_8888
                        )
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(
                                bitmap, null, null,
                                PdfRenderer.Page
                                    .RENDER_MODE_FOR_DISPLAY
                            )
                            val out = ByteArrayOutputStream()
                            bitmap.compress(
                                Bitmap.CompressFormat.JPEG,
                                TextShareLogic.IMAGE_JPEG_QUALITY,
                                out
                            )
                            jpegs += out.toByteArray()
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    if (text.length >=
                        TextShareLogic.MAX_PDF_TEXT_CHARS
                    ) {
                        break
                    }
                }
                return jpegs to TextShareLogic.capPdfText(
                    text.toString()
                )
            }
        }
    }
}
