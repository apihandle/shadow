package com.shadow.agent.diagnostics

import android.content.Context
import java.io.File

/**
 * Zero-telemetry crash ring buffer (v1.5.8): last 3 sanitized
 * stack traces in one rotating file (< 20 KB), local only.
 * No Crashlytics/Sentry, no network upload, ever. The handler
 * chains to the previous default handler so crash behaviour
 * (process death, system dialog) is unchanged.
 */
object CrashRingLogic {

    const val MAX_ENTRIES = 3
    const val MAX_TOTAL_BYTES = 20 * 1024
    const val MAX_ENTRY_CHARS = 6000
    const val ENTRY_SEPARATOR = "\n--- crash ---\n"

    private val SECRET_PATTERNS = listOf(
        // Gemini/Google API keys and generic key= / token= values.
        Regex("AIza[0-9A-Za-z_\\-]{10,}"),
        Regex(
            "(?i)(api[_-]?key|token|secret|password|passwd|" +
                "authorization|bearer)\\s*[:=]\\s*\\S+"
        ),
        // Long opaque blobs (base64/hex secrets, JWTs).
        Regex("[A-Za-z0-9_\\-]{40,}"),
        // Email addresses and phone-like digit runs.
        Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}"),
        Regex("\\b\\d{10,}\\b")
    )

    /** Strips secrets/PII from one crash entry. */
    fun sanitize(text: String): String {
        var out = text
        for (pattern in SECRET_PATTERNS) {
            out = pattern.replace(out, "[REDACTED]")
        }
        return out.take(MAX_ENTRY_CHARS)
    }

    /**
     * Appends [entry] to the ring, keeping the newest
     * [MAX_ENTRIES] and enforcing the byte cap by dropping
     * oldest first, then truncating the newest if still over.
     */
    fun append(existing: String, entry: String): String {
        val entries = (splitEntries(existing) +
            sanitize(entry).trim())
            .filter { it.isNotBlank() }
            .takeLast(MAX_ENTRIES)
        var joined = entries.joinToString(ENTRY_SEPARATOR)
        while (joined.toByteArray(Charsets.UTF_8).size >
            MAX_TOTAL_BYTES && joined.contains(ENTRY_SEPARATOR)
        ) {
            joined = joined.substringAfter(ENTRY_SEPARATOR)
        }
        if (joined.toByteArray(Charsets.UTF_8).size >
            MAX_TOTAL_BYTES
        ) {
            // Single huge entry: keep its head (exception +
            // top frames are the useful part).
            var cut = joined
            while (cut.toByteArray(Charsets.UTF_8).size >
                MAX_TOTAL_BYTES && cut.isNotEmpty()
            ) {
                cut = cut.dropLast(256)
            }
            joined = cut
        }
        return joined
    }

    fun splitEntries(content: String): List<String> =
        if (content.isBlank()) {
            emptyList()
        } else {
            content.split(ENTRY_SEPARATOR)
                .map { it.trim() }
                .filter { it.isNotBlank() }
        }

    fun entryCount(content: String): Int =
        splitEntries(content).size
}

/** File-backed ring + UncaughtExceptionHandler installer. */
object CrashRing {

    private const val FILE_NAME = "crash_ring.txt"

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val entry = buildString {
                    append("time=")
                    append(System.currentTimeMillis())
                    append(" thread=").append(thread.name)
                    append('\n')
                    append(error.stackTraceToString())
                }
                val file = file(appContext)
                val existing = if (file.exists()) {
                    file.readText()
                } else {
                    ""
                }
                file.writeText(
                    CrashRingLogic.append(existing, entry)
                )
            }
            // Chain: system crash handling stays exactly as before.
            previous?.uncaughtException(thread, error)
        }
    }

    private fun file(context: Context): File =
        File(context.filesDir, FILE_NAME)

    /** Sanitized log for the Settings copy button (may be empty). */
    fun read(context: Context): String = runCatching {
        val file = file(context)
        if (file.exists()) file.readText() else ""
    }.getOrDefault("")

    fun count(context: Context): Int =
        CrashRingLogic.entryCount(read(context))

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
