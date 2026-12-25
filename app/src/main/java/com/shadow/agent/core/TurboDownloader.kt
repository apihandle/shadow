package com.shadow.agent.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * 8x parallel HTTP Range downloader with crash-safe resume.
 *
 * A download is split into eight byte-range chunks, each fetched by its own
 * coroutine with `Range: bytes=<current>-<end>` and retried with exponential
 * backoff. Progress is persisted to a `.meta.json` sidecar next to the part
 * files, so if the app is killed or the network drops, the next attempt
 * resumes every chunk from its exact byte offset instead of restarting.
 * Servers without range support, and small files, use a single stream.
 *
 * Completed parts are merged with zero-copy `FileChannel.transferFrom()`,
 * verified against SHA-256 when a hash is supplied, and moved into place
 * atomically. Voice-pack ZIPs are extracted with Zip-Slip protection.
 * All work runs on [Dispatchers.IO]; nothing here touches the main thread.
 */
class TurboDownloader(
    private val okHttpClient: OkHttpClient,
    private val integrityGuard: IntegrityGuard,
    private val scope: CoroutineScope
) {

    enum class State {
        Idle,
        Downloading,
        Paused,
        Merging,
        Verifying,
        Completed,
        Error
    }

    data class DownloadProgress(
        val id: String,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long,
        val activeThreads: Int,
        val state: State,
        val errorMessage: String? = null
    )

    data class DownloadRequest(
        val id: String,
        val url: String,
        val targetFile: File,
        val expectedSha256: String? = null,
        val extractToDirectory: File? = null
    )

    @Serializable
    internal data class ChunkMeta(
        val index: Int,
        val start: Long,
        val end: Long,
        var downloaded: Long = 0L
    )

    @Serializable
    internal data class DownloadMeta(
        val url: String,
        val totalBytes: Long,
        val chunks: List<ChunkMeta>
    )

    private class DownloadPausedException : Exception()

    private val _progress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<String, DownloadProgress>> = _progress.asStateFlow()

    private val requests = ConcurrentHashMap<String, DownloadRequest>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val pausedIds = ConcurrentHashMap.newKeySet<String>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val metaLock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    /** Starts [request] in the downloader scope and returns its job. */
    fun start(request: DownloadRequest): Job {
        check(jobs[request.id]?.isActive != true) {
            "Download already running: ${request.id}"
        }
        requests[request.id] = request
        pausedIds.remove(request.id)
        cancelledIds.remove(request.id)
        val job = scope.launch(Dispatchers.IO) {
            runCatching { download(request) }
        }
        jobs[request.id] = job
        return job
    }

    /**
     * Pauses a running download. Chunk coroutines stop at the next buffer,
     * the `.meta.json` sidecar keeps every chunk's exact offset, and
     * [resume] continues from there.
     */
    fun pause(id: String) {
        if (jobs[id]?.isActive == true) {
            pausedIds.add(id)
        }
    }

    /** Resumes a paused download from its persisted chunk offsets. */
    fun resume(id: String): Job? {
        val request = requests[id] ?: return null
        if (jobs[id]?.isActive == true) {
            pausedIds.remove(id)
            return jobs[id]
        }
        return start(request)
    }

    /**
     * Cancels a download and deletes its part files, sidecar and temporary
     * merged file, so no partial data is left behind.
     */
    fun cancel(id: String) {
        val request = requests[id] ?: return
        cancelledIds.add(id)
        val job = jobs[id]
        job?.cancel()
        scope.launch(Dispatchers.IO) {
            job?.join()
            cleanupPartialFiles(request)
            requests.remove(id)
            jobs.remove(id)
            pausedIds.remove(id)
            cancelledIds.remove(id)
            _progress.update { it - id }
        }
    }

    /**
     * Downloads [request] to completion, or throws on failure. A pause
     * returns normally with the progress state left at [State.Paused].
     */
    suspend fun download(request: DownloadRequest) {
        requests[request.id] = request
        try {
            withContext(Dispatchers.IO) {
                executeDownload(request)
            }
        } catch (paused: DownloadPausedException) {
            updateProgress(request.id) { current ->
                current.copy(state = State.Paused, speedBytesPerSec = 0L, activeThreads = 0)
            }
        } catch (cancelled: CancellationException) {
            if (request.id in cancelledIds) {
                cleanupPartialFiles(request)
            }
            throw cancelled
        } catch (error: Exception) {
            updateProgress(request.id) { current ->
                current.copy(
                    state = State.Error,
                    speedBytesPerSec = 0L,
                    activeThreads = 0,
                    errorMessage = error.message ?: error.javaClass.simpleName
                )
            }
            throw error
        }
    }

    private suspend fun executeDownload(request: DownloadRequest) {
        val target = request.targetFile
        target.parentFile?.mkdirs()
        setProgress(
            DownloadProgress(
                id = request.id,
                bytesDownloaded = 0L,
                totalBytes = 0L,
                speedBytesPerSec = 0L,
                activeThreads = 0,
                state = State.Downloading
            )
        )

        val head = headRequest(request.url)
        val totalBytes = head?.contentLength ?: -1L
        val rangeSupported = head?.acceptRanges == true && totalBytes > 0L

        if (shouldUseParallel(totalBytes, rangeSupported)) {
            downloadParallel(request, totalBytes)
        } else {
            downloadSingleStream(request, totalBytes, rangeSupported)
        }

        if (request.expectedSha256 != null) {
            updateProgress(request.id) { it.copy(state = State.Verifying, activeThreads = 0) }
            val result = integrityGuard.verifySha256(target, request.expectedSha256)
            if (!result.isValid) {
                target.delete()
                throw IOException(
                    "SHA-256 mismatch for ${target.name}: " +
                        "expected ${result.expectedHash}, got ${result.actualHash}"
                )
            }
        }

        if (request.extractToDirectory != null) {
            extractZipSafely(target, request.extractToDirectory)
        }

        updateProgress(request.id) { current ->
            current.copy(
                bytesDownloaded = if (current.totalBytes > 0) {
                    current.totalBytes
                } else {
                    current.bytesDownloaded
                },
                speedBytesPerSec = 0L,
                activeThreads = 0,
                state = State.Completed,
                errorMessage = null
            )
        }
    }

    private data class HeadInfo(val contentLength: Long, val acceptRanges: Boolean)

    private fun headRequest(url: String): HeadInfo? {
        val request = Request.Builder().url(url).head().build()
        return try {
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    null
                } else {
                    HeadInfo(
                        contentLength = response.header("Content-Length")
                            ?.toLongOrNull() ?: -1L,
                        acceptRanges = response.header("Accept-Ranges")
                            ?.contains("bytes", ignoreCase = true) == true
                    )
                }
            }
        } catch (error: IOException) {
            null
        }
    }

    // ------------------------------------------------------------------
    // Parallel range download
    // ------------------------------------------------------------------

    private suspend fun downloadParallel(request: DownloadRequest, totalBytes: Long) {
        val meta = loadOrCreateMeta(request, totalBytes)
        val speedTracker = SpeedTracker()
        reportProgress(request.id, meta, speedTracker, activeThreads = CHUNK_COUNT)

        coroutineScope {
            val chunkJobs = meta.chunks.map { chunk ->
                async(Dispatchers.IO) {
                    downloadChunk(request, meta, chunk, speedTracker)
                }
            }
            chunkJobs.awaitAll()
        }

        updateProgress(request.id) { it.copy(state = State.Merging, activeThreads = 0) }
        mergeParts(request, meta)
        cleanupPartialFiles(request)
    }

    private suspend fun downloadChunk(
        request: DownloadRequest,
        meta: DownloadMeta,
        chunk: ChunkMeta,
        speedTracker: SpeedTracker
    ) {
        val partFile = partFile(request.targetFile, chunk.index)
        val chunkLength = chunk.end - chunk.start + 1
        // Trust the part file on disk over the sidecar if they disagree:
        // a kill between writing bytes and flushing meta must not lose or
        // duplicate data.
        if (partFile.isFile) {
            if (partFile.length() > chunkLength) {
                RandomAccessFile(partFile, "rw").use { it.setLength(chunkLength) }
            }
            chunk.downloaded = minOf(partFile.length(), chunkLength)
        } else {
            chunk.downloaded = 0L
        }
        if (chunk.downloaded >= chunkLength) {
            reportProgress(request.id, meta, speedTracker, activeThreads = CHUNK_COUNT)
            return
        }

        var attempt = 0
        var lastError: Exception? = null
        while (attempt < MAX_ATTEMPTS) {
            try {
                fetchChunkRange(request, meta, chunk, partFile, speedTracker)
                return
            } catch (paused: DownloadPausedException) {
                throw paused
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                attempt++
                if (attempt >= MAX_ATTEMPTS) break
                delay(backoffMillis(attempt))
                ensureNotPaused(request.id)
            }
        }
        throw IOException(
            "Chunk ${chunk.index} failed after $MAX_ATTEMPTS attempts",
            lastError
        )
    }

    private suspend fun fetchChunkRange(
        request: DownloadRequest,
        meta: DownloadMeta,
        chunk: ChunkMeta,
        partFile: File,
        speedTracker: SpeedTracker
    ) {
        ensureNotPaused(request.id)
        currentCoroutineContext().ensureActive()
        val rangeStart = chunk.start + chunk.downloaded
        val httpRequest = Request.Builder()
            .url(request.url)
            .header("Range", "bytes=$rangeStart-${chunk.end}")
            .build()

        okHttpClient.newCall(httpRequest).execute().use { response ->
            if (response.code != HTTP_PARTIAL_CONTENT) {
                throw IOException(
                    "Range request for chunk ${chunk.index} returned HTTP ${response.code}"
                )
            }
            val body = response.body ?: throw IOException("Empty response body")
            RandomAccessFile(partFile, "rw").use { output ->
                output.seek(chunk.downloaded)
                val buffer = ByteArray(BUFFER_SIZE_BYTES)
                var sinceMetaFlush = 0L
                body.byteStream().use { input ->
                    while (true) {
                        ensureNotPaused(request.id)
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        synchronized(metaLock) {
                            chunk.downloaded += read
                        }
                        sinceMetaFlush += read
                        if (sinceMetaFlush >= META_FLUSH_BYTES) {
                            sinceMetaFlush = 0L
                            saveMeta(request, meta)
                        }
                        reportProgress(
                            request.id, meta, speedTracker,
                            activeThreads = CHUNK_COUNT
                        )
                    }
                }
            }
        }
        saveMeta(request, meta)
        val chunkLength = chunk.end - chunk.start + 1
        if (chunk.downloaded < chunkLength) {
            throw IOException(
                "Chunk ${chunk.index} ended early: " +
                    "${chunk.downloaded} of $chunkLength bytes"
            )
        }
    }

    private fun mergeParts(request: DownloadRequest, meta: DownloadMeta) {
        val tmpFile = tmpFile(request.targetFile)
        tmpFile.delete()
        FileOutputStream(tmpFile).use { output ->
            val outChannel = output.channel
            for (chunk in meta.chunks.sortedBy { it.index }) {
                val part = partFile(request.targetFile, chunk.index)
                FileInputStream(part).use { input ->
                    val inChannel = input.channel
                    var position = 0L
                    val size = inChannel.size()
                    while (position < size) {
                        val transferred = outChannel.transferFrom(
                            inChannel, outChannel.position(), size - position
                        )
                        if (transferred <= 0L) {
                            throw IOException("Merge stalled on part ${chunk.index}")
                        }
                        position += transferred
                        outChannel.position(outChannel.position() + transferred)
                    }
                }
            }
            outChannel.force(true)
        }
        if (tmpFile.length() != meta.totalBytes) {
            tmpFile.delete()
            throw IOException(
                "Merged file size ${tmpFile.length()} does not match " +
                    "expected ${meta.totalBytes}"
            )
        }
        moveIntoPlace(tmpFile, request.targetFile)
    }

    // ------------------------------------------------------------------
    // Single-stream fallback
    // ------------------------------------------------------------------

    private suspend fun downloadSingleStream(
        request: DownloadRequest,
        totalBytes: Long,
        rangeSupported: Boolean
    ) {
        val tmpFile = tmpFile(request.targetFile)
        var existingBytes = if (tmpFile.isFile) tmpFile.length() else 0L
        if (!rangeSupported || totalBytes <= 0L || existingBytes >= totalBytes) {
            tmpFile.delete()
            existingBytes = 0L
        }

        var attempt = 0
        var lastError: Exception? = null
        while (attempt < MAX_ATTEMPTS) {
            try {
                fetchSingleStream(request, tmpFile, totalBytes, existingBytes)
                moveIntoPlace(tmpFile, request.targetFile)
                return
            } catch (paused: DownloadPausedException) {
                throw paused
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                attempt++
                if (attempt >= MAX_ATTEMPTS) break
                delay(backoffMillis(attempt))
                ensureNotPaused(request.id)
                existingBytes = if (rangeSupported && tmpFile.isFile) {
                    tmpFile.length()
                } else {
                    tmpFile.delete()
                    0L
                }
            }
        }
        throw IOException("Download failed after $MAX_ATTEMPTS attempts", lastError)
    }

    private suspend fun fetchSingleStream(
        request: DownloadRequest,
        tmpFile: File,
        totalBytes: Long,
        existingBytes: Long
    ) {
        ensureNotPaused(request.id)
        val builder = Request.Builder().url(request.url)
        if (existingBytes > 0L) {
            builder.header("Range", "bytes=$existingBytes-")
        }
        val speedTracker = SpeedTracker()
        okHttpClient.newCall(builder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Download returned HTTP ${response.code}")
            }
            val appending = existingBytes > 0L &&
                response.code == HTTP_PARTIAL_CONTENT
            val body = response.body ?: throw IOException("Empty response body")
            var downloaded = if (appending) existingBytes else 0L
            RandomAccessFile(tmpFile, "rw").use { output ->
                if (appending) {
                    output.seek(downloaded)
                } else {
                    output.setLength(0L)
                }
                val buffer = ByteArray(BUFFER_SIZE_BYTES)
                body.byteStream().use { input ->
                    while (true) {
                        ensureNotPaused(request.id)
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        setProgress(
                            DownloadProgress(
                                id = request.id,
                                bytesDownloaded = downloaded,
                                totalBytes = totalBytes,
                                speedBytesPerSec = speedTracker.sample(downloaded),
                                activeThreads = 1,
                                state = State.Downloading
                            )
                        )
                    }
                }
            }
            if (totalBytes > 0L && downloaded != totalBytes) {
                throw IOException(
                    "Download ended early: $downloaded of $totalBytes bytes"
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // ZIP extraction with Zip-Slip protection
    // ------------------------------------------------------------------

    private fun extractZipSafely(zipFile: File, destinationDirectory: File) {
        destinationDirectory.mkdirs()
        val destinationPath = destinationDirectory.canonicalPath
        ZipInputStream(FileInputStream(zipFile).buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val outputFile = File(destinationDirectory, entry.name)
                val outputPath = outputFile.canonicalPath
                if (!isPathInsideDirectory(destinationDirectory, outputFile)) {
                    throw IOException("Zip entry escapes destination: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outputFile.mkdirs()
                } else {
                    outputFile.parentFile?.mkdirs()
                    FileOutputStream(outputFile).use { output ->
                        zip.copyTo(output, BUFFER_SIZE_BYTES)
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    // ------------------------------------------------------------------
    // Metadata sidecar and file layout
    // ------------------------------------------------------------------

    private fun loadOrCreateMeta(
        request: DownloadRequest,
        totalBytes: Long
    ): DownloadMeta {
        val metaFile = metaFile(request.targetFile)
        if (metaFile.isFile) {
            val existing = runCatching {
                json.decodeFromString<DownloadMeta>(metaFile.readText())
            }.getOrNull()
            if (existing != null &&
                existing.url == request.url &&
                existing.totalBytes == totalBytes &&
                existing.chunks.size == CHUNK_COUNT
            ) {
                return existing
            }
            // Stale sidecar from a different file: start clean.
            cleanupPartialFiles(request)
        }
        val chunks = partitionChunks(totalBytes, CHUNK_COUNT)
        val meta = DownloadMeta(url = request.url, totalBytes = totalBytes, chunks = chunks)
        saveMeta(request, meta)
        return meta
    }

    private fun saveMeta(request: DownloadRequest, meta: DownloadMeta) {
        synchronized(metaLock) {
            val metaFile = metaFile(request.targetFile)
            val tmpMeta = File(metaFile.parentFile, metaFile.name + ".tmp")
            tmpMeta.writeText(json.encodeToString(meta))
            if (!tmpMeta.renameTo(metaFile)) {
                metaFile.delete()
                tmpMeta.renameTo(metaFile)
            }
        }
    }

    private fun cleanupPartialFiles(request: DownloadRequest) {
        for (index in 0 until CHUNK_COUNT) {
            partFile(request.targetFile, index).delete()
        }
        metaFile(request.targetFile).delete()
        File(
            metaFile(request.targetFile).parentFile,
            metaFile(request.targetFile).name + ".tmp"
        ).delete()
        tmpFile(request.targetFile).delete()
    }

    private fun partFile(target: File, index: Int): File =
        File(target.parentFile, "${target.name}.part$index")

    private fun metaFile(target: File): File =
        File(target.parentFile, "${target.name}.meta.json")

    private fun tmpFile(target: File): File =
        File(target.parentFile, "${target.name}.tmp")

    private fun moveIntoPlace(tmpFile: File, target: File) {
        try {
            Files.move(
                tmpFile.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (error: IOException) {
            Files.move(
                tmpFile.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    // ------------------------------------------------------------------
    // Progress reporting
    // ------------------------------------------------------------------

    private class SpeedTracker {
        private var lastBytes = -1L
        private var lastTimeMs = 0L
        private var speed = 0L

        @Synchronized
        fun sample(totalDownloaded: Long): Long {
            val now = System.currentTimeMillis()
            if (lastBytes >= 0L && now > lastTimeMs) {
                val instant = (totalDownloaded - lastBytes) * 1000L / (now - lastTimeMs)
                speed = if (speed == 0L) instant else (speed * 3 + instant) / 4
            }
            if (now - lastTimeMs >= SPEED_SAMPLE_MS || lastBytes < 0L) {
                lastBytes = totalDownloaded
                lastTimeMs = now
            }
            return speed
        }
    }

    private fun reportProgress(
        id: String,
        meta: DownloadMeta,
        speedTracker: SpeedTracker,
        activeThreads: Int
    ) {
        val downloaded = synchronized(metaLock) {
            meta.chunks.sumOf { it.downloaded }
        }
        setProgress(
            DownloadProgress(
                id = id,
                bytesDownloaded = downloaded,
                totalBytes = meta.totalBytes,
                speedBytesPerSec = speedTracker.sample(downloaded),
                activeThreads = activeThreads,
                state = State.Downloading
            )
        )
    }

    private fun setProgress(progress: DownloadProgress) {
        _progress.update { it + (progress.id to progress) }
    }

    private fun updateProgress(
        id: String,
        transform: (DownloadProgress) -> DownloadProgress
    ) {
        _progress.update { current ->
            val existing = current[id] ?: return@update current
            current + (id to transform(existing))
        }
    }

    private fun ensureNotPaused(id: String) {
        if (id in pausedIds) {
            throw DownloadPausedException()
        }
    }

    private fun backoffMillis(attempt: Int): Long =
        minOf(MAX_BACKOFF_MS, BASE_BACKOFF_MS shl (attempt - 1))

    companion object {
        private const val CHUNK_COUNT = 8
        private const val PARALLEL_MIN_BYTES = 4L * 1024 * 1024
        private const val MAX_ATTEMPTS = 5
        private const val BUFFER_SIZE_BYTES = 64 * 1024
        private const val META_FLUSH_BYTES = 1024L * 1024
        private const val BASE_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 16_000L
        private const val SPEED_SAMPLE_MS = 500L
        private const val HTTP_PARTIAL_CONTENT = 206

        /** Parallel ranges only pay off above 4 MB with server support. */
        internal fun shouldUseParallel(
            totalBytes: Long,
            rangeSupported: Boolean
        ): Boolean = rangeSupported && totalBytes > PARALLEL_MIN_BYTES

        /** Zip-Slip guard: true only when [file] stays inside [directory]. */
        internal fun isPathInsideDirectory(
            directory: File,
            file: File
        ): Boolean {
            val directoryPath = directory.canonicalPath
            val filePath = file.canonicalPath
            return filePath == directoryPath ||
                filePath.startsWith(directoryPath + File.separator)
        }

        /** Splits [totalBytes] into [chunkCount] contiguous inclusive ranges. */
        internal fun partitionChunks(totalBytes: Long, chunkCount: Int): List<ChunkMeta> {
            require(totalBytes > 0L) { "totalBytes must be positive" }
            require(chunkCount > 0) { "chunkCount must be positive" }
            val baseSize = totalBytes / chunkCount
            val remainder = totalBytes % chunkCount
            val chunks = ArrayList<ChunkMeta>(chunkCount)
            var start = 0L
            for (index in 0 until chunkCount) {
                val size = baseSize + if (index < remainder) 1L else 0L
                val end = start + size - 1
                chunks.add(ChunkMeta(index = index, start = start, end = end))
                start = end + 1
            }
            return chunks
        }
    }
}
