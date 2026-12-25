package com.shadow.agent.core

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Streaming SHA-256 verification for downloaded models, voice packs and
 * release files. Files are hashed in fixed-size buffers, so verifying a
 * multi-gigabyte GGUF never loads it into memory.
 */
class IntegrityGuard {

    data class VerificationResult(
        val isValid: Boolean,
        val actualHash: String,
        val expectedHash: String
    )

    /** Computes the lowercase hex SHA-256 of [file] by streaming it. */
    suspend fun sha256(file: File): String = withContext(Dispatchers.IO) {
        require(file.isFile) { "File does not exist: ${file.absolutePath}" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) {
                    digest.update(buffer, 0, read)
                }
            }
        }
        digest.digest().joinToString(separator = "") { byte ->
            "%02x".format(byte.toInt() and 0xFF)
        }
    }

    /**
     * Verifies [file] against [expectedHash]. The expected hash may be any
     * user-supplied or release-published SHA-256, for a model, voice pack,
     * APK or any other file.
     */
    suspend fun verifySha256(file: File, expectedHash: String): VerificationResult {
        val normalizedExpected = expectedHash.trim().lowercase()
        require(SHA256_HEX_REGEX.matches(normalizedExpected)) {
            "Expected hash is not a SHA-256 hex string"
        }
        val actualHash = sha256(file)
        return VerificationResult(
            isValid = MessageDigest.isEqual(
                actualHash.toByteArray(Charsets.US_ASCII),
                normalizedExpected.toByteArray(Charsets.US_ASCII)
            ),
            actualHash = actualHash,
            expectedHash = normalizedExpected
        )
    }

    companion object {
        private const val BUFFER_SIZE_BYTES = 8192
        private val SHA256_HEX_REGEX = Regex("[0-9a-f]{64}")
    }
}
