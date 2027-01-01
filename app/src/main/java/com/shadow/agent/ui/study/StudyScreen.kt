package com.shadow.agent.ui.study

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.isActive
import com.shadow.agent.AppContainer
import com.shadow.agent.core.OnboardingLogic
import com.shadow.agent.live.ChatRole
import com.shadow.agent.live.ConnectionState
import com.shadow.agent.camera.CameraLensSheet
import com.shadow.agent.camera.CameraLogic
import com.shadow.agent.study.FlashcardLogic
import com.shadow.agent.study.FlashcardStore
import com.shadow.agent.study.StudyProfile
import com.shadow.agent.study.StudyProfileStore
import com.shadow.agent.ui.common.ShadowBackdrop
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Study Mode (v1.4.0): teacher persona over the existing Gemini Live
 * session, with the saved profile summary (or a first-time
 * conversational profile prompt). Profile can be edited/reset here
 * and from Settings.
 *
 * Wiring: entering calls GeminiLiveClient.reconnectWithMode(true,
 * profile) — it reconnects a live session with the teacher system
 * instruction, or stores the mode for the next connect while offline.
 * Exiting calls reconnectWithMode(false, profile) to restore normal
 * mode. Mic/text then connect through the usual container path.
 */
@Composable
fun StudyScreen(
    container: AppContainer,
    onExit: () -> Unit,
    onOpenApiKeySettings: () -> Unit = {},
    /**
     * Reports whether THIS Study visit turned DND on (true)
     * or found it already on under someone else's ownership
     * (false). MainActivity owns restoring on every exit
     * path, including Study -> Settings -> Back (v1.5.22).
     */
    onStudyDndOwnership: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val palette = LocalShadowPalette.current
    val client = container.geminiLiveClient
    val store = remember(context) {
        StudyProfileStore(context.applicationContext)
    }
    val connection by client.connectionState.collectAsState()
    val messages by client.messages.collectAsState()
    val error by client.errorMessage.collectAsState()
    val micActive by client.micActive.collectAsState()
    val speaking by container.audioEngine.isSpeaking.collectAsState()

    var profile by remember { mutableStateOf(store.load()) }
    var input by remember { mutableStateOf("") }
    // Offline push-to-talk STT state (v1.5.11).
    val sttListening by container.offlineStt.isListening
        .collectAsState()
    // Study notes exporter state (v1.5.11): RAM ring count.
    val notesCount by container.studyNotesBuffer.turnCount
        .collectAsState()
    var notesStatus by remember { mutableStateOf<String?>(null) }
    val thermalTier by container.thermalGuard.tier
        .collectAsState()
    var editOpen by remember { mutableStateOf(false) }
    var cameraOpen by remember { mutableStateOf(false) }
    var resetConfirmOpen by remember { mutableStateOf(false) }
    var hasKey by remember {
        mutableStateOf(container.apiKeyStore.hasApiKey())
    }
    val scrollState = rememberScrollState()

    // Enter Study Mode once per visit: switch (or store) the teacher
    // instruction on the client. Connecting stays on mic/text tap.
    LaunchedEffect(Unit) {
        client.reconnectWithMode(true, profile)
        // Study Focus DND (v1.5.9): only when the user opted in
        // AND policy access is already granted — entering Study
        // never pops a Settings screen unasked.
        val prefs = container.preferencesStore.preferences
            .let { flow ->
                kotlinx.coroutines.withTimeoutOrNull(500) {
                    flow.first()
                }
            }
        if (prefs?.studyDndOptIn == true &&
            com.shadow.agent.focus.StudyDndManager
                .hasPolicyAccess(context) &&
            // Left Study while prefs were loading: do not
            // turn DND on behind the user's back.
            isActive
        ) {
            val outcome = container.studyDndManager.enable()
            onStudyDndOwnership(
                com.shadow.agent.focus.StudyDndLogic
                    .visitOwnsDnd(outcome)
            )
        }
    }
    LaunchedEffect(editOpen) {
        while (true) {
            container.audioEngine.refreshSpeakingState()
            hasKey = container.apiKeyStore.hasApiKey()
            // The teacher can save/update the profile mid-session via
            // the save_study_profile tool; reflect that here.
            if (!editOpen) {
                val stored = store.load()
                if (stored != profile) profile = stored
            }
            delay(400)
        }
    }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) {
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }
    // Study notes (v1.5.11): record finished Q&A pairs from
    // this Study session into the RAM-only ring buffer (max
    // 50 turns). Partial/streaming bubbles are skipped until
    // final; each message id is recorded at most once.
    val recordedNoteIds = remember { mutableSetOf<String>() }
    LaunchedEffect(messages) {
        var pendingQuestion: String? = null
        var pendingId: String? = null
        for (message in messages) {
            if (message.partial ||
                message.id in recordedNoteIds
            ) continue
            when (message.role) {
                ChatRole.USER -> {
                    pendingQuestion = message.text
                    pendingId = message.id
                }
                ChatRole.SHADOW -> {
                    val question = pendingQuestion
                    if (question != null) {
                        val weak = profile?.weakAreas
                            ?.any { area ->
                                area.isNotBlank() && (
                                    question.contains(
                                        area, ignoreCase = true
                                    ) || message.text.contains(
                                        area, ignoreCase = true
                                    )
                                )
                            } == true
                        container.studyNotesBuffer.record(
                            question = question,
                            explanation = message.text,
                            topic = profile?.currentTopic
                                ?.takeIf { it.isNotBlank() },
                            weakTopic = weak
                        )
                        pendingId?.let {
                            recordedNoteIds.add(it)
                        }
                        recordedNoteIds.add(message.id)
                        pendingQuestion = null
                        pendingId = null
                    }
                }
            }
        }
    }

    // Offline STT (v1.5.11): transcript goes through the
    // same handleUserText path as typing (local commands
    // offline, honest reply otherwise).
    fun startOfflineStt() {
        container.offlineStt.start(
            onPartial = { partial -> input = partial },
            onFinal = { transcript ->
                input = ""
                container.handleUserText(transcript)
            },
            onError = { message ->
                input = ""
                client.appendLocalExchange(
                    "Offline voice", message
                )
                container.offlineTts.speak(
                    message, flush = true
                )
            },
            onReady = { input = "" }
        )
    }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (connection == ConnectionState.CONNECTED) {
                client.startMic()
            } else if (container.shouldUseOfflineStt(hasKey)) {
                startOfflineStt()
            }
        } else {
            client.reportMicPermissionDenied()
        }
    }

    fun micGranted() = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    fun toggleVoice() {
        if (sttListening) {
            container.offlineStt.cancel()
            input = ""
            return
        }
        if (container.shouldUseOfflineStt(hasKey)) {
            if (micGranted()) startOfflineStt()
            else micLauncher.launch(
                Manifest.permission.RECORD_AUDIO
            )
            return
        }
        if (OnboardingLogic.needsApiKeyPrompt(hasKey)) return
        when {
            micActive -> container.manualMicStop()
            connection == ConnectionState.CONNECTED -> {
                if (micGranted()) client.startMic()
                else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
            connection == ConnectionState.CONNECTING -> Unit
            else -> {
                container.connectLive()
                if (!micGranted()) {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }
    }

    fun sendInput() {
        val text = input.trim()
        if (text.isEmpty()) return
        // Typed camera request opens the lens sheet (v1.5.6 UI
        // action; the model itself cannot open the camera).
        if (CameraLogic.isCameraRequest(text)) {
            input = ""
            // Severe heat (v1.5.11): text/OCR-first, no camera.
            if (com.shadow.agent.core.ThermalLogic
                    .policyFor(thermalTier).textFirstStudy
            ) {
                notesStatus = "Phone garam hai — abhi " +
                    "camera band hai, sawal type karo ya " +
                    "PDF se padho."
            } else {
                cameraOpen = true
            }
            return
        }
        if (OnboardingLogic.needsApiKeyPrompt(hasKey)) return
        input = ""
        if (connection != ConnectionState.CONNECTED) {
            container.connectLive()
        }
        client.sendText(text)
    }

    // Study notes export (v1.5.11): Markdown formatted on
    // Dispatchers.Default only on tap, SafetyGate-redacted
    // inside StudyNotesLogic, written ONLY to the SAF
    // destination the user picks. Zero storage permission.
    val studyScope = androidx.compose.runtime
        .rememberCoroutineScope()
    fun notesMarkdown(): String {
        val dateLabel = java.text.SimpleDateFormat(
            "yyyy-MM-dd", java.util.Locale.US
        ).format(java.util.Date())
        val subjectTopic = listOfNotNull(
            profile?.subjects?.joinToString(", ")
                ?.takeIf { it.isNotBlank() },
            profile?.currentTopic?.takeIf { it.isNotBlank() }
        ).joinToString(" — ").takeIf { it.isNotBlank() }
        return com.shadow.agent.study.StudyNotesLogic
            .formatMarkdown(
                turns = container.studyNotesBuffer.turns(),
                dateLabel = dateLabel,
                subjectTopic = subjectTopic,
                weakTopics = profile?.weakAreas ?: emptyList()
            )
    }
    val notesExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/markdown")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        studyScope.launch {
            val markdown = withContext(Dispatchers.Default) {
                notesMarkdown()
            }
            val written = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver
                        .openOutputStream(uri)?.use { out ->
                            out.write(
                                markdown.toByteArray(
                                    Charsets.UTF_8
                                )
                            )
                        } != null
                }.getOrDefault(false)
            }
            notesStatus = if (written) {
                "Study notes export ho gaye (.md)."
            } else {
                "Notes export nahi ho paya — dobara try karo."
            }
        }
    }
    fun exportNotes() {
        if (notesCount == 0) {
            notesStatus = "Abhi notes khali hain — pehle " +
                "padhai karo, phir export karo."
            return
        }
        val dateLabel = java.text.SimpleDateFormat(
            "yyyy-MM-dd", java.util.Locale.US
        ).format(java.util.Date())
        notesExportLauncher.launch(
            com.shadow.agent.study.StudyNotesLogic
                .fileName(dateLabel)
        )
    }
    fun shareNotes() {
        if (notesCount == 0) {
            notesStatus = "Abhi notes khali hain — pehle " +
                "padhai karo, phir share karo."
            return
        }
        studyScope.launch {
            val markdown = withContext(Dispatchers.Default) {
                notesMarkdown()
            }
            val send = android.content.Intent(
                android.content.Intent.ACTION_SEND
            ).apply {
                type = "text/plain"
                putExtra(
                    android.content.Intent.EXTRA_SUBJECT,
                    "Nova Study Notes"
                )
                putExtra(
                    android.content.Intent.EXTRA_TEXT, markdown
                )
            }
            context.startActivity(
                android.content.Intent.createChooser(
                    send, "Study notes share karo"
                )
            )
        }
    }

    fun exitStudy() {
        // MainActivity's onExit restores normal mode AND the
        // prior DND filter (only when this visit owns it) —
        // one central exit path for the exit button, back,
        // rail, wake and Study -> Settings -> Back alike.
        onExit()
    }

    ShadowBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .shadow(6.dp, RoundedCornerShape(50))
                        .clip(RoundedCornerShape(50))
                        .background(palette.accent)
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.School,
                        contentDescription = null,
                        tint = palette.onAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        "  STUDY MODE",
                        color = palette.onAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                }
                Row(
                    modifier = Modifier
                        .shadow(6.dp, RoundedCornerShape(50))
                        .clip(RoundedCornerShape(50))
                        .background(palette.card)
                        .semantics {
                            contentDescription = "see_camera_frame"
                        }
                        .clickable {
                            if (com.shadow.agent.core
                                    .ThermalLogic
                                    .policyFor(thermalTier)
                                    .textFirstStudy
                            ) {
                                notesStatus = "Phone garam " +
                                    "hai — abhi camera band " +
                                    "hai, sawal type karo ya " +
                                    "PDF se padho."
                            } else {
                                cameraOpen = true
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.PhotoCamera,
                        contentDescription = null,
                        tint = palette.textPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        "  Camera lens",
                        color = palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Row(
                    modifier = Modifier
                        .shadow(6.dp, RoundedCornerShape(50))
                        .clip(RoundedCornerShape(50))
                        .background(palette.card)
                        .clickable { exitStudy() }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Exit Study Mode",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        "  Exit",
                        color = palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 22.dp)
            ) {
                Text(
                    "Padhai shuru karte hain",
                    color = palette.textPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    when {
                        speaking -> "Nova bol raha hai..."
                        micActive -> "Sun raha hun, bolo..."
                        connection == ConnectionState.CONNECTED ->
                            "Teacher AI ready hai. Mic dabao ya type karo."
                        else -> "Mic dabao, Nova teacher ban jayega."
                    },
                    color = palette.textSecondary,
                    fontSize = 14.sp
                )
                Spacer(Modifier.height(16.dp))

                SoftCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        val current = profile
                        if (current != null) {
                            Text(
                                "Tumhara study profile",
                                color = palette.textPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                studyProfileSummary(current),
                                color = palette.textSecondary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                        } else {
                            Text(
                                "Pehli baar Study Mode me ho?",
                                color = palette.textPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Nova tumse dost ki tarah ek-ek karke " +
                                    "poochhega: tum kis class me ho, " +
                                    "kaunse subjects padh rahe ho, abhi " +
                                    "kaunsa topic chal raha hai, kahan " +
                                    "dikkat aati hai, aur kis language " +
                                    "me samjhaun. Bas bolte jao — ya " +
                                    "neeche Edit se khud bhar do.",
                                color = palette.textSecondary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                        }
                        Spacer(Modifier.height(14.dp))
                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { editOpen = true },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.accent,
                                    contentColor = palette.onAccent
                                ),
                                shape = RoundedCornerShape(50)
                            ) {
                                Icon(
                                    Icons.Filled.Edit,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    "  Edit profile",
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (profile != null) {
                                TextButton(
                                    onClick = { resetConfirmOpen = true }
                                ) {
                                    Text(
                                        "Reset",
                                        color = palette.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }

                // Study Pomodoro (v1.5.12): zero-WakeLock
                // focus timer above flashcards/PDF.
                Spacer(Modifier.height(16.dp))
                PomodoroSection(
                    container = container,
                    palette = palette
                )

                Spacer(Modifier.height(16.dp))
                FlashcardsSection(
                    palette = palette,
                    ttsProvider = { container.offlineTts }
                )

                // Study PDF page tutor (v1.5.10): SAF-picked
                // PDF read RAM-only, one page at a time.
                Spacer(Modifier.height(16.dp))
                PdfStudySection(
                    container = container,
                    palette = palette,
                    hasKey = hasKey,
                    profileLanguage = profile?.language
                )

                // Study notes exporter (v1.5.11): RAM-only
                // session ring, export/share/clear on tap.
                Spacer(Modifier.height(16.dp))
                SoftCard(modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text(
                            "Study session notes",
                            color = palette.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Is session ke $notesCount sawal-" +
                                "jawab RAM me hain (max 50). " +
                                "Export karne par .md file " +
                                "banegi; OTP/API key jaise " +
                                "secrets pehle redact hote hain.",
                            color = palette.textSecondary,
                            fontSize = 13.sp,
                            lineHeight = 18.sp
                        )
                        Spacer(Modifier.height(12.dp))
                        Row(
                            horizontalArrangement =
                                Arrangement.spacedBy(10.dp),
                            verticalAlignment =
                                Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { exportNotes() },
                                colors = ButtonDefaults
                                    .buttonColors(
                                        containerColor =
                                            palette.accent,
                                        contentColor =
                                            palette.onAccent
                                    ),
                                shape = RoundedCornerShape(50)
                            ) {
                                Text(
                                    "Export Notes (.md)",
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp
                                )
                            }
                            TextButton(
                                onClick = { shareNotes() }
                            ) {
                                Text(
                                    "Share Notes",
                                    color = palette.accent,
                                    fontWeight =
                                        FontWeight.SemiBold
                                )
                            }
                            TextButton(
                                onClick = {
                                    // recordedNoteIds stays:
                                    // old bubbles must not
                                    // re-record after a clear.
                                    container.studyNotesBuffer
                                        .clear()
                                    notesStatus =
                                        "Session notes clear " +
                                            "ho gaye."
                                }
                            ) {
                                Text(
                                    "Clear Session",
                                    color = palette.textSecondary
                                )
                            }
                        }
                        notesStatus?.let { status ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                status,
                                color = palette.textSecondary,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                if (!hasKey) {
                    Spacer(Modifier.height(16.dp))
                    SoftCard(modifier = Modifier.fillMaxWidth()) {
                        Column {
                            Text(
                                "Pehle Gemini API key add karo, phir " +
                                    "Study Mode chalega.",
                                color = palette.textPrimary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            Text(
                                "Add API Key",
                                color = palette.accent,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 14.sp,
                                modifier = Modifier.clickable {
                                    onOpenApiKeySettings()
                                }
                            )
                        }
                    }
                }

                error?.let { err ->
                    Spacer(Modifier.height(16.dp))
                    SoftCard(modifier = Modifier.fillMaxWidth()) {
                        Column {
                            Text(
                                err,
                                color = palette.textPrimary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(
                                horizontalArrangement =
                                    Arrangement.spacedBy(16.dp)
                            ) {
                                Text(
                                    "Retry",
                                    color = palette.accent,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        client.clearError()
                                        container.connectLive()
                                        client.retry()
                                    }
                                )
                                Text(
                                    "Band karo",
                                    color = palette.textSecondary,
                                    fontSize = 14.sp,
                                    modifier = Modifier.clickable {
                                        client.clearError()
                                    }
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(18.dp))
                if (messages.isEmpty()) {
                    Text(
                        "Abhi koi padhai wali baat-cheet nahi hui. " +
                            "Mic dabao ya neeche type karo.",
                        color = palette.textSecondary,
                        fontSize = 14.sp
                    )
                } else {
                    messages.forEach { message ->
                        val isUser = message.role == ChatRole.USER
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp),
                            horizontalArrangement = if (isUser) {
                                Arrangement.End
                            } else {
                                Arrangement.Start
                            }
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.85f)
                                    .clip(
                                        RoundedCornerShape(
                                            topStart = 20.dp,
                                            topEnd = 20.dp,
                                            bottomStart = if (isUser) {
                                                20.dp
                                            } else {
                                                6.dp
                                            },
                                            bottomEnd = if (isUser) {
                                                6.dp
                                            } else {
                                                20.dp
                                            }
                                        )
                                    )
                                    .background(
                                        if (isUser) {
                                            palette.accent.copy(alpha = 0.16f)
                                        } else {
                                            palette.card
                                        }
                                    )
                                    .padding(
                                        horizontal = 16.dp,
                                        vertical = 12.dp
                                    )
                            ) {
                                Text(
                                    message.text +
                                        if (message.partial) " ..." else "",
                                    color = palette.textPrimary,
                                    fontSize = 15.sp,
                                    lineHeight = 21.sp
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = {
                        Text(
                            "Padhai ka sawal poocho...",
                            color = palette.textSecondary
                        )
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(50),
                    colors = studyFieldColors(palette),
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.size(10.dp))
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .shadow(10.dp, CircleShape)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                listOf(palette.accent, palette.accentDeep)
                            )
                        )
                        .clickable { toggleVoice() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        if (micActive || speaking) {
                            Icons.Filled.Stop
                        } else {
                            Icons.Filled.Mic
                        },
                        contentDescription = "Voice",
                        tint = palette.onAccent
                    )
                }
                Spacer(Modifier.size(10.dp))
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .shadow(10.dp, CircleShape)
                        .clip(CircleShape)
                        .background(palette.accent)
                        .clickable { sendInput() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.Send,
                        contentDescription = "Send",
                        tint = palette.onAccent
                    )
                }
            }
        }
    }

    if (editOpen) {
        StudyProfileEditDialog(
            initial = profile,
            onDismiss = { editOpen = false },
            onSave = { updated ->
                val saved = store.save(updated)
                profile = saved
                editOpen = false
                client.reconnectWithMode(true, saved)
            }
        )
    }
    if (resetConfirmOpen) {
        AlertDialog(
            onDismissRequest = { resetConfirmOpen = false },
            containerColor = palette.card,
            title = {
                Text(
                    "Study profile reset karein?",
                    color = palette.textPrimary
                )
            },
            text = {
                Text(
                    "Class, subjects, topic aur weak areas mit " +
                        "jayenge. Nova dobara poochh kar naya profile " +
                        "banayega.",
                    color = palette.textSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.reset()
                    profile = null
                    resetConfirmOpen = false
                    client.reconnectWithMode(true, null)
                }) {
                    Text("Reset", color = palette.accent)
                }
            },
            dismissButton = {
                TextButton(onClick = { resetConfirmOpen = false }) {
                    Text("Cancel", color = palette.textSecondary)
                }
            }
        )
    }

    if (cameraOpen) {
        CameraLensSheet(
            onDismiss = { cameraOpen = false },
            onCaptureJpeg = { jpeg ->
                if (connection != ConnectionState.CONNECTED) {
                    container.connectLive()
                    false
                } else {
                    val sent = client.sendScreenImage(jpeg)
                    if (sent) {
                        client.sendText(
                            "Camera photo dekho aur is sawal ko " +
                                "step by step solve karo."
                        )
                    }
                    sent
                }
            }
        )
    }
}

/**
 * Flashcards section (v1.5.6): due count, card list, flip/grade
 * SM-2 quiz, SAF JSON/CSV export. Zero background alarms — this
 * only reads/writes when the Study tab is open.
 */
@Composable
private fun FlashcardsSection(
    palette: ShadowPalette,
    ttsProvider: () -> com.shadow.agent.tts.NovaOfflineTtsEngine
) {
    val context = LocalContext.current
    val hapticView = LocalView.current
    val store = remember(context) {
        FlashcardStore(context.applicationContext)
    }
    var cards by remember { mutableStateOf(store.loadAll()) }
    var flippedId by remember { mutableStateOf<String?>(null) }
    var exportMessage by remember { mutableStateOf<String?>(null) }

    // Reflect cards saved by voice (save_study_flashcard) live.
    LaunchedEffect(Unit) {
        while (true) {
            delay(2_000L)
            val fresh = store.loadAll()
            if (fresh != cards) cards = fresh
        }
    }

    fun writeExport(uri: android.net.Uri?, content: String) {
        if (uri == null) return
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(content.toByteArray(Charsets.UTF_8))
            } != null
        }.getOrDefault(false)
        exportMessage = if (ok) {
            "Flashcards export ho gaye."
        } else {
            "Export nahi ho paya."
        }
    }
    val jsonLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> writeExport(uri, FlashcardLogic.exportJson(cards)) }
    val csvLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri -> writeExport(uri, FlashcardLogic.exportCsv(cards)) }

    val now = System.currentTimeMillis()
    val due = FlashcardLogic.dueCards(cards, now, limit = 50)
    val current = due.firstOrNull()

    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Text(
                "Flashcards — revision",
                color = palette.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                if (cards.isEmpty()) {
                    "Abhi koi flashcard nahi hai. Padhai ke baad " +
                        "bolo: iska flashcard banao — Nova save " +
                        "kar dega. Phir yahan ya bol kar revision " +
                        "quiz lo."
                } else {
                    "${cards.size} card(s), ${due.size} abhi due " +
                        "hain. Bol kar bhi quiz le sakte ho: " +
                        "\"5-minute revision quiz lo\"."
                },
                color = palette.textSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
            // Hands-Free Audio Quiz (v1.5.10): offline TTS over
            // due cards; UI lives in AudioQuizSection.kt.
            Spacer(Modifier.height(12.dp))
            AudioFlashcardQuiz(
                palette = palette,
                store = store,
                ttsProvider = ttsProvider,
                onCardsChanged = { cards = store.loadAll() }
            )
            if (current != null) {
                Spacer(Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.accent.copy(alpha = 0.12f))
                        .clickable {
                            flippedId = if (flippedId == current.id) {
                                null
                            } else {
                                current.id
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Column {
                        Text(
                            current.topic,
                            color = palette.textSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (flippedId == current.id) {
                                current.back
                            } else {
                                current.front
                            },
                            color = palette.textPrimary,
                            fontSize = 15.sp,
                            lineHeight = 21.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (flippedId == current.id) {
                                "Neeche grade do (0 = bilkul " +
                                    "nahi aaya, 5 = perfect)."
                            } else {
                                "Jawab yaad karo, phir card tap " +
                                    "karke flip karo."
                            },
                            color = palette.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
                if (flippedId == current.id) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        horizontalArrangement =
                            Arrangement.spacedBy(8.dp)
                    ) {
                        (0..5).forEach { grade ->
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(palette.accent)
                                    .clickable {
                                        com.shadow.agent.core
                                            .NovaHapticsController
                                            .flashcardGrade(
                                                hapticView, grade
                                            )
                                        store.grade(current.id, grade)
                                        flippedId = null
                                        cards = store.loadAll()
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    grade.toString(),
                                    color = palette.onAccent,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }
            }
            if (cards.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                cards.take(20).forEach { card ->
                    Text(
                        "• ${card.front} (${card.topic})" +
                            if (card.isDue(now)) {
                                " — due"
                            } else {
                                " — ${card.intervalDays} din baad"
                            },
                        color = palette.textSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = {
                        jsonLauncher.launch("nova-flashcards.json")
                    }) {
                        Text("Export JSON", color = palette.accent)
                    }
                    TextButton(onClick = {
                        csvLauncher.launch("nova-flashcards.csv")
                    }) {
                        Text("Export CSV", color = palette.accent)
                    }
                }
                exportMessage?.let {
                    Text(
                        it,
                        color = palette.textSecondary,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

/** One-line-per-field profile summary; blank fields are skipped. */
fun studyProfileSummary(profile: StudyProfile): String {
    val lines = mutableListOf<String>()
    if (profile.classOrLevel.isNotBlank()) {
        lines += "Class / Level: ${profile.classOrLevel}"
    }
    if (profile.subjects.isNotEmpty()) {
        lines += "Subjects: ${profile.subjects.joinToString(", ")}"
    }
    if (profile.currentTopic.isNotBlank()) {
        lines += "Current topic: ${profile.currentTopic}"
    }
    if (profile.weakAreas.isNotEmpty()) {
        lines += "Weak areas: ${profile.weakAreas.joinToString(", ")}"
    }
    if (profile.language.isNotBlank()) {
        lines += "Language: ${profile.language}"
    }
    return if (lines.isEmpty()) {
        "Profile khali hai — Edit karke bharo."
    } else {
        lines.joinToString("\n")
    }
}

/**
 * Simple field editor for the study profile. Shared by Study Mode and
 * Settings so both edit the same [StudyProfile] shape.
 */
@Composable
fun StudyProfileEditDialog(
    initial: StudyProfile?,
    onDismiss: () -> Unit,
    onSave: (StudyProfile) -> Unit
) {
    val palette = LocalShadowPalette.current
    var classOrLevel by remember(initial) {
        mutableStateOf(initial?.classOrLevel.orEmpty())
    }
    var subjects by remember(initial) {
        mutableStateOf(initial?.subjects?.joinToString(", ").orEmpty())
    }
    var currentTopic by remember(initial) {
        mutableStateOf(initial?.currentTopic.orEmpty())
    }
    var weakAreas by remember(initial) {
        mutableStateOf(initial?.weakAreas?.joinToString(", ").orEmpty())
    }
    var language by remember(initial) {
        mutableStateOf(initial?.language.orEmpty())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        title = {
            Text("Study profile", color = palette.textPrimary)
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ProfileField(
                    label = "Class / Level",
                    value = classOrLevel,
                    onValueChange = { classOrLevel = it },
                    palette = palette
                )
                ProfileField(
                    label = "Subjects (comma se alag)",
                    value = subjects,
                    onValueChange = { subjects = it },
                    palette = palette
                )
                ProfileField(
                    label = "Current topic",
                    value = currentTopic,
                    onValueChange = { currentTopic = it },
                    palette = palette
                )
                ProfileField(
                    label = "Weak areas (comma se alag)",
                    value = weakAreas,
                    onValueChange = { weakAreas = it },
                    palette = palette
                )
                ProfileField(
                    label = "Language (Hinglish / Hindi / English)",
                    value = language,
                    onValueChange = { language = it },
                    palette = palette
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        StudyProfile(
                            classOrLevel = classOrLevel.trim(),
                            subjects = StudyProfile.splitList(subjects),
                            currentTopic = currentTopic.trim(),
                            weakAreas = StudyProfile.splitList(weakAreas),
                            language = language.trim()
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                ),
                shape = RoundedCornerShape(50)
            ) {
                Text("Save", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = palette.textSecondary)
            }
        }
    )
}

@Composable
private fun ProfileField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    palette: ShadowPalette
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
        colors = studyFieldColors(palette),
        modifier = Modifier.fillMaxWidth()
    )
}

@Composable
private fun studyFieldColors(palette: ShadowPalette) =
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.textPrimary,
        unfocusedTextColor = palette.textPrimary,
        focusedBorderColor = palette.accent,
        unfocusedBorderColor = palette.surfaceRaised,
        focusedLabelColor = palette.accent,
        unfocusedLabelColor = palette.textSecondary,
        focusedContainerColor = palette.input,
        unfocusedContainerColor = palette.input,
        cursorColor = palette.accent
    )
