package com.shadow.agent.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import com.shadow.agent.brain.NovaBrainRepository
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowPalette
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
private data class ChatTurnUi(
    val id: String = UUID.randomUUID().toString(),
    val fromUser: Boolean,
    val text: String,
    /** Non-photo attachment names; photos show as thumbnails. */
    val attachmentNames: List<String> = emptyList(),
    /** RAM-only photo thumbnails, owned by this turn. */
    val thumbnails: List<Bitmap> = emptyList(),
    val isError: Boolean = false
)

private data class ChatAttachment(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val mimeType: String?,
    val kind: ChatLogic.AttachmentKind,
    val sizeBytes: Long,
    val file: File,
    val thumbnail: Bitmap?
)

@Composable
fun ChatScreen(
    container: AppContainer,
    onOpenSettings: () -> Unit = {}
) {
    val context = LocalContext.current
    val palette = LocalShadowPalette.current
    val scope = rememberCoroutineScope()
    var turns by remember { mutableStateOf<List<ChatTurnUi>>(emptyList()) }
    var input by remember { mutableStateOf("") }
    var attachments by remember {
        mutableStateOf<List<ChatAttachment>>(emptyList())
    }
    var sending by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var savedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val brainRepository = remember(context) {
        NovaBrainRepository.create(context)
    }
    val listState = rememberLazyListState()

    LaunchedEffect(turns.size, turns.lastOrNull()?.text?.length) {
        if (turns.isNotEmpty()) {
            listState.animateScrollToItem(turns.size - 1)
        }
    }

    // Stale temp copies from a killed process never linger.
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            chatTmpDir(context).listFiles()?.forEach { it.delete() }
        }
    }
    val latestAttachments = rememberUpdatedState(attachments)
    val latestTurns = rememberUpdatedState(turns)
    DisposableEffect(Unit) {
        onDispose {
            latestAttachments.value.forEach {
                it.thumbnail?.recycle()
                it.file.delete()
            }
            // Sent-photo thumbnails are RAM-only and owned by
            // their turn; recycle them when Chat leaves.
            latestTurns.value.forEach { turn ->
                turn.thumbnails.forEach { it.recycle() }
            }
        }
    }

    fun addAttachments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            var total = attachments.sumOf { it.sizeBytes }
            val added = mutableListOf<ChatAttachment>()
            for (uri in uris) {
                val result = withContext(Dispatchers.IO) {
                    copyToChatCache(context, uri)
                }
                when (result) {
                    is CopyResult.Ok -> {
                        val sizeError = ChatLogic.sizeError(
                            result.attachment.sizeBytes, total
                        )
                        if (sizeError != null) {
                            result.attachment.file.delete()
                            result.attachment.thumbnail?.recycle()
                            status = sizeError
                        } else {
                            total += result.attachment.sizeBytes
                            added += result.attachment
                        }
                    }
                    is CopyResult.Failed -> status = result.message
                }
            }
            if (added.isNotEmpty()) {
                attachments = attachments + added
                status = null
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
        val apiKey = container.apiKeyStore.apiKey().orEmpty()
        if (apiKey.isBlank()) {
            status = "Pehle Gemini API key add karo."
            onOpenSettings()
            return
        }
        val sentAttachments = attachments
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
                when (val result = GeminiChatClient.stream(
                    apiKey = apiKey,
                    history = history,
                    parts = parts,
                    model = chatModel,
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
                withContext(Dispatchers.IO) {
                    sentAttachments.forEach { it.file.delete() }
                }
                // Photo thumbnails now belong to the sent
                // turn (RAM chip); do not recycle them here.
                // DisposableEffect recycles them on exit.
                attachments = attachments.filterNot {
                    attachment -> sentAttachments.any {
                        it.id == attachment.id
                    }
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
        Text(
            "Chat",
            color = palette.textPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(10.dp))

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
                                        id = 0L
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
                            attachment.file.delete()
                            attachment.thumbnail?.recycle()
                            attachments = attachments.filterNot {
                                it.id == attachment.id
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
            var attachMenuOpen by remember {
                mutableStateOf(false)
            }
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
private fun copyToChatCache(context: Context, uri: Uri): CopyResult {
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
    if (declaredSize > ChatLogic.MAX_ATTACHMENT_BYTES) {
        return CopyResult.Failed(
            "\"$name\" 12 MB se badi hai — chhoti file bhejo."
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
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > ChatLogic.MAX_ATTACHMENT_BYTES) {
                        break
                    }
                    out.write(buffer, 0, read)
                }
            }
        }
        if (total > ChatLogic.MAX_ATTACHMENT_BYTES) {
            file.delete()
            return CopyResult.Failed(
                "\"$name\" 12 MB se badi hai — chhoti file bhejo."
            )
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
    var sample = 1
    while (bounds.outWidth / sample > 160 ||
        bounds.outHeight / sample > 160
    ) {
        sample *= 2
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
                val content = attachment.file
                    .readText(Charsets.UTF_8)
                parts += ChatLogic.Part.Text(
                    "[File: ${attachment.name}]\n" +
                        ChatLogic.capText(content)
                )
            }
            ChatLogic.AttachmentKind.DOCX -> {
                val content = extractDocxText(attachment.file)
                parts += ChatLogic.Part.Text(
                    "[Document: ${attachment.name}]\n" +
                        content.ifBlank {
                            "(document me text nahi mila)"
                        }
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

private fun extractDocxText(file: File): String = runCatching {
    ZipInputStream(file.inputStream()).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            if (entry.name == "word/document.xml") {
                val xml = zip.readBytes()
                    .toString(Charsets.UTF_8)
                return@use ChatLogic.docxXmlToText(xml)
            }
            entry = zip.nextEntry
        }
        ""
    }
}.getOrDefault("")
