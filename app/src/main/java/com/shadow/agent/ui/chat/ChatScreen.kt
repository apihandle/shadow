package com.shadow.agent.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowPalette
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Chat tab (v1.5.21 UI cleanup): no mic icon in the composer
 * (and no centre Mic FAB on this tab); one "+" attach button
 * opening a Photo/Gallery, PDF/Document, Audio menu; wide
 * expandable rounded input + Send. Sent photos show as a
 * RAM-only thumbnail chip in the turn, never placeholder
 * attachment text. Streaming Gemini replies (streamGenerateContent SSE),
 * markdown + code-block rendering with copy, save-to-Brain,
 * and temp-cache cleanup after every request. Picked files are
 * copied into cacheDir/chat_tmp only for the request and are
 * deleted in finally; stale copies are cleared on entry.
 */
internal data class ChatTurnUi(
    val id: String = UUID.randomUUID().toString(),
    val fromUser: Boolean,
    val text: String,
    /** Non-photo attachment names; photos show as thumbnails. */
    val attachmentNames: List<String> = emptyList(),
    /** RAM-only photo thumbnails, owned by this turn. */
    val thumbnails: List<Bitmap> = emptyList(),
    val isError: Boolean = false
)

internal data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val mimeType: String?,
    val kind: ChatLogic.AttachmentKind,
    val sizeBytes: Long,
    val file: File,
    val thumbnail: Bitmap?
)

/**
 * Hoisted Chat-tab state (v1.5.22): owned by the root
 * (MainActivity), NOT by the Chat composition, so switching
 * tabs (or visiting Settings) no longer destroys the
 * conversation, draft, attachments or an in-flight send.
 * Attachments/thumbnails stay RAM/cache-only exactly as
 * before — nothing here is persisted; process death still
 * clears the chat and stale cache files are cleaned on the
 * next entry. The [scope] outlives tab switches so a send
 * started on Chat finishes while the user is on Brain/Home.
 */
internal class ChatTabState {
    val turnsState = mutableStateOf<List<ChatTurnUi>>(emptyList())
    val inputState = mutableStateOf("")
    val attachmentsState =
        mutableStateOf<List<ChatAttachment>>(emptyList())
    val sendingState = mutableStateOf(false)
    val statusState = mutableStateOf<String?>(null)
    val savedIdsState = mutableStateOf<Set<String>>(emptySet())
    val attachMenuOpenState = mutableStateOf(false)
    /** Persona partition the loaded turns belong to. */
    val loadedModeState =
        mutableStateOf<com.shadow.agent.persona
            .NovaPersonaMode?>(null)
    /** Biometric unlock for protected GF chat (per entry). */
    val gfUnlockedState = mutableStateOf(false)

    /**
     * Survives tab switches; cancelled only with the root.
     * Lazy so constructing state never touches Dispatchers.Main
     * (unit tests, previews).
     */
    private var scopeRef: CoroutineScope? = null
    val scope: CoroutineScope
        get() = synchronized(this) {
            scopeRef ?: CoroutineScope(
                SupervisorJob() + Dispatchers.Main.immediate
            ).also { scopeRef = it }
        }

    /** Serialises attachment adds (hard 20 MB cap, v1.5.22). */
    val addMutex = Mutex()

    /** Guards [inFlightIds]/[inFlightBytes] across threads. */
    val lock = Any()
    val inFlightIds = mutableSetOf<String>()
    val inFlightPaths = mutableSetOf<String>()
    var inFlightBytes: Long = 0L

    /** Stale-cache cleanup runs once per process, not per entry. */
    val staleCleaned = AtomicBoolean(false)

    fun cancel() {
        synchronized(this) { scopeRef }?.cancel()
    }
}

@Composable
internal fun ChatScreen(
    container: AppContainer,
    onOpenSettings: () -> Unit = {},
    state: ChatTabState = remember { ChatTabState() }
) {
    val context = LocalContext.current
    val palette = LocalShadowPalette.current
    // Holder scope, not rememberCoroutineScope: work must
    // survive leaving the Chat tab.
    val scope = state.scope
    var turns by state.turnsState
    var input by state.inputState
    var attachments by state.attachmentsState
    var sending by state.sendingState
    var status by state.statusState
    var savedIds by state.savedIdsState
    // One shared Brain instance (same cache as Live/Brain tab).
    val brainRepository = container.novaBrainRepository
    // Brain auto-learner (v1.5.26): every completed user turn
    // in BOTH modes is extracted (flash-lite) and persisted.
    // Before, Chat only learned in GF mode, so Normal chat
    // left the Brain tab empty.
    val brainAutoLearner = remember(brainRepository) {
        com.shadow.agent.brain.BrainAutoLearner(
            repository = brainRepository,
            apiKeyProvider = {
                container.apiKeyStore.apiKey().orEmpty()
            }
        )
    }
    val persona by container.personaSettings.collectAsState()
    val personaMode = persona.mode
    // Separate chat threads (v1.5.23): turns are loaded
    // from the Room partition of the ACTIVE mode only;
    // switching mode swaps the whole thread, draft and
    // attachments never cross over.
    LaunchedEffect(personaMode) {
        if (state.loadedModeState.value == personaMode) {
            return@LaunchedEffect
        }
        val firstLoad = state.loadedModeState.value == null
        state.loadedModeState.value = personaMode
        if (!personaMode.isGf) {
            state.gfUnlockedState.value = false
        }
        if (!firstLoad) {
            attachments.forEach {
                it.file.delete()
                it.thumbnail?.recycle()
            }
            attachments = emptyList()
            input = ""
            savedIds = emptySet()
        }
        val history = runCatching {
            container.personaChatRepository
                .chatHistory(personaMode)
        }.getOrDefault(emptyList())
        // Only replace when still on the same mode and not
        // mid-send in it.
        if (state.loadedModeState.value == personaMode &&
            !sending
        ) {
            turns = history.map { turn ->
                ChatTurnUi(
                    id = "persona-${turn.id}",
                    fromUser = turn.fromUser,
                    text = turn.text
                )
            }
        }
    }
    val listState = rememberLazyListState()

    LaunchedEffect(turns.size, turns.lastOrNull()?.text?.length) {
        if (turns.isNotEmpty()) {
            listState.animateScrollToItem(turns.size - 1)
        }
    }

    // Stale temp copies from a killed process never linger.
    // Once per process only, and never files this state still
    // owns — re-entering Chat must not delete live attachments
    // (the old per-entry sweep did exactly that).
    LaunchedEffect(Unit) {
        if (state.staleCleaned.compareAndSet(false, true)) {
            val owned = synchronized(state.lock) {
                (attachments.map { it.file.absolutePath } +
                    state.inFlightPaths).toSet()
            }
            withContext(Dispatchers.IO) {
                chatTmpDir(context).listFiles()?.forEach { file ->
                    if (file.absolutePath !in owned) {
                        file.delete()
                    }
                }
            }
        }
    }
    // No DisposableEffect cleanup here any more: leaving the
    // tab keeps turns/attachments alive in the hoisted state.
    // Files are deleted when an attachment is removed or its
    // send finishes; thumbnails live with their turn.

    fun addAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            // Serialised (v1.5.22): concurrent adds used to each
            // snapshot the same total and together blow past
            // the 20 MB cap, and the later commit resurrected
            // files the user had removed. One batch at a time,
            // totals read inside the lock, copy itself capped
            // at the remaining budget.
            state.addMutex.withLock {
                for (uri in uris) {
                    val remaining = synchronized(state.lock) {
                        ChatLogic.remainingAttachmentBytes(
                            existingTotalBytes =
                                attachments.sumOf { it.sizeBytes },
                            inFlightBytes = state.inFlightBytes
                        )
                    }
                    if (remaining <= 0L) {
                        status = "Saari files milakar 20 MB se " +
                            "zyada ho gayi."
                        break
                    }
                    val result = withContext(Dispatchers.IO) {
                        copyToChatCache(
                            context, uri,
                            maxBytes = minOf(
                                ChatLogic.MAX_ATTACHMENT_BYTES,
                                remaining
                            )
                        )
                    }
                    when (result) {
                        is CopyResult.Ok -> {
                            val fits = synchronized(state.lock) {
                                ChatLogic.fitsAttachmentBudget(
                                    sizeBytes =
                                        result.attachment.sizeBytes,
                                    existingTotalBytes =
                                        attachments.sumOf {
                                            it.sizeBytes
                                        },
                                    inFlightBytes =
                                        state.inFlightBytes
                                )
                            }
                            if (!fits) {
                                result.attachment.file.delete()
                                result.attachment.thumbnail
                                    ?.recycle()
                                status = "Saari files milakar " +
                                    "20 MB se zyada ho gayi."
                            } else {
                                attachments =
                                    attachments + result.attachment
                                status = null
                            }
                        }
                        is CopyResult.Failed ->
                            status = result.message
                    }
                }
            }
        }
    }

    val photoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> if (uri != null) addAttachments(listOf(uri)) }

    val documentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> addAttachments(uris) }

    val audioLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> addAttachments(uris) }

    fun send() {
        val text = input.trim()
        if (sending || (text.isEmpty() && attachments.isEmpty())) return
        // Persona switch by text (v1.5.27): deterministic
        // intercept BEFORE the chat LLM, both ways; the
        // thread swap follows personaModeFlow/settings.
        val switchTo = com.shadow.agent.persona.PersonaLogic
            .detectSwitch(text)
        if (switchTo != null && switchTo != personaMode &&
            attachments.isEmpty()
        ) {
            input = ""
            scope.launch {
                container.switchPersonaMode(switchTo, text)
            }
            return
        }
        val apiKey = container.apiKeyStore.apiKey().orEmpty()
        if (apiKey.isBlank()) {
            status = "Pehle Gemini API key add karo."
            onOpenSettings()
            return
        }
        // Claim the attachments atomically (v1.5.22): they
        // leave the editable list NOW, so the chip X can no
        // longer delete/recycle a file mid-send (which broke
        // the request and the sent thumbnail). Their bytes
        // still count against the 20 MB budget while in flight.
        val sentAttachments = synchronized(state.lock) {
            val claimed = attachments
            attachments = emptyList()
            state.inFlightIds.addAll(claimed.map { it.id })
            state.inFlightPaths.addAll(
                claimed.map { it.file.absolutePath }
            )
            state.inFlightBytes += claimed.sumOf { it.sizeBytes }
            claimed
        }
        val history = turns.filter { !it.isError }.map {
            ChatLogic.Turn(
                it.fromUser,
                it.text.ifBlank { "Attachment bheja tha." }
            )
        }
        val userTurn = ChatTurnUi(
            fromUser = true,
            text = text,
            attachmentNames = sentAttachments
                .filter {
                    it.kind != ChatLogic.AttachmentKind.IMAGE
                }
                .map { it.name },
            thumbnails = sentAttachments.mapNotNull {
                it.thumbnail
            }
        )
        val assistantId = UUID.randomUUID().toString()
        turns = turns + userTurn + ChatTurnUi(
            id = assistantId, fromUser = false, text = ""
        )
        input = ""
        sending = true
        status = null
        scope.launch {
            try {
                val parts = withContext(Dispatchers.IO) {
                    buildParts(text, sentAttachments)
                }
                // Persisted Chat model (migrated on read in
                // PreferencesStore); no layout change.
                val chatModel = container.preferencesStore
                    .preferences.first().chatModel
                // Partitioned history (v1.5.23): user turn
                // saved under the active mode only.
                runCatching {
                    container.personaChatRepository.appendChat(
                        personaMode, fromUser = true,
                        text = text.ifBlank {
                            "Attachment bheja tha."
                        }
                    )
                }
                // GF prompt + GF-scoped Brain context in GF
                // mode; Normal gets its own scoped context.
                val brainContext = runCatching {
                    brainRepository.refreshContext(
                        text, personaMode
                    )
                }.getOrDefault("")
                val systemInstruction = if (personaMode.isGf) {
                    com.shadow.agent.persona
                        .GfPersonaPromptBuilder
                        .build(persona) +
                        if (brainContext.isBlank()) ""
                        else "\n\n" + brainContext
                } else {
                    brainContext
                }
                when (val result = GeminiChatClient.stream(
                    apiKey = apiKey,
                    history = history,
                    parts = parts,
                    model = chatModel,
                    systemInstruction = systemInstruction,
                    onDelta = { delta ->
                        scope.launch(Dispatchers.Main) {
                            turns = turns.map { turn ->
                                if (turn.id == assistantId) {
                                    turn.copy(text = turn.text + delta)
                                } else {
                                    turn
                                }
                            }
                        }
                    }
                )) {
                    is GeminiChatClient.Result.Ok -> {
                        turns = turns.map { turn ->
                            if (turn.id == assistantId) {
                                turn.copy(text = result.fullText)
                            } else {
                                turn
                            }
                        }
                        runCatching {
                            container.personaChatRepository
                                .appendChat(
                                    personaMode,
                                    fromUser = false,
                                    text = result.fullText
                                )
                        }
                    }
                    is GeminiChatClient.Result.Failed -> {
                        turns = turns.map { turn ->
                            if (turn.id == assistantId) {
                                turn.copy(
                                    text = result.message,
                                    isError = true
                                )
                            } else {
                                turn
                            }
                        }
                    }
                }
                // Brain auto-learn (v1.5.26): the completed
                // user turn learns in BOTH modes (GF honours
                // its auto-remember toggle), even when the
                // reply failed — the user's fact was still
                // stated. Explicit "yaad rakhna / remember"
                // shows the saved toast/chip.
                if (text.isNotBlank() &&
                    (!personaMode.isGf || persona.autoRemember)
                ) {
                    scope.launch {
                        val learned = runCatching {
                            brainAutoLearner.learn(
                                listOf(text), personaMode
                            )
                        }.onFailure { error ->
                            android.util.Log.w(
                                com.shadow.agent.brain
                                    .BrainAutoLearner.TAG,
                                "chat auto-learn failed",
                                error
                            )
                        }.getOrNull()
                        if (learned != null &&
                            learned.explicitRemember
                        ) {
                            if (learned.written > 0) {
                                status = com.shadow.agent.brain
                                    .BrainLogic
                                    .EXPLICIT_SAVED_MESSAGE
                                Toast.makeText(
                                    context,
                                    com.shadow.agent.brain
                                        .BrainLogic
                                        .EXPLICIT_SAVED_MESSAGE,
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                status = "Brain me save nahi " +
                                    "hua (secret jaisa laga " +
                                    "ya khaali tha)."
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                turns = turns.map { turn ->
                    if (turn.id == assistantId) {
                        turn.copy(
                            text = "Bhejna fail hua: " +
                                (t.message
                                    ?: t.javaClass.simpleName),
                            isError = true
                        )
                    } else {
                        turn
                    }
                }
            } finally {
                // Temp cache cleanup after the request, always.
                // Photo thumbnails belong to the sent turn
                // (RAM chip) and are not recycled here.
                withContext(Dispatchers.IO) {
                    sentAttachments.forEach { it.file.delete() }
                }
                synchronized(state.lock) {
                    state.inFlightIds.removeAll(
                        sentAttachments.map { it.id }.toSet()
                    )
                    state.inFlightPaths.removeAll(
                        sentAttachments
                            .map { it.file.absolutePath }.toSet()
                    )
                    state.inFlightBytes = (
                        state.inFlightBytes -
                            sentAttachments.sumOf { it.sizeBytes }
                        ).coerceAtLeast(0L)
                }
                sending = false
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "Chat",
                color = palette.textPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
            // Persona pill (v1.5.26): GF only. Normal mode
            // shows no pill at all (also covers a blank
            // pillLabel for Normal).
            val pillLabel = com.shadow.agent.persona
                .PersonaLogic.pillLabel(personaMode, persona)
            if (personaMode.isGf && pillLabel.isNotBlank()) {
                Spacer(Modifier.size(10.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(
                            com.shadow.agent.ui.settings
                                .GfAccent.copy(alpha = 0.18f)
                        )
                        .padding(
                            horizontal = 10.dp, vertical = 5.dp
                        )
                ) {
                    Text(
                        pillLabel,
                        color = com.shadow.agent.ui.settings
                            .GfAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))

        // Biometric protect GF chat (v1.5.23).
        if (personaMode.isGf &&
            persona.biometricProtectGfChat &&
            !state.gfUnlockedState.value
        ) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment =
                        Alignment.CenterHorizontally
                ) {
                    Text(
                        "GF chat protected hai.",
                        color = palette.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Kholne ke liye biometric confirm karo.",
                        color = palette.textSecondary,
                        fontSize = 14.sp
                    )
                    Spacer(Modifier.height(16.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                com.shadow.agent.ui.settings
                                    .GfAccent
                            )
                            .clickable {
                                scope.launch {
                                    val ok = com.shadow.agent
                                        .security.BiometricGate
                                        .authenticate(
                                            context,
                                            "GF chat kholo"
                                        )
                                    if (ok) {
                                        state.gfUnlockedState
                                            .value = true
                                    } else {
                                        status = "Biometric " +
                                            "confirm nahi hua."
                                    }
                                }
                            }
                            .padding(
                                horizontal = 22.dp,
                                vertical = 13.dp
                            )
                    ) {
                        Text(
                            "Unlock karo",
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    status?.let { message ->
                        Spacer(Modifier.height(10.dp))
                        Text(
                            message,
                            color = palette.accent,
                            fontSize = 13.sp
                        )
                    }
                }
            }
            return@Column
        }

        if (turns.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "Nova se kuch bhi poocho — photo, PDF, " +
                        "document ya audio bhi bhej sakte ho.",
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
            }
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) {
                items(turns, key = { it.id }) { turn ->
                    ChatTurnBubble(
                        palette = palette,
                        turn = turn,
                        streaming = sending &&
                            turn.id == turns.lastOrNull()?.id &&
                            !turn.fromUser,
                        saved = turn.id in savedIds,
                        onCopy = {
                            copyToClipboard(context, turn.text)
                            status = "Copy ho gaya."
                        },
                        onSaveToBrain = {
                            scope.launch {
                                runCatching {
                                    brainRepository.upsert(
                                        category = "OBSERVATION",
                                        text = turn.text,
                                        pinned = false,
                                        id = 0L,
                                        personaScope =
                                            com.shadow.agent
                                                .persona
                                                .PersonaScope
                                                .forMode(
                                                    personaMode
                                                )
                                    )
                                }.onSuccess { id ->
                                    if (id <= 0L) {
                                        status = "Brain me save " +
                                            "refuse ho gaya (secret " +
                                            "jaisa laga ya store full)."
                                    } else {
                                        savedIds = savedIds + turn.id
                                        status =
                                            "Brain me save ho gaya."
                                    }
                                }.onFailure {
                                    status = "Brain me save nahi " +
                                        "hua: " + (it.message
                                        ?: it.javaClass.simpleName)
                                }
                            }
                        }
                    )
                }
            }
        }

        status?.let { message ->
            Spacer(Modifier.height(8.dp))
            Text(message, color = palette.accent, fontSize = 13.sp)
        }

        if (attachments.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                attachments.forEach { attachment ->
                    AttachmentChip(
                        palette = palette,
                        attachment = attachment,
                        onRemove = {
                            val removed = synchronized(state.lock) {
                                if (attachment.id in
                                    state.inFlightIds
                                ) {
                                    false
                                } else {
                                    attachments =
                                        attachments.filterNot {
                                            it.id == attachment.id
                                        }
                                    true
                                }
                            }
                            if (removed) {
                                attachment.file.delete()
                                attachment.thumbnail?.recycle()
                            }
                        }
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Single "+" attach button + menu (v1.5.21):
            // Photo/Gallery, PDF/Document, Audio. No mic icon.
            var attachMenuOpen by state.attachMenuOpenState
            Box {
                ChatIconButton(
                    palette, Icons.Filled.Add, "Attach"
                ) {
                    attachMenuOpen = true
                }
                DropdownMenu(
                    expanded = attachMenuOpen,
                    onDismissRequest = {
                        attachMenuOpen = false
                    }
                ) {
                    DropdownMenuItem(
                        text = { Text("Photo/Gallery") },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.Image,
                                contentDescription = null
                            )
                        },
                        onClick = {
                            attachMenuOpen = false
                            photoLauncher.launch(
                                PickVisualMediaRequest(
                                    ActivityResultContracts
                                        .PickVisualMedia
                                        .ImageOnly
                                )
                            )
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("PDF/Document") },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.PictureAsPdf,
                                contentDescription = null
                            )
                        },
                        onClick = {
                            attachMenuOpen = false
                            documentLauncher.launch(
                                arrayOf(
                                    "application/pdf",
                                    "text/plain",
                                    "text/csv",
                                    "text/comma-separated-values",
                                    "application/vnd.openxml" +
                                        "formats-officedocument" +
                                        ".wordprocessingml" +
                                        ".document"
                                )
                            )
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Audio") },
                        leadingIcon = {
                            Icon(
                                Icons.Filled.AudioFile,
                                contentDescription = null
                            )
                        },
                        onClick = {
                            attachMenuOpen = false
                            audioLauncher.launch(
                                arrayOf("audio/*")
                            )
                        }
                    )
                }
            }
            // Wide expandable rounded input.
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                placeholder = {
                    Text(
                        "Message likho...",
                        color = palette.textSecondary
                    )
                },
                shape = RoundedCornerShape(24.dp),
                maxLines = 5,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = palette.textPrimary,
                    unfocusedTextColor = palette.textPrimary,
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = palette.input,
                    unfocusedContainerColor = palette.input,
                    cursorColor = palette.accent
                ),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 52.dp)
            )
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(
                        if (sending) palette.surfaceRaised
                        else palette.accent
                    )
                    .clickable(enabled = !sending) { send() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Filled.Send,
                    contentDescription = "Send",
                    tint = palette.onAccent
                )
            }
        }
        if (sending) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Nova jawab likh raha hai...",
                color = palette.textSecondary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun ChatIconButton(
    palette: ShadowPalette,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(palette.surfaceRaised)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = palette.textPrimary,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun AttachmentChip(
    palette: ShadowPalette,
    attachment: ChatAttachment,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(palette.surfaceRaised)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val thumb = attachment.thumbnail
        if (thumb != null && !thumb.isRecycled) {
            Image(
                bitmap = thumb.asImageBitmap(),
                contentDescription = attachment.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
            )
        } else {
            Icon(
                when (attachment.kind) {
                    ChatLogic.AttachmentKind.PDF ->
                        Icons.Filled.PictureAsPdf
                    ChatLogic.AttachmentKind.AUDIO ->
                        Icons.Filled.AudioFile
                    ChatLogic.AttachmentKind.IMAGE ->
                        Icons.Filled.Image
                    else -> Icons.Filled.Description
                },
                contentDescription = attachment.name,
                tint = palette.accent,
                modifier = Modifier.size(28.dp)
            )
        }
        Column(modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(
                attachment.name,
                color = palette.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${attachment.kind.name} · " +
                    ChatLogic.formatSize(attachment.sizeBytes),
                color = palette.textSecondary,
                fontSize = 11.sp
            )
        }
        Icon(
            Icons.Filled.Close,
            contentDescription = "Remove ${attachment.name}",
            tint = palette.textSecondary,
            modifier = Modifier
                .size(20.dp)
                .clickable { onRemove() }
        )
    }
}

@Composable
private fun ChatTurnBubble(
    palette: ShadowPalette,
    turn: ChatTurnUi,
    streaming: Boolean,
    saved: Boolean,
    onCopy: () -> Unit,
    onSaveToBrain: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (turn.fromUser) {
            Arrangement.End
        } else {
            Arrangement.Start
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .clip(
                    RoundedCornerShape(
                        topStart = 20.dp, topEnd = 20.dp,
                        bottomStart = if (turn.fromUser) 20.dp else 6.dp,
                        bottomEnd = if (turn.fromUser) 6.dp else 20.dp
                    )
                )
                .background(
                    if (turn.fromUser) {
                        palette.accent.copy(alpha = 0.16f)
                    } else {
                        palette.surfaceRaised
                    }
                )
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            if (turn.thumbnails.isNotEmpty()) {
                Row(
                    horizontalArrangement =
                        Arrangement.spacedBy(8.dp),
                    modifier = Modifier.horizontalScroll(
                        rememberScrollState()
                    )
                ) {
                    turn.thumbnails.forEach { thumb ->
                        if (!thumb.isRecycled) {
                            Image(
                                bitmap = thumb.asImageBitmap(),
                                contentDescription =
                                    "Bheji gayi photo",
                                contentScale =
                                    ContentScale.Crop,
                                modifier = Modifier
                                    .width(96.dp)
                                    .height(96.dp)
                                    .clip(
                                        RoundedCornerShape(14.dp)
                                    )
                            )
                        }
                    }
                }
                Spacer(Modifier.height(6.dp))
            }
            if (turn.attachmentNames.isNotEmpty()) {
                Text(
                    turn.attachmentNames.joinToString(", "),
                    color = palette.textSecondary,
                    fontSize = 12.sp
                )
                Spacer(Modifier.height(6.dp))
            }
            if (turn.text.isEmpty() && streaming) {
                Text(
                    "Soch raha hun...",
                    color = palette.textSecondary,
                    fontSize = 14.sp
                )
            } else if (turn.text.isBlank()) {
                // Photo/attachment-only turn: the thumbnail
                // chip above is the message; no placeholder
                // text is shown.
            } else if (turn.fromUser || turn.isError) {
                Text(
                    turn.text,
                    color = if (turn.isError) palette.safetyError
                    else palette.textPrimary,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
            } else {
                MarkdownText(palette, turn.text)
            }
            if (turn.text.isNotBlank() && !turn.isError) {
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { onCopy() }
                    ) {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = "Copy",
                            tint = palette.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            " Copy",
                            color = palette.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(
                            enabled = !saved
                        ) { onSaveToBrain() }
                    ) {
                        Icon(
                            Icons.Filled.BookmarkAdd,
                            contentDescription = "Save to Brain",
                            tint = if (saved) palette.accent
                            else palette.textSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            if (saved) " Brain me saved"
                            else " Brain me save",
                            color = if (saved) palette.accent
                            else palette.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MarkdownText(palette: ShadowPalette, markdown: String) {
    val context = LocalContext.current
    val blocks = remember(markdown) {
        ChatLogic.parseMarkdown(markdown)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        blocks.forEach { block ->
            when (block) {
                is ChatLogic.MarkdownBlock.Code -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF141416))
                        .padding(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement =
                            Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            block.language.ifBlank { "code" },
                            color = Color(0xFF8E8E93),
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Row(
                            verticalAlignment =
                                Alignment.CenterVertically,
                            modifier = Modifier.clickable {
                                copyToClipboard(context, block.code)
                            }
                        ) {
                            Icon(
                                Icons.Filled.ContentCopy,
                                contentDescription = "Copy code",
                                tint = Color(0xFFFAFAFA),
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                " Copy",
                                color = Color(0xFFFAFAFA),
                                fontSize = 11.sp
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        block.code,
                        color = Color(0xFFFAFAFA),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.horizontalScroll(
                            rememberScrollState()
                        )
                    )
                }
                is ChatLogic.MarkdownBlock.Heading -> Text(
                    inlineMarkdown(block.text),
                    color = palette.textPrimary,
                    fontSize = when (block.level) {
                        1 -> 19.sp
                        2 -> 17.sp
                        else -> 15.sp
                    },
                    fontWeight = FontWeight.Bold,
                    lineHeight = 23.sp
                )
                is ChatLogic.MarkdownBlock.Bullet -> Row {
                    Text(
                        if (block.ordered) "•  " else "•  ",
                        color = palette.accent,
                        fontSize = 15.sp
                    )
                    Text(
                        inlineMarkdown(block.text),
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        lineHeight = 21.sp
                    )
                }
                is ChatLogic.MarkdownBlock.Paragraph -> Text(
                    inlineMarkdown(block.text),
                    color = palette.textPrimary,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
            }
        }
    }
}

/** **bold** and `code` inline spans; everything else plain. */
private fun inlineMarkdown(text: String): AnnotatedString =
    buildAnnotatedString {
        var rest = text
        while (rest.isNotEmpty()) {
            val boldStart = rest.indexOf("**")
            val codeStart = rest.indexOf('`')
            val next = listOf(boldStart, codeStart)
                .filter { it >= 0 }.minOrNull()
            if (next == null) {
                append(rest)
                break
            }
            append(rest.substring(0, next))
            if (next == boldStart) {
                val end = rest.indexOf("**", next + 2)
                if (end < 0) {
                    append(rest.substring(next))
                    break
                }
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(rest.substring(next + 2, end))
                }
                rest = rest.substring(end + 2)
            } else {
                val end = rest.indexOf('`', next + 1)
                if (end < 0) {
                    append(rest.substring(next))
                    break
                }
                withStyle(
                    SpanStyle(fontFamily = FontFamily.Monospace)
                ) {
                    append(rest.substring(next + 1, end))
                }
                rest = rest.substring(end + 1)
            }
        }
    }

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(
        Context.CLIPBOARD_SERVICE
    ) as? ClipboardManager
    clipboard?.setPrimaryClip(
        ClipData.newPlainText("Nova chat", text)
    )
}

private fun chatTmpDir(context: Context): File =
    File(context.cacheDir, "chat_tmp").apply { mkdirs() }

private sealed interface CopyResult {
    data class Ok(val attachment: ChatAttachment) : CopyResult
    data class Failed(val message: String) : CopyResult
}

/**
 * Copies a picked file into the temp cache (bounded read),
 * classifies it, and decodes a small image thumbnail.
 * Unsupported/oversized files are deleted immediately.
 */
private suspend fun copyToChatCache(
    context: Context,
    uri: Uri,
    maxBytes: Long = ChatLogic.MAX_ATTACHMENT_BYTES
): CopyResult {
    val resolver = context.contentResolver
    val mime = resolver.getType(uri)
    var name = "attachment"
    var declaredSize = -1L
    runCatching {
        resolver.query(
            uri,
            arrayOf(
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE
            ),
            null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(
                    OpenableColumns.DISPLAY_NAME
                )
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    name = cursor.getString(nameIdx)
                }
                val sizeIdx = cursor.getColumnIndex(
                    OpenableColumns.SIZE
                )
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    declaredSize = cursor.getLong(sizeIdx)
                }
            }
        }
    }
    val kind = ChatLogic.classify(mime, name)
    if (kind == ChatLogic.AttachmentKind.UNSUPPORTED) {
        return CopyResult.Failed(
            "\"$name\" support nahi hai. Photo, PDF, TXT, CSV, " +
                "DOCX ya audio bhejo."
        )
    }
    if (declaredSize > maxBytes) {
        return CopyResult.Failed(
            if (maxBytes >= ChatLogic.MAX_ATTACHMENT_BYTES) {
                "\"$name\" 12 MB se badi hai — chhoti file bhejo."
            } else {
                "Saari files milakar 20 MB se zyada ho gayi."
            }
        )
    }
    val ext = name.substringAfterLast('.', "")
        .lowercase().take(8).ifBlank { "bin" }
    val file = File(
        chatTmpDir(context),
        "${UUID.randomUUID()}.$ext"
    )
    return try {
        val input = resolver.openInputStream(uri)
            ?: return CopyResult.Failed(
                "\"$name\" khul nahi payi."
            )
        var total = 0L
        input.use { stream ->
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    // Cancelled add (root gone) must not leave
                    // a copied file behind to resurrect later.
                    currentCoroutineContext().ensureActive()
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        break
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
        if (total > maxBytes) {
            file.delete()
            return CopyResult.Failed(
                if (maxBytes >= ChatLogic.MAX_ATTACHMENT_BYTES) {
                    "\"$name\" 12 MB se badi hai — " +
                        "chhoti file bhejo."
                } else {
                    "Saari files milakar 20 MB se zyada ho gayi."
                }
            )
        }
        if (total <= 0L) {
            file.delete()
            return CopyResult.Failed("File khaali hai.")
        }
        val thumbnail = if (
            kind == ChatLogic.AttachmentKind.IMAGE
        ) {
            decodeThumbnail(file)
        } else {
            null
        }
        CopyResult.Ok(
            ChatAttachment(
                name = name,
                mimeType = mime,
                kind = kind,
                sizeBytes = total,
                file = file,
                thumbnail = thumbnail
            )
        )
    } catch (e: kotlinx.coroutines.CancellationException) {
        file.delete()
        throw e
    } catch (t: Throwable) {
        file.delete()
        CopyResult.Failed(
            "\"$name\" copy nahi hui: " +
                (t.message ?: t.javaClass.simpleName)
        )
    }
}

private fun decodeThumbnail(file: File): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    // Unknown bounds (corrupt header) must not fall through
    // to a full-size decode of a 12 MB image (OOM).
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
        return@runCatching null
    }
    var sample = 1
    while (bounds.outWidth / sample > 160 ||
        bounds.outHeight / sample > 160
    ) {
        sample *= 2
        if (sample > 1024) return@runCatching null
    }
    BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = sample }
    )
}.getOrNull()

/** Builds Gemini parts; text-like files are extracted locally. */
private fun buildParts(
    text: String,
    attachments: List<ChatAttachment>
): List<ChatLogic.Part> {
    val parts = mutableListOf<ChatLogic.Part>()
    attachments.forEach { attachment ->
        when (attachment.kind) {
            ChatLogic.AttachmentKind.IMAGE,
            ChatLogic.AttachmentKind.PDF,
            ChatLogic.AttachmentKind.AUDIO -> {
                val mime = ChatLogic.inlineMime(
                    attachment.kind, attachment.mimeType
                ) ?: "application/octet-stream"
                parts += ChatLogic.Part.Inline(
                    mime, attachment.file.readBytes()
                )
            }
            ChatLogic.AttachmentKind.TEXT,
            ChatLogic.AttachmentKind.CSV -> {
                // Bounded read: only the chars that can be
                // sent are ever loaded (4 bytes/char worst).
                val content = attachment.file.inputStream()
                    .use { stream ->
                        stream.readNBytesCompat(
                            ChatLogic.MAX_TEXT_CHARS * 4
                        ).toString(Charsets.UTF_8)
                    }
                parts += ChatLogic.Part.Text(
                    "[File: ${attachment.name}]\n" +
                        ChatLogic.capText(content)
                )
            }
            ChatLogic.AttachmentKind.DOCX -> {
                parts += ChatLogic.Part.Text(
                    "[Document: ${attachment.name}]\n" +
                        extractDocxText(attachment.file)
                )
            }
            ChatLogic.AttachmentKind.UNSUPPORTED -> Unit
        }
    }
    parts += ChatLogic.Part.Text(
        text.ifBlank {
            "Is attachment ko samjhao aur main baatein batao."
        }
    )
    return parts
}

/**
 * DOCX text via the bounded extractor (v1.5.22): entry-count
 * and decompression caps in [ChatLogic.readDocxDocumentXml]
 * refuse zip bombs whole instead of OOM-ing on readBytes().
 * Runs on Dispatchers.IO (buildParts caller).
 */
private fun extractDocxText(file: File): String =
    when (val result = runCatching {
        file.inputStream().use { stream ->
            ChatLogic.readDocxDocumentXml(stream)
        }
    }.getOrNull()) {
        is ChatLogic.DocxXmlResult.Ok ->
            ChatLogic.docxXmlToText(result.xml)
                .ifBlank { "(document me text nahi mila)" }
        ChatLogic.DocxXmlResult.TooLarge ->
            "(document bahut bada/compressed hai — " +
                "text nahi nikala gaya)"
        else -> "(document me text nahi mila)"
    }

/** readNBytes without the API 33+ requirement (minSdk 26). */
private fun java.io.InputStream.readNBytesCompat(
    maxBytes: Int
): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(32 * 1024)
    var remaining = maxBytes
    while (remaining > 0) {
        val read = read(
            buffer, 0, minOf(buffer.size, remaining)
        )
        if (read < 0) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}
