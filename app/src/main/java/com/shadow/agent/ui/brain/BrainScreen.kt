package com.shadow.agent.ui.brain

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.shadow.agent.AppContainer
import com.shadow.agent.brain.BrainMemory
import com.shadow.agent.live.ChatRole
import com.shadow.agent.ui.common.SoftCard
import com.shadow.agent.ui.theme.LocalShadowPalette
import com.shadow.agent.ui.theme.ShadowPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Brain tab (v1.5.19): Memory + History top tabs.
 * Memory search/edit/pin/delete/add go through
 * [NovaBrainRepository] (assumed API, implemented by the Brain
 * agent): search(query), upsert(category, text, pinned, id),
 * delete(id), setPinned(id, pinned), history(query).
 * History shows Brain history plus the existing Live-session
 * transcript store (GeminiLiveClient.messages).
 */
internal enum class BrainTab { MEMORY, HISTORY }

/**
 * Hoisted Brain-tab state (v1.5.22): owned by the root, so
 * tab switches keep the Memory/History tab, search query,
 * loaded page and any open dialog state instead of resetting
 * the screen. [scope] outlives the tab so pin/delete/save
 * finish even if the user switches away mid-operation.
 */
internal class BrainTabState {
    val tabState = mutableStateOf(BrainTab.MEMORY)
    val queryState = mutableStateOf("")
    val memoriesState =
        mutableStateOf<List<BrainMemory>>(emptyList())
    val historyItemsState =
        mutableStateOf<List<BrainMemory>>(emptyList())
    val loadingState = mutableStateOf(false)
    val errorState = mutableStateOf<String?>(null)
    val editingState = mutableStateOf<BrainMemory?>(null)
    val addingState = mutableStateOf(false)
    val deletingState = mutableStateOf<BrainMemory?>(null)
    val refreshTickState = mutableStateOf(0)
    /** Pagination (v1.5.22): honest total + "aur dikhao". */
    val pageLimitState = mutableStateOf(PAGE_SIZE)
    val totalState = mutableStateOf(0)
    val hasMoreState = mutableStateOf(false)

    private var scopeRef: CoroutineScope? = null
    val scope: CoroutineScope
        get() = synchronized(this) {
            scopeRef ?: CoroutineScope(
                SupervisorJob() + Dispatchers.Main.immediate
            ).also { scopeRef = it }
        }

    fun cancel() {
        synchronized(this) { scopeRef }?.cancel()
    }

    companion object {
        const val PAGE_SIZE = 50
    }
}

@Composable
internal fun BrainScreen(
    container: AppContainer,
    state: BrainTabState = remember { BrainTabState() }
) {
    val palette = LocalShadowPalette.current
    // One shared Brain instance: the same cache the Live
    // client injects from, so deletes apply everywhere.
    val brainRepository = container.novaBrainRepository
    val scope = state.scope
    var tab by state.tabState
    var query by state.queryState
    var memories by state.memoriesState
    var historyItems by state.historyItemsState
    var loading by state.loadingState
    var error by state.errorState
    var editing by state.editingState
    var adding by state.addingState
    var deleting by state.deletingState
    var refreshTick by state.refreshTickState
    var pageLimit by state.pageLimitState
    var totalCount by state.totalState
    var hasMore by state.hasMoreState
    val liveMessages by container.geminiLiveClient.messages
        .collectAsState()
    // Immediate refresh (v1.5.26): auto-learner / Chat saves
    // bump the repository revision, so saved items show at
    // once instead of after leaving and re-entering the tab.
    val brainRevision by brainRepository.revision
        .collectAsState()
    // Persona scope (v1.5.23): Brain tab shows only the
    // active mode's memories + SHARED_PREFS, and History
    // shows that mode's voice logs.
    val persona by container.personaSettings.collectAsState()
    val personaMode = persona.mode
    var voiceLogs by remember {
        mutableStateOf<List<com.shadow.agent.persona
            .PersonaTurn>>(emptyList())
    }

    LaunchedEffect(
        tab, query, refreshTick, pageLimit, personaMode,
        brainRevision
    ) {
        delay(250) // debounce typing
        loading = true
        error = null
        try {
            // Paginated with honest total (v1.5.22): no more
            // silent 20-item cap, and the repository cache
            // means this does not decrypt the store per
            // keystroke.
            if (tab == BrainTab.MEMORY) {
                val page = brainRepository.searchPage(
                    query.trim(), limit = pageLimit, offset = 0,
                    mode = personaMode
                )
                memories = page.items.sortedWith(
                    compareByDescending<BrainMemory> { it.pinned }
                        .thenByDescending { it.updatedAt }
                )
                totalCount = page.total
                hasMore = page.hasMore
            } else {
                val page = brainRepository.historyPage(
                    query.trim(), limit = pageLimit, offset = 0,
                    mode = personaMode
                )
                historyItems = page.items
                voiceLogs = runCatching {
                    container.personaChatRepository
                        .voiceLogs(personaMode)
                }.getOrDefault(emptyList())
                totalCount = page.total
                hasMore = page.hasMore
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            error = "Brain load nahi hua: " +
                (t.message ?: t.javaClass.simpleName)
        } finally {
            // A cancelled (superseded) load must not clear
            // the newer load's spinner.
            if (isActive) loading = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Brain",
                    color = palette.textPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                // Persona pill (v1.5.26): GF only; Normal
                // mode shows no pill (blank label covered).
                val pillLabel = com.shadow.agent.persona
                    .PersonaLogic
                    .pillLabel(personaMode, persona)
                if (personaMode.isGf &&
                    pillLabel.isNotBlank()
                ) {
                    Spacer(Modifier.size(10.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(
                                com.shadow.agent.ui.settings
                                    .GfAccent
                                    .copy(alpha = 0.18f)
                            )
                            .padding(
                                horizontal = 10.dp,
                                vertical = 5.dp
                            )
                    ) {
                        Text(
                            pillLabel,
                            color = com.shadow.agent.ui
                                .settings.GfAccent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
            if (tab == BrainTab.MEMORY) {
                Button(
                    onClick = { adding = true },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.onAccent
                    ),
                    shape = RoundedCornerShape(50)
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text(" Memory", fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        // Memory / History top tabs.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(50))
                .background(palette.surfaceRaised)
                .padding(4.dp)
        ) {
            BrainTab.entries.forEach { candidate ->
                val selected = tab == candidate
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .background(
                            if (selected) palette.accent
                            else palette.surfaceRaised
                        )
                        .clickable {
                                tab = candidate
                                pageLimit =
                                    BrainTabState.PAGE_SIZE
                            }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        if (candidate == BrainTab.MEMORY) {
                            "Memory"
                        } else {
                            "History"
                        },
                        color = if (selected) palette.onAccent
                        else palette.textSecondary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                pageLimit = BrainTabState.PAGE_SIZE
            },
            placeholder = {
                Text(
                    if (tab == BrainTab.MEMORY) {
                        "Memory search karo..."
                    } else {
                        "History search karo..."
                    },
                    color = palette.textSecondary
                )
            },
            leadingIcon = {
                Icon(
                    Icons.Filled.Search,
                    contentDescription = "Search",
                    tint = palette.textSecondary
                )
            },
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = brainFieldColors(palette),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))

        error?.let { message ->
            Text(message, color = palette.safetyError, fontSize = 13.sp)
            TextButton(onClick = { refreshTick++ }) {
                Text("Dobara try karo", color = palette.accent)
            }
            Spacer(Modifier.height(8.dp))
        }
        if (loading) {
            Text(
                "Load ho raha hai...",
                color = palette.textSecondary,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(8.dp))
        }

        if (tab == BrainTab.MEMORY) {
            if (!loading && memories.isEmpty() && error == null) {
                EmptyBrainText(
                    palette,
                    if (query.isBlank()) {
                        "Abhi koi memory nahi hai. Chat ya voice " +
                            "me apne baare me batao, Nova khud " +
                            "yaad rakhega — ya upar se add karo."
                    } else {
                        "\"$query\" se koi memory match nahi hui."
                    }
                )
            }
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(memories, key = { it.id }) { memory ->
                    MemoryCard(
                        palette = palette,
                        memory = memory,
                        onPinToggle = {
                            scope.launch {
                                runCatching {
                                    brainRepository.setPinned(
                                        memory.id, !memory.pinned
                                    )
                                }.onSuccess { refreshTick++ }
                                    .onFailure {
                                        error = "Pin nahi hua: " +
                                            (it.message
                                                ?: it.javaClass
                                                    .simpleName)
                                    }
                            }
                        },
                        onEdit = { editing = memory },
                        onDelete = { deleting = memory }
                    )
                }
                if (totalCount > memories.size) {
                item(key = "memory-page-footer") {
                    PageFooter(
                        palette = palette,
                        shown = memories.size,
                        total = totalCount,
                        hasMore = hasMore,
                        onMore = {
                            pageLimit += BrainTabState.PAGE_SIZE
                        }
                    )
                }
                }
            }
        } else {
            val filteredLive = liveMessages.filter {
                query.isBlank() ||
                    it.text.contains(query.trim(), ignoreCase = true)
            }
            val filteredVoiceLogs = voiceLogs.filter {
                query.isBlank() ||
                    it.text.contains(query.trim(), ignoreCase = true)
            }
            if (!loading && historyItems.isEmpty() &&
                filteredLive.isEmpty() &&
                filteredVoiceLogs.isEmpty() && error == null
            ) {
                EmptyBrainText(
                    palette,
                    "Abhi koi history nahi hai. Nova se baat karo, " +
                        "baat-cheet yahan dikhegi."
                )
            }
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(historyItems, key = { "brain-${it.id}" }) { item ->
                    MemoryCard(
                        palette = palette,
                        memory = item,
                        onPinToggle = {
                            scope.launch {
                                runCatching {
                                    brainRepository.setPinned(
                                        item.id, !item.pinned
                                    )
                                }.onSuccess { refreshTick++ }
                                    .onFailure {
                                        error = "Pin nahi hua: " +
                                            (it.message
                                                ?: it.javaClass
                                                    .simpleName)
                                    }
                            }
                        },
                        onEdit = { editing = item },
                        onDelete = { deleting = item }
                    )
                }
                if (totalCount > historyItems.size) {
                    item(key = "history-page-footer") {
                        PageFooter(
                            palette = palette,
                            shown = historyItems.size,
                            total = totalCount,
                            hasMore = hasMore,
                            onMore = {
                                pageLimit +=
                                    BrainTabState.PAGE_SIZE
                            }
                        )
                    }
                }
                if (filteredVoiceLogs.isNotEmpty()) {
                    item(key = "voice-log-header") {
                        Text(
                            if (personaMode.isGf) {
                                "GF voice history"
                            } else {
                                "Voice history"
                            },
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    items(
                        filteredVoiceLogs,
                        key = { "voice-${it.id}" }
                    ) { log ->
                        SoftCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                if (log.fromUser) "Tum" else "Nova",
                                color = palette.accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                log.text,
                                color = palette.textPrimary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                        }
                    }
                }
                if (filteredLive.isNotEmpty()) {
                    item(key = "live-header") {
                        Text(
                            "Live session history",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                    items(filteredLive, key = { "live-${it.id}" }) { msg ->
                        SoftCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                if (msg.role == ChatRole.USER) {
                                    "Tum"
                                } else {
                                    "Nova"
                                },
                                color = palette.accent,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                msg.text +
                                    if (msg.partial) " ..." else "",
                                color = palette.textPrimary,
                                fontSize = 14.sp,
                                lineHeight = 20.sp
                            )
                        }
                    }
                }
            }
        }
    }

    if (adding) {
        MemoryEditDialog(
            palette = palette,
            title = "Nayi memory",
            initial = null,
            onDismiss = { adding = false },
            onSave = { category, text, pinned ->
                scope.launch {
                    runCatching {
                        brainRepository.upsert(
                            category = category,
                            text = text,
                            pinned = pinned,
                            id = 0L,
                            personaScope = com.shadow.agent
                                .persona.PersonaScope
                                .forMode(personaMode)
                        )
                    }.onSuccess { id ->
                        adding = false
                        if (id <= 0L) {
                            error = "Memory save refuse ho gayi " +
                                "(secret jaisi lagi ya store full)."
                        } else {
                            refreshTick++
                        }
                    }.onFailure {
                        error = "Memory save nahi hui: " +
                            (it.message ?: it.javaClass.simpleName)
                        adding = false
                    }
                }
            }
        )
    }
    editing?.let { memory ->
        MemoryEditDialog(
            palette = palette,
            title = "Memory edit karo",
            initial = memory,
            onDismiss = { editing = null },
            onSave = { category, text, pinned ->
                scope.launch {
                    runCatching {
                        brainRepository.upsert(
                            category = category,
                            text = text,
                            pinned = pinned,
                            id = memory.id
                        )
                    }.onSuccess { id ->
                        editing = null
                        if (id <= 0L) {
                            error = "Memory save refuse ho gayi " +
                                "(secret jaisi lagi ya store full)."
                        } else {
                            refreshTick++
                        }
                    }.onFailure {
                        error = "Memory save nahi hui: " +
                            (it.message ?: it.javaClass.simpleName)
                        editing = null
                    }
                }
            }
        )
    }
    deleting?.let { memory ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            containerColor = palette.card,
            title = {
                Text(
                    "Memory delete karein?",
                    color = palette.textPrimary
                )
            },
            text = {
                Text(
                    memory.text,
                    color = palette.textSecondary,
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = memory.id
                    deleting = null
                    memories = memories.filterNot { it.id == id }
                    historyItems =
                        historyItems.filterNot { it.id == id }
                    scope.launch {
                        runCatching {
                            brainRepository.delete(id)
                        }.onSuccess { refreshTick++ }
                            .onFailure {
                                error = "Delete nahi hua: " +
                                    (it.message
                                        ?: it.javaClass.simpleName)
                                refreshTick++
                            }
                    }
                }) {
                    Text("Delete", color = palette.safetyError)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) {
                    Text("Cancel", color = palette.textSecondary)
                }
            }
        )
    }
}

/**
 * Honest pagination footer (v1.5.22): "50 of 137 dikh rahe
 * hain" plus an explicit load-more, instead of the old
 * silent 20-item cap.
 */
@Composable
private fun PageFooter(
    palette: ShadowPalette,
    shown: Int,
    total: Int,
    hasMore: Boolean,
    onMore: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "$shown of $total dikh rahe hain",
            color = palette.textSecondary,
            fontSize = 13.sp
        )
        if (hasMore) {
            TextButton(onClick = onMore) {
                Text("Aur dikhao", color = palette.accent)
            }
        }
    }
}

@Composable
private fun EmptyBrainText(palette: ShadowPalette, text: String) {
    Text(
        text,
        color = palette.textSecondary,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        modifier = Modifier.padding(vertical = 16.dp)
    )
}

@Composable
private fun MemoryCard(
    palette: ShadowPalette,
    memory: BrainMemory,
    onPinToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    SoftCard(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                memory.category.ifBlank { "OBSERVATION" },
                color = palette.onAccent,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(palette.accent)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
            Spacer(Modifier.weight(1f))
            Icon(
                Icons.Filled.PushPin,
                contentDescription = if (memory.pinned) {
                    "Unpin"
                } else {
                    "Pin"
                },
                tint = if (memory.pinned) palette.accent
                else palette.textSecondary,
                modifier = Modifier
                    .size(22.dp)
                    .clickable { onPinToggle() }
                    .padding(2.dp)
            )
            Spacer(Modifier.size(10.dp))
            Icon(
                Icons.Filled.Edit,
                contentDescription = "Edit",
                tint = palette.textSecondary,
                modifier = Modifier
                    .size(22.dp)
                    .clickable { onEdit() }
                    .padding(2.dp)
            )
            Spacer(Modifier.size(10.dp))
            Icon(
                Icons.Filled.Delete,
                contentDescription = "Delete",
                tint = palette.textSecondary,
                modifier = Modifier
                    .size(22.dp)
                    .clickable { onDelete() }
                    .padding(2.dp)
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            memory.text,
            color = palette.textPrimary,
            fontSize = 15.sp,
            lineHeight = 21.sp
        )
        Spacer(Modifier.height(6.dp))
        val date = remember(memory.updatedAt) {
            if (memory.updatedAt > 0L) {
                SimpleDateFormat("dd MMM, hh:mm a", Locale.US)
                    .format(Date(memory.updatedAt))
            } else {
                ""
            }
        }
        Text(
            listOf(
                date,
                "confidence ${(memory.confidence * 100).toInt()}%"
            ).filter { it.isNotBlank() }.joinToString(" · "),
            color = palette.textSecondary,
            fontSize = 12.sp
        )
    }
}

@Composable
private fun MemoryEditDialog(
    palette: ShadowPalette,
    title: String,
    initial: BrainMemory?,
    onDismiss: () -> Unit,
    onSave: (category: String, text: String, pinned: Boolean) -> Unit
) {
    var category by remember(initial) {
        mutableStateOf(initial?.category ?: "OBSERVATION")
    }
    var text by remember(initial) { mutableStateOf(initial?.text ?: "") }
    var pinned by remember(initial) {
        mutableStateOf(initial?.pinned ?: false)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.card,
        title = { Text(title, color = palette.textPrimary) },
        text = {
            Column {
                OutlinedTextField(
                    value = category,
                    onValueChange = { category = it },
                    label = { Text("Category") },
                    singleLine = true,
                    colors = brainFieldColors(palette),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Memory") },
                    colors = brainFieldColors(palette),
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = pinned,
                        onCheckedChange = { pinned = it }
                    )
                    Text(
                        "Pin karo (hamesha upar)",
                        color = palette.textPrimary,
                        fontSize = 14.sp
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = text.isNotBlank(),
                onClick = {
                    onSave(
                        category.trim().ifBlank { "OBSERVATION" },
                        text.trim(),
                        pinned
                    )
                }
            ) {
                Text("Save", color = palette.accent)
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
private fun brainFieldColors(palette: ShadowPalette) =
    OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.textPrimary,
        unfocusedTextColor = palette.textPrimary,
        focusedBorderColor = palette.accent,
        unfocusedBorderColor = palette.border,
        focusedContainerColor = palette.input,
        unfocusedContainerColor = palette.input,
        cursorColor = palette.accent
    )
