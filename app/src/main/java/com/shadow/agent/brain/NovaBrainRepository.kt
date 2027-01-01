package com.shadow.agent.brain

import android.content.Context
import android.util.Log
import com.shadow.agent.persona.NovaPersonaMode
import com.shadow.agent.persona.PersonaScope
import com.shadow.agent.security.VaultCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Nova Brain repository (v1.5.19) — the exact public API other
 * surfaces (Live context injection, Camera, Chat, Settings) use:
 *
 *   search(query) / history(query)
 *   upsert(category, text, pinned = false, id = 0): Long
 *   delete(id) / setPinned(id, pinned)
 *   exportJson() / importJson(json) / wipeAll() / stats()
 *   contextBlock(query): String   (synchronous, cache-backed)
 *
 * Writes run the privacy filter first ([BrainLogic.containsSecret]
 * — PIN/pattern/password/OTP/CVV/bank/UPI are never saved),
 * dedupe/conflict-resolve against existing memories (recency
 * wins), and store text only as Keystore AES-GCM ciphertext.
 * upsert returns the row id, or -1 when refused (secret text,
 * encryption unavailable, or the store is full of pinned rows).
 *
 * v1.5.22 coherence/perf fixes:
 * - [create] returns ONE process-wide instance. Before, every
 *   screen built its own repository with its own mutex/cache,
 *   so a memory deleted on the Brain tab stayed in the Live
 *   client's cache and kept being injected into context.
 * - The decrypted cache (plus a token inverted index) is
 *   loaded once and maintained incrementally on every write;
 *   search/history/context no longer decrypt all rows (up to
 *   2000) on every keystroke. Delete removes the row from the
 *   cache/index immediately, before returning.
 * - Search is honest: a non-blank query returns only matching
 *   memories, and [searchPage]/[historyPage] report the total
 *   so the UI can paginate instead of silently capping at 20.
 */
class NovaBrainRepository(
    private val dao: BrainMemoryDao,
    private val cipher: BrainTextCipher,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private val writeMutex = Mutex()

    /** Decrypted snapshot for synchronous [contextBlock]. */
    @Volatile
    private var cache: List<BrainMemory> = emptyList()

    /**
     * Token -> memory ids, maintained with [cache] under
     * [writeMutex] and swapped as one snapshot, so a query
     * only ever ranks its candidates.
     */
    @Volatile
    private var tokenIndex: Map<String, Set<Long>> = emptyMap()

    @Volatile
    private var cacheLoaded: Boolean = false

    /**
     * Bumped on every write/delete/pin/wipe (v1.5.26) so the
     * Brain tab refreshes immediately when the auto-learner
     * (or Chat save-to-Brain) persists a memory, instead of
     * showing a stale empty list until re-entry.
     */
    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun bumpRevision() {
        _revision.update { it + 1L }
    }

    /** One page of results plus the honest total. */
    data class Page(
        val items: List<BrainMemory>,
        val total: Int,
        val offset: Int,
        val limit: Int
    ) {
        val hasMore: Boolean get() = offset + items.size < total
    }

    // ---- Exact API --------------------------------------------------

    /**
     * Relevance-ranked memories for [query] (blank = pinned/
     * recent). Compatibility wrapper capped at [limit]; use
     * [searchPage] when the total matters (the Brain tab does).
     */
    suspend fun search(
        query: String,
        limit: Int = DEFAULT_SEARCH_LIMIT,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): List<BrainMemory> =
        searchPage(query, limit, offset = 0, mode = mode).items

    /** Paginated [search] with the full match count. */
    suspend fun searchPage(
        query: String,
        limit: Int = DEFAULT_SEARCH_LIMIT,
        offset: Int = 0,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): Page {
        // Persona scope (v1.5.23): GF_ONLY never surfaces
        // in Normal search, NORMAL_ONLY never in GF.
        val all = loadAll().filter {
            it.personaScope.visibleIn(mode)
        }
        val candidates = candidatesFor(all, query)
        val ranked = BrainLogic.rank(
            candidates, query, clock(),
            limit = BrainLogic.MAX_MEMORIES
        )
        return pageOf(ranked, limit, offset)
    }

    /**
     * Chronological history (newest first) matching [query]
     * tokens; blank query returns everything, newest first.
     * Compatibility wrapper; see [historyPage] for totals.
     */
    suspend fun history(
        query: String,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): List<BrainMemory> = historyPage(
        query, limit = BrainLogic.MAX_MEMORIES, offset = 0,
        mode = mode
    ).items

    /** Paginated [history] with the full match count. */
    suspend fun historyPage(
        query: String,
        limit: Int = DEFAULT_SEARCH_LIMIT,
        offset: Int = 0,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): Page {
        val all = loadAll().filter {
            it.personaScope.visibleIn(mode)
        }
        val matched = candidatesFor(all, query)
            .sortedByDescending { it.updatedAt }
        return pageOf(matched, limit, offset)
    }

    private fun pageOf(
        sorted: List<BrainMemory>,
        limit: Int,
        offset: Int
    ): Page {
        val safeLimit = limit.coerceIn(1, BrainLogic.MAX_MEMORIES)
        val safeOffset = offset.coerceIn(0, sorted.size)
        return Page(
            items = sorted.drop(safeOffset).take(safeLimit),
            total = sorted.size,
            offset = safeOffset,
            limit = safeLimit
        )
    }

    /**
     * Memories matching [query]: everything for a blank query,
     * otherwise only token/category matches via the inverted
     * index (no full decrypt, no tokenising every row).
     */
    private fun candidatesFor(
        all: List<BrainMemory>,
        query: String
    ): List<BrainMemory> {
        val queryTokens = BrainLogic.tokens(query)
        if (queryTokens.isEmpty()) return all
        val index = tokenIndex
        val ids = HashSet<Long>()
        for (token in queryTokens) {
            index[token]?.let { ids.addAll(it) }
        }
        val trimmed = query.trim()
        return all.filter { memory ->
            memory.id in ids ||
                memory.category.equals(trimmed, ignoreCase = true)
        }
    }

    /**
     * Insert or update. With [id] > 0 that row is updated; with
     * id = 0 a duplicate/slot-conflict row is updated in place
     * (recency wins, pinned is preserved unless [pinned] sets it).
     * Returns row id, or -1 when the privacy filter / encryption /
     * capacity refuses the write.
     */
    suspend fun upsert(
        category: String,
        text: String,
        pinned: Boolean = false,
        id: Long = 0L,
        personaScope: PersonaScope = PersonaScope.SHARED_PREFS
    ): Long = upsertInternal(
        category, text, pinned, id, 0.9f, personaScope
    )

    suspend fun delete(id: Long): Boolean =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val removed = dao.deleteById(id) > 0
                // Cache/index drop the row immediately: a
                // deleted memory can never be injected via
                // contextBlock after this returns.
                if (removed) {
                    cacheRemoveLocked(id)
                    bumpRevision()
                }
                removed
            }
        }

    suspend fun setPinned(id: Long, pinned: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val entity = dao.all().firstOrNull { it.id == id }
                    ?: return@withLock false
                val now = clock()
                dao.update(
                    entity.copy(pinned = pinned, updatedAt = now)
                )
                cache.firstOrNull { it.id == id }?.let { memory ->
                    cacheUpsertLocked(
                        memory.copy(pinned = pinned, updatedAt = now)
                    )
                }
                bumpRevision()
                true
            }
        }

    /** JSON export of every memory (plaintext, user-initiated). */
    suspend fun exportJson(): String =
        BrainLogic.exportJson(loadAll(), clock())

    /**
     * Imports an [exportJson] payload through the same privacy +
     * dedupe path as live writes. Returns memories written.
     */
    suspend fun importJson(json: String): Int {
        val candidates = BrainLogic.parseImport(json) ?: return 0
        val pinnedTexts = BrainLogic.parseImportPinned(json)
        var written = 0
        for (candidate in candidates) {
            val id = upsertInternal(
                candidate.category,
                candidate.text,
                pinned = BrainLogic.normalize(candidate.text) in
                    pinnedTexts,
                id = 0L,
                confidence = candidate.confidence,
                personaScope = candidate.personaScope
            )
            if (id > 0L) written++
        }
        return written
    }

    /** Deletes every memory. Irreversible; caller confirms first. */
    suspend fun wipeAll() {
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                dao.deleteAll()
                cache = emptyList()
                tokenIndex = emptyMap()
                cacheLoaded = true
                bumpRevision()
            }
        }
    }

    /**
     * Deletes only [scope] memories (Clear GF Chat & Memory
     * wipes GF_ONLY; SHARED/NORMAL rows untouched).
     */
    suspend fun wipeScope(scope: PersonaScope): Int =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val removed = dao.deleteByScope(
                    PersonaScope.encode(scope)
                )
                if (removed > 0) {
                    val kept = cache.filterNot {
                        it.personaScope == scope
                    }
                    cache = kept
                    tokenIndex = buildIndex(kept)
                    bumpRevision()
                }
                removed
            }
        }

    suspend fun stats(): BrainStats {
        val all = loadAll()
        return BrainStats(
            total = all.size,
            pinned = all.count { it.pinned },
            byCategory = all.groupingBy { it.category }
                .eachCount(),
            lastUpdatedAt = all.maxOfOrNull { it.updatedAt } ?: 0L
        )
    }

    /**
     * Synchronous context block for Gemini Live setup / Camera /
     * Chat, from the decrypted cache (~200-400 tokens when enough
     * memories exist). Call [refreshContext] once after process
     * start (connectLive does) so the cache is warm.
     */
    fun contextBlock(
        query: String,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): String = BrainLogic.contextBlockFrom(
        cache, query, clock(), mode = mode
    )

    /** Loads/decrypts the cache, then returns [contextBlock]. */
    suspend fun refreshContext(
        query: String = "",
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): String {
        loadAll()
        return contextBlock(query, mode)
    }

    val isCacheLoaded: Boolean get() = cacheLoaded

    // ---- Extraction --------------------------------------------------

    /**
     * Extract + store candidates from one finished user
     * turn, scoped to the mode it was said in (v1.5.23):
     * GF turns learn GF_ONLY, Normal turns NORMAL_ONLY.
     * Profile facts (name/class) stay SHARED_PREFS.
     */
    suspend fun ingestUserTurn(
        userTurn: String,
        mode: NovaPersonaMode = NovaPersonaMode.NORMAL
    ): Int {
        var written = 0
        for (candidate in BrainLogic.extractCandidates(userTurn)) {
            val scope = BrainLogic.scopeFor(
                candidate.category, mode
            )
            val id = upsertInternal(
                candidate.category, candidate.text,
                pinned = false, id = 0L,
                confidence = candidate.confidence,
                personaScope = scope
            )
            if (id > 0L) written++
        }
        return written
    }

    /** Store pre-extracted candidates (GF flash-lite batch). */
    suspend fun ingestCandidates(
        candidates: List<BrainCandidate>
    ): Int {
        var written = 0
        for (candidate in candidates) {
            val id = upsertInternal(
                candidate.category, candidate.text,
                pinned = false, id = 0L,
                confidence = candidate.confidence,
                personaScope = candidate.personaScope
            )
            if (id > 0L) written++
        }
        return written
    }

    // ---- Internals ---------------------------------------------------

    private suspend fun upsertInternal(
        category: String,
        text: String,
        pinned: Boolean,
        id: Long,
        confidence: Float,
        personaScope: PersonaScope = PersonaScope.SHARED_PREFS
    ): Long = withContext(Dispatchers.IO) {
        upsertInternalIo(
            category, text, pinned, id, confidence, personaScope
        )
    }

    private suspend fun upsertInternalIo(
        category: String,
        text: String,
        pinned: Boolean,
        id: Long,
        confidence: Float,
        personaScope: PersonaScope = PersonaScope.SHARED_PREFS
    ): Long {
        val cleanCategory = BrainCategories.sanitize(category)
        val cleanText = BrainLogic.sanitizeText(text) ?: return -1L
        val sealed = cipher.encrypt(cleanText) ?: return -1L
        return writeMutex.withLock {
            val existing = loadAllLocked()
            val target = when {
                id > 0L -> existing.firstOrNull { it.id == id }
                else -> BrainLogic.findDuplicate(
                    existing.filter {
                        it.personaScope == personaScope
                    },
                    cleanCategory, cleanText
                )
            }
            val now = clock()
            val result: BrainMemory
            if (target != null) {
                val entity = dao.all()
                    .firstOrNull { it.id == target.id }
                    ?: return@withLock -1L
                // Explicit id update honours the toggle;
                // dedupe update never unpins silently.
                val newPinned = if (id > 0L) {
                    pinned
                } else {
                    pinned || target.pinned
                }
                val newConfidence = maxOf(
                    target.confidence,
                    confidence.coerceIn(0f, 1f)
                )
                dao.update(
                    entity.copy(
                        category = cleanCategory,
                        textCipher = sealed.cipherBase64,
                        textIv = sealed.ivBase64,
                        pinned = newPinned,
                        confidence = newConfidence,
                        updatedAt = now,
                        personaScope = PersonaScope.encode(
                            target.personaScope
                        )
                    )
                )
                result = target.copy(
                    category = cleanCategory,
                    text = cleanText,
                    pinned = newPinned,
                    confidence = newConfidence,
                    updatedAt = now
                )
            } else {
                if (existing.size >= BrainLogic.MAX_MEMORIES) {
                    // Evict oldest non-pinned; all-pinned refuses.
                    val evict = existing
                        .filter { !it.pinned }
                        .minWithOrNull(
                            compareBy<BrainMemory> { it.confidence }
                                .thenBy { it.updatedAt }
                        ) ?: return@withLock -1L
                    dao.deleteById(evict.id)
                    cacheRemoveLocked(evict.id)
                }
                val newId = dao.insert(
                    BrainMemoryEntity(
                        category = cleanCategory,
                        textCipher = sealed.cipherBase64,
                        textIv = sealed.ivBase64,
                        pinned = pinned,
                        confidence = confidence.coerceIn(0f, 1f),
                        createdAt = now,
                        updatedAt = now,
                        personaScope = PersonaScope.encode(
                            personaScope
                        )
                    )
                )
                result = BrainMemory(
                    id = newId,
                    category = cleanCategory,
                    text = cleanText,
                    pinned = pinned,
                    confidence = confidence.coerceIn(0f, 1f),
                    updatedAt = now,
                    personaScope = personaScope
                )
            }
            // Incremental cache/index update: no full re-decrypt
            // after a write, and readers see the new text at once.
            cacheUpsertLocked(result)
            bumpRevision()
            result.id
        }
    }

    /**
     * Cached load: decrypts from Room only on the first load
     * after process start. Every later call (each search
     * keystroke included) is served from the maintained cache.
     */
    private suspend fun loadAll(): List<BrainMemory> =
        withContext(Dispatchers.IO) {
            if (cacheLoaded) {
                cache
            } else {
                writeMutex.withLock { loadAllLocked() }
            }
        }

    /** Caller holds [writeMutex]. */
    private suspend fun loadAllLocked(): List<BrainMemory> {
        if (cacheLoaded) return cache
        val memories = dao.all().mapNotNull { entity ->
            val text = cipher.decrypt(
                VaultCrypto.Sealed(entity.textIv, entity.textCipher)
            ) ?: return@mapNotNull null // undecryptable: skip, keep row
            BrainMemory(
                id = entity.id,
                category = BrainCategories.sanitize(entity.category),
                text = text,
                pinned = entity.pinned,
                confidence = entity.confidence,
                updatedAt = entity.updatedAt,
                personaScope = PersonaScope.decode(
                    entity.personaScope
                )
            )
        }
        cache = memories
        tokenIndex = buildIndex(memories)
        cacheLoaded = true
        return memories
    }

    private fun buildIndex(
        memories: List<BrainMemory>
    ): Map<String, Set<Long>> {
        val index = HashMap<String, MutableSet<Long>>()
        for (memory in memories) {
            for (token in BrainLogic.tokens(memory.text)) {
                index.getOrPut(token) { HashSet() }.add(memory.id)
            }
        }
        return index
    }

    /** Caller holds [writeMutex]. */
    private fun cacheUpsertLocked(memory: BrainMemory) {
        if (!cacheLoaded) return
        val old = cache.firstOrNull { it.id == memory.id }
        cache = if (old == null) {
            cache + memory
        } else {
            cache.map { if (it.id == memory.id) memory else it }
        }
        if (old?.text != memory.text) {
            val index = HashMap<String, MutableSet<Long>>()
            tokenIndex.forEach { (token, ids) ->
                index[token] = HashSet(ids)
            }
            if (old != null) {
                for (token in BrainLogic.tokens(old.text)) {
                    index[token]?.remove(memory.id)
                }
            }
            for (token in BrainLogic.tokens(memory.text)) {
                index.getOrPut(token) { HashSet() }.add(memory.id)
            }
            tokenIndex = index
        }
    }

    /** Caller holds [writeMutex]. */
    private fun cacheRemoveLocked(id: Long) {
        val old = cache.firstOrNull { it.id == id } ?: return
        cache = cache.filterNot { it.id == id }
        val index = HashMap<String, MutableSet<Long>>()
        tokenIndex.forEach { (token, ids) ->
            index[token] = HashSet(ids)
        }
        for (token in BrainLogic.tokens(old.text)) {
            index[token]?.remove(id)
        }
        tokenIndex = index
    }

    companion object {
        const val DEFAULT_SEARCH_LIMIT = 20

        @Volatile
        private var sharedInstance: NovaBrainRepository? = null

        /**
         * The ONE shared repository (v1.5.22): every screen and
         * the Live client get the same instance, mutex and
         * cache, so writes/deletes are visible everywhere at
         * once. Bound to the application context only.
         */
        fun create(context: Context): NovaBrainRepository =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: NovaBrainRepository(
                    dao = NovaBrainDatabase
                        .get(context.applicationContext)
                        .brainMemoryDao(),
                    cipher = KeystoreBrainCipher(
                        context.applicationContext
                    )
                ).also { sharedInstance = it }
            }
    }
}

/**
 * Debounced candidate extraction from conversation turns: rapid
 * turns coalesce, extraction runs once the user pauses
 * ([debounceMs]), never on the audio/UI path. Only final USER
 * turns should be fed in.
 *
 * v1.5.26: learning runs in BOTH modes through
 * [BrainAutoLearner] (gemini-3.5-flash-lite when
 * [apiKeyProvider] yields a key, deterministic local patterns
 * otherwise). Explicit "yaad rakhna / remember" turns flush
 * immediately (no debounce) and report via [onExplicitSaved]
 * for the "Brain me save ho gaya \u2713" toast. The legacy
 * [gfLearner] seam is still honoured for GF turns when no API
 * key is wired yet, so existing wiring never regresses.
 * Duplicate feeds of the same turn within
 * [DEDUPE_WINDOW_MS] (e.g. Live callback + messages collector
 * both wired) learn once. Errors are logged, never swallowed.
 */
class BrainTurnExtractor(
    private val repository: NovaBrainRepository,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 4_000L,
    /** Active persona mode at turn time (v1.5.23). */
    private val modeProvider: () -> NovaPersonaMode =
        { NovaPersonaMode.NORMAL },
    /** GF auto-remember toggle; Normal always learns. */
    private val gfAutoRemember: () -> Boolean = { true },
    /**
     * Optional batched GF learner (flash-lite); when set and
     * no [apiKeyProvider] key is available, GF turns go there
     * instead of local extraction.
     */
    private val gfLearner: (suspend (List<String>) -> Int)? =
        null,
    /**
     * Gemini API key for model extraction in both modes.
     * Wire as `{ apiKeyStore.apiKey().orEmpty() }`.
     */
    private val apiKeyProvider: () -> String = { "" },
    /** Explicit-remember saved count, for the toast/chip. */
    private val onExplicitSaved: (Int) -> Unit = {},
    private val logger: (String, Throwable?) -> Unit =
        { message, error ->
            if (error != null) {
                Log.w(BrainAutoLearner.TAG, message, error)
            } else {
                Log.w(BrainAutoLearner.TAG, message)
            }
        }
) {
    private var pendingJob: Job? = null
    private val pendingTurns =
        mutableListOf<Pair<String, NovaPersonaMode>>()
    private val flushMutex = Mutex()

    /** Recent turn keys -> feed time, for duplicate-feed guard. */
    private val recentTurns = LinkedHashMap<String, Long>()

    private val autoLearner = BrainAutoLearner(
        repository = repository,
        apiKeyProvider = apiKeyProvider,
        onExplicitSaved = onExplicitSaved,
        logger = logger
    )

    fun onUserTurn(text: String) {
        onUserTurn(text, modeProvider())
    }

    /**
     * Feed one completed user turn said in [mode] (Live
     * transcript callback passes the mode at turn time, so a
     * mode switch before the debounce fires cannot re-scope
     * the memory).
     */
    fun onUserTurn(text: String, mode: NovaPersonaMode) {
        val turn = text.trim()
        if (turn.isEmpty()) return
        if (mode.isGf && !gfAutoRemember()) return
        val now = System.currentTimeMillis()
        synchronized(recentTurns) {
            val key = mode.name + "|" +
                BrainLogic.normalize(turn)
            val last = recentTurns[key]
            if (last != null &&
                now - last < DEDUPE_WINDOW_MS
            ) {
                return
            }
            recentTurns[key] = now
            // Bound the guard map; oldest feeds drop first.
            while (recentTurns.size > MAX_RECENT_TURNS) {
                recentTurns.remove(
                    recentTurns.keys.first()
                )
            }
        }
        synchronized(pendingTurns) { pendingTurns += turn to mode }
        if (BrainLogic.isExplicitRemember(turn)) {
            // Explicit remember: save now, toast now. This job
            // is never cancelled by the debounce below.
            pendingJob?.cancel()
            scope.launch(Dispatchers.IO) {
                runCatching { flush() }.onFailure { error ->
                    logger("explicit flush failed", error)
                }
            }
            return
        }
        pendingJob?.cancel()
        pendingJob = scope.launch(Dispatchers.IO) {
            delay(debounceMs)
            runCatching { flush() }.onFailure { error ->
                logger("debounced flush failed", error)
            }
        }
    }

    /** Process buffered turns now (session end / tests). */
    suspend fun flush(): Int = flushMutex.withLock {
        val turns = synchronized(pendingTurns) {
            val copy = pendingTurns.toList()
            pendingTurns.clear()
            copy
        }
        if (turns.isEmpty()) return@withLock 0
        var written = 0
        val hasKey = runCatching {
            apiKeyProvider().isNotBlank()
        }.onFailure { error ->
            logger("api key provider failed", error)
        }.getOrDefault(false)
        for (mode in NovaPersonaMode.entries) {
            val modeTurns = turns
                .filter { it.second == mode }
                .map { it.first }
            if (modeTurns.isEmpty()) continue
            val learner = gfLearner
            written += if (mode.isGf && !hasKey &&
                learner != null &&
                modeTurns.none {
                    BrainLogic.isExplicitRemember(it)
                }
            ) {
                // Legacy GF-only wiring, no key yet: keep the
                // existing flash-lite GF learner behaviour.
                runCatching { learner(modeTurns) }
                    .onFailure { error ->
                        logger("GF learner failed", error)
                    }.getOrDefault(0)
            } else {
                runCatching {
                    autoLearner.learn(modeTurns, mode).written
                }.onFailure { error ->
                    logger(
                        "auto-learn failed mode=$mode", error
                    )
                }.getOrDefault(0)
            }
        }
        written
    }

    companion object {
        /** Same turn fed twice inside this window learns once. */
        const val DEDUPE_WINDOW_MS = 30_000L
        const val MAX_RECENT_TURNS = 64
    }
}
