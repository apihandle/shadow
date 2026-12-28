package com.shadow.agent.ui.study

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.invocation.ensureLiveConnected
import com.shadow.agent.study.NovaPdfStudyReader
import com.shadow.agent.study.PdfStudyLogic
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.theme.ShadowPalette
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Study PDF entry (v1.5.10): SAF-pick one PDF, read it page by
 * page in RAM only (zero disk copies), scrub pages with
 * prev/next/slider, and send ONLY the active page to the Study
 * tutor via Explain Page / Make Flashcards — redacted extracted
 * text when available, else one <=720px JPEG frame through the
 * existing GeminiLiveClient.sendScreenImage + sendText path
 * (same as camera/share). The reader is closed and the display
 * bitmap recycled on dispose; Study stays screenshot-friendly
 * (no FLAG_SECURE here).
 */
@Composable
fun PdfStudySection(
    container: AppContainer,
    palette: ShadowPalette,
    hasKey: Boolean,
    profileLanguage: String?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reader by remember { mutableStateOf<NovaPdfStudyReader?>(null) }
    var pageIndex by remember { mutableStateOf(0) }
    var displayBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var loading by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    // Screen-awake while a Study PDF page is open (v1.5.12,
    // route-scoped FLAG_KEEP_SCREEN_ON, no WAKE_LOCK).
    KeepScreenOnEffect(enabled = reader != null)

    fun closeReader() {
        displayBitmap?.recycle()
        displayBitmap = null
        val open = reader
        reader = null
        pageIndex = 0
        if (open != null) {
            container.applicationScope.launch {
                open.closeAndWait()
            }
        }
    }

    // Memory pressure (v1.5.11): onTrimMemory flush recycles
    // the cached PDF display bitmap (page re-renders on next
    // turn); the reader/PDF itself stays open.
    LaunchedEffect(Unit) {
        container.thermalGuard.trimEvents.collect { action ->
            if (action != com.shadow.agent.core
                    .TrimAction.NONE
            ) {
                val cached = displayBitmap
                displayBitmap = null
                cached?.recycle()
            }
        }
    }

    // Deterministic cleanup when leaving Study Mode: recycle
    // the display bitmap, close renderer + descriptor.
    DisposableEffect(Unit) {
        onDispose {
            displayBitmap?.recycle()
            displayBitmap = null
            val open = reader
            reader = null
            if (open != null) {
                container.applicationScope.launch {
                    open.closeAndWait()
                }
            }
        }
    }

    val pdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        closeReader()
        loading = true
        status = null
        scope.launch {
            val opened = NovaPdfStudyReader.open(
                context.applicationContext, uri
            )
            loading = false
            if (opened == null) {
                status = "PDF khul nahi payi. Doosri PDF " +
                    "try karo (password wali PDF nahi khulti)."
            } else {
                reader = opened
                pageIndex = 0
                status = "PDF khul gayi — ${opened.pageCount} " +
                    "page. Page badlo, phir Explain Page dabao."
            }
        }
    }

    // Render strictly on page turn; a newer turn cancels the
    // previous render and its bitmap is recycled, never shown.
    LaunchedEffect(reader, pageIndex) {
        val open = reader ?: return@LaunchedEffect
        loading = true
        val bitmap = open.renderDisplay(pageIndex)
        if (!isActive) {
            bitmap?.recycle()
            return@LaunchedEffect
        }
        loading = false
        if (bitmap == null) {
            status = "Ye page render nahi ho paya."
        } else {
            val previous = displayBitmap
            displayBitmap = bitmap
            if (previous !== bitmap) previous?.recycle()
        }
    }

    fun sendPage(action: PdfStudyLogic.PageAction) {
        val open = reader ?: return
        if (!hasKey) {
            status = "Pehle Gemini API key add karo, phir " +
                "page samjha sakta hun."
            return
        }
        if (sending) return
        sending = true
        status = "Page taiyaar kar raha hun..."
        val index = pageIndex
        scope.launch {
            try {
                if (!ensureLiveConnected(
                        container, studyMode = true
                    )
                ) {
                    status = "Connect nahi ho paya. Internet " +
                        "check karke dobara try karo."
                    return@launch
                }
                val prepared = open.preparePage(
                    index,
                    PdfStudyLogic.scriptForLanguage(
                        profileLanguage
                    )
                )
                if (prepared == null) {
                    status = "Ye page padh nahi paya. " +
                        "Doosra page try karo."
                    return@launch
                }
                val client = container.geminiLiveClient
                val prompt = PdfStudyLogic.promptFor(
                    action = action,
                    route = prepared.route,
                    pageIndex = index,
                    pageCount = open.pageCount,
                    redactedText = prepared.text
                )
                val sent = when (prepared.route) {
                    PdfStudyLogic.SendRoute.TEXT -> {
                        client.sendText(prompt)
                        true
                    }
                    PdfStudyLogic.SendRoute.VISION -> {
                        val jpeg = prepared.jpeg
                        jpeg != null &&
                            client.sendScreenImage(jpeg) &&
                            run {
                                client.sendText(prompt)
                                true
                            }
                    }
                }
                status = if (sent) {
                    when (action) {
                        PdfStudyLogic.PageAction.EXPLAIN ->
                            "Page bhej diya — Nova samjha " +
                                "raha hai, neeche chat dekho."
                        PdfStudyLogic.PageAction.FLASHCARDS ->
                            "Page bhej diya — Nova flashcards " +
                                "bana raha hai."
                    }
                } else {
                    "Page bhej nahi paya. Dobara try karo."
                }
            } finally {
                sending = false
            }
        }
    }

    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                "Study PDF — page tutor",
                color = palette.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Apni NCERT/textbook/notes PDF kholo. PDF " +
                    "phone me copy nahi hoti — sirf khula hua " +
                    "page RAM me padha jata hai, aur Explain/" +
                    "Flashcards par sirf wahi ek page Nova ko " +
                    "jata hai.",
                color = palette.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
            Spacer(Modifier.height(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = {
                        pdfLauncher.launch(
                            arrayOf("application/pdf")
                        )
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.onAccent
                    ),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        if (reader == null) {
                            "Study PDF kholo"
                        } else {
                            "Doosri PDF kholo"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
                if (reader != null) {
                    TextButton(onClick = { closeReader() }) {
                        Text(
                            "PDF band karo",
                            color = palette.textSecondary
                        )
                    }
                }
            }

            val open = reader
            if (open != null) {
                Spacer(Modifier.height(14.dp))
                val bitmap = displayBitmap
                if (bitmap != null && !bitmap.isRecycled) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "PDF page " +
                            "${pageIndex + 1}",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Text(
                        if (loading) {
                            "Page khul raha hai..."
                        } else {
                            "Page dikh nahi raha."
                        },
                        color = palette.textSecondary,
                        fontSize = 14.sp
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "Page ${pageIndex + 1} / ${open.pageCount}",
                    color = palette.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (open.pageCount > 1) {
                    Slider(
                        value = PdfStudyLogic.pageToSlider(
                            pageIndex, open.pageCount
                        ),
                        onValueChange = { value ->
                            pageIndex = PdfStudyLogic
                                .sliderToPage(
                                    value, open.pageCount
                                )
                        },
                        valueRange = 0f..PdfStudyLogic
                            .sliderMax(open.pageCount),
                        steps = (open.pageCount - 2)
                            .coerceAtLeast(0),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = {
                            pageIndex = PdfStudyLogic.prevPage(
                                pageIndex, open.pageCount
                            )
                        },
                        enabled = PdfStudyLogic.hasPrev(
                            pageIndex, open.pageCount
                        )
                    ) {
                        Text(
                            "← Pichla page",
                            color = palette.accent
                        )
                    }
                    TextButton(
                        onClick = {
                            pageIndex = PdfStudyLogic.nextPage(
                                pageIndex, open.pageCount
                            )
                        },
                        enabled = PdfStudyLogic.hasNext(
                            pageIndex, open.pageCount
                        )
                    ) {
                        Text(
                            "Agla page →",
                            color = palette.accent
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = {
                            sendPage(
                                PdfStudyLogic.PageAction.EXPLAIN
                            )
                        },
                        enabled = !sending,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Explain Page",
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Button(
                        onClick = {
                            sendPage(
                                PdfStudyLogic.PageAction.FLASHCARDS
                            )
                        },
                        enabled = !sending,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = palette.accent,
                            contentColor = palette.onAccent
                        ),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            "Make Flashcards",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            status?.let {
                Spacer(Modifier.height(10.dp))
                Text(
                    it,
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            }
            if (loading && reader == null) {
                Spacer(Modifier.height(10.dp))
                Text(
                    "PDF khul rahi hai...",
                    color = palette.textSecondary,
                    fontSize = 13.sp
                )
            }
            Spacer(Modifier.size(2.dp))
        }
    }
}
