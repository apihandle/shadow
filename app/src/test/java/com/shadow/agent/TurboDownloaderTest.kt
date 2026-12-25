package com.shadow.agent

import com.shadow.agent.core.TurboDownloader
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurboDownloaderTest {

    @Test
    fun `eight chunks cover the file exactly`() {
        val totalBytes = 2_104_932_768L
        val chunks = TurboDownloader.partitionChunks(totalBytes, 8)
        assertEquals(8, chunks.size)
        assertEquals(0L, chunks.first().start)
        assertEquals(totalBytes - 1, chunks.last().end)
        assertEquals(
            totalBytes,
            chunks.sumOf { it.end - it.start + 1 }
        )
        for (index in 1 until chunks.size) {
            assertEquals(chunks[index - 1].end + 1, chunks[index].start)
        }
    }

    @Test
    fun `non divisible sizes distribute the remainder`() {
        val chunks = TurboDownloader.partitionChunks(100L, 8)
        assertEquals(8, chunks.size)
        assertEquals(100L, chunks.sumOf { it.end - it.start + 1 })
        // 100 / 8 = 12 remainder 4: first four chunks get one extra byte.
        assertEquals(
            listOf(13L, 13L, 13L, 13L, 12L, 12L, 12L, 12L),
            chunks.map { it.end - it.start + 1 }
        )
        assertEquals(0L, chunks.first().start)
        assertEquals(99L, chunks.last().end)
    }

    @Test
    fun `real model sizes partition contiguously`() {
        val sizes = listOf(
            1_117_320_736L,
            2_104_932_768L,
            2_019_377_696L,
            37_573_330L,
            44_458_845L
        )
        for (size in sizes) {
            val chunks = TurboDownloader.partitionChunks(size, 8)
            assertEquals(size, chunks.sumOf { it.end - it.start + 1 })
            assertEquals(size - 1, chunks.last().end)
        }
    }

    @Test
    fun `small files and missing range support use single stream`() {
        val fourMb = 4L * 1024 * 1024
        assertFalse(TurboDownloader.shouldUseParallel(fourMb, true))
        assertFalse(
            TurboDownloader.shouldUseParallel(fourMb - 1, true)
        )
        assertTrue(
            TurboDownloader.shouldUseParallel(fourMb + 1, true)
        )
        assertFalse(
            TurboDownloader.shouldUseParallel(500_000_000L, false)
        )
    }

    @Test
    fun `meta json round trips for crash safe resume`() {
        val json = Json { ignoreUnknownKeys = true }
        val meta = TurboDownloader.DownloadMeta(
            url = "https://example.com/model.gguf",
            totalBytes = 1000L,
            chunks = TurboDownloader.partitionChunks(1000L, 8)
                .mapIndexed { index, chunk ->
                    chunk.copy(downloaded = index * 10L)
                }
        )
        val encoded = json.encodeToString(meta)
        val decoded = json.decodeFromString<TurboDownloader.DownloadMeta>(
            encoded
        )
        assertEquals(meta.url, decoded.url)
        assertEquals(meta.totalBytes, decoded.totalBytes)
        assertEquals(meta.chunks.size, decoded.chunks.size)
        for (index in meta.chunks.indices) {
            assertEquals(meta.chunks[index].start, decoded.chunks[index].start)
            assertEquals(meta.chunks[index].end, decoded.chunks[index].end)
            assertEquals(
                meta.chunks[index].downloaded,
                decoded.chunks[index].downloaded
            )
        }
    }

    @Test
    fun `zip slip paths are rejected`() {
        val destination = File(
            System.getProperty("java.io.tmpdir"),
            "shadow-voice-pack"
        )
        assertTrue(
            TurboDownloader.isPathInsideDirectory(
                destination,
                File(destination, "model/am/final.mdl")
            )
        )
        assertTrue(
            TurboDownloader.isPathInsideDirectory(
                destination,
                File(destination, "conf/model.conf")
            )
        )
        assertFalse(
            TurboDownloader.isPathInsideDirectory(
                destination,
                File(destination, "../evil.sh")
            )
        )
        assertFalse(
            TurboDownloader.isPathInsideDirectory(
                destination,
                File(destination, "model/../../evil.sh")
            )
        )
        assertFalse(
            TurboDownloader.isPathInsideDirectory(
                destination,
                File("/etc/passwd")
            )
        )
    }
}
