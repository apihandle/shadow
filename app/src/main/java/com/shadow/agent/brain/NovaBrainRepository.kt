package com.shadow.agent.brain

import android.content.Context
import com.shadow.agent.security.VaultCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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

    @Volatile
    private var cacheLoaded: Boolean = false

    // ---- Exact API --------------------------------------------------

    /** Relevance-ranked memories for [query] (blank = pinned/recent). */
    suspend fun search(query: String): List<BrainMemory> =
        BrainLogic.rank(loadAll(), query, clock())

    /**
     * Chronological history (newest first) matching [query] tokens;
     * blank query returns everything, newest first.
     */
    suspend fun history(query: String): List<BrainMemory> {
        val all = loadAll().sortedByDescending { it.updatedAt }
        val queryTokens = BrainLogic.tokens(query)
        if (queryTokens.isEmpty()) return all
        return all.filter { memory ->
            (BrainLogic.tokens(memory.text) intersect queryTokens)
                .isNotEmpty() ||
                memory.category.equals(query.trim(), ignoreCase = true)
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
        id: Long = 0L
    ): Long = upsertInternal(category, text, pinned, id, 0.9f)

    suspend fun delete(id: Long): Boolean =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val removed = dao.deleteById(id) > 0
                if (removed) refreshCacheLocked()
                removed
            }
        }

    suspend fun setPinned(id: Long, pinned: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                val entity = dao.all().firstOrNull { it.id == id }
                    ?: return@withLock false
                dao.update(
                    entity.copy(
                        pinned = pinned, updatedAt = clock()
                    )
                )
                refreshCacheLocked()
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
                confidence = candidate.confidence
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
                cacheLoaded = true
            }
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
    fun contextBlock(query: String): String =
        BrainLogic.contextBlockFrom(cache, query, clock())

    /** Loads/decrypts the cache, then returns [contextBlock]. */
    suspend fun refreshContext(query: String = ""): String {
        loadAll()
        return contextBlock(query)
    }

    val isCacheLoaded: Boolean get() = cacheLoaded

    // ---- Extraction --------------------------------------------------

    /** Extract + store candidates from one finished user turn. */
    suspend fun ingestUserTurn(userTurn: String): Int {
        var written = 0
        for (candidate in BrainLogic.extractCandidates(userTurn)) {
            val id = upsertInternal(
                candidate.category, candidate.text,
                pinned = false, id = 0L,
                confidence = candidate.confidence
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
        confidence: Float
    ): Long = withContext(Dispatchers.IO) {
        upsertInternalIo(category, text, pinned, id, confidence)
    }

    private suspend fun upsertInternalIo(
        category: String,
        text: String,
        pinned: Boolean,
        id: Long,
        confidence: Float
    ): Long {
        val cleanCategory = BrainCategories.sanitize(category)
        val cleanText = BrainLogic.sanitizeText(text) ?: return -1L
        val sealed = cipher.encrypt(cleanText) ?: return -1L
        return writeMutex.withLock {
            val existing = loadAllLocked()
            val target = when {
                id > 0L -> existing.firstOrNull { it.id == id }
                else -> BrainLogic.findDuplicate(
                    existing, cleanCategory, cleanText
                )
            }
            val now = clock()
            val resultId: Long
            if (target != null) {
                val entity = dao.all()
                    .firstOrNull { it.id == target.id }
                    ?: return@withLock -1L
                dao.update(
                    entity.copy(
                        category = cleanCategory,
                        textCipher = sealed.cipherBase64,
                        textIv = sealed.ivBase64,
                        // Explicit id update honours the toggle;
                        // dedupe update never unpins silently.
                        pinned = if (id > 0L) {
                            pinned
                        } else {
                            pinned || target.pinned
                        },
                        confidence = maxOf(
                            target.confidence,
                            confidence.coerceIn(0f, 1f)
                        ),
                        updatedAt = now
                    )
                )
                resultId = target.id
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
                }
                resultId = dao.insert(
                    BrainMemoryEntity(
                        category = cleanCategory,
                        textCipher = sealed.cipherBase64,
                        textIv = sealed.ivBase64,
                        pinned = pinned,
                        confidence = confidence.coerceIn(0f, 1f),
                        createdAt = now,
                        updatedAt = now
                    )
                )
            }
            refreshCacheLocked()
            resultId
        }
    }

    private suspend fun loadAll(): List<BrainMemory> =
        withContext(Dispatchers.IO) { loadAllLocked() }

    /** Caller holds [writeMutex] or accepts a racy snapshot. */
    private suspend fun loadAllLocked(): List<BrainMemory> {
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
                updatedAt = entity.updatedAt
            )
        }
        cache = memories
        cacheLoaded = true
        return memories
    }

    private suspend fun refreshCacheLocked() {
        loadAllLocked()
    }

    companion object {
        fun create(context: Context): NovaBrainRepository =
            NovaBrainRepository(
                dao = NovaBrainDatabase.get(context)
                    .brainMemoryDao(),
                cipher = KeystoreBrainCipher(context)
            )
    }
}

/**
 * Debounced candidate extraction from conversation turns: rapid
 * turns coalesce, extraction runs once the user pauses
 * ([debounceMs]), never on the audio/UI path. Only final USER
 * turns should be fed in.
 */
class BrainTurnExtractor(
    private val repository: NovaBrainRepository,
    private val scope: CoroutineScope,
    private val debounceMs: Long = 4_000L
) {
    private var pendingJob: Job? = null
    private val pendingTurns = mutableListOf<String>()

    fun onUserTurn(text: String) {
        val turn = text.trim()
        if (turn.isEmpty()) return
        synchronized(pendingTurns) { pendingTurns += turn }
        pendingJob?.cancel()
        pendingJob = scope.launch(Dispatchers.IO) {
            delay(debounceMs)
            flush()
        }
    }

    /** Process buffered turns now (session end / tests). */
    suspend fun flush(): Int {
        val turns = synchronized(pendingTurns) {
            val copy = pendingTurns.toList()
            pendingTurns.clear()
            copy
        }
        var written = 0
        for (turn in turns) {
            written += repository.ingestUserTurn(turn)
        }
        return written
    }
}
