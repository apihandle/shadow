package com.shadow.agent.security

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure AES/GCM/NoPadding helper (v1.5.6 Keystore Vault).
 *
 * Takes the key as a parameter so unit tests can use a plain
 * javax KeyGenerator key, while production passes the
 * AndroidKeyStore-backed key from [KeystoreVault]. Every write
 * uses a fresh random 12-byte IV; ciphertext and IV are stored
 * Base64 side by side. No Android APIs here.
 */
object VaultCrypto {

    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val IV_BYTES = 12
    const val TAG_BITS = 128
    const val KEY_BITS = 256

    /** One encrypted value: Base64 IV + Base64 ciphertext. */
    data class Sealed(val ivBase64: String, val cipherBase64: String)

    private val secureRandom = SecureRandom()

    fun encrypt(key: SecretKey, plaintext: String): Sealed {
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        return encryptWithIv(key, plaintext, iv)
    }

    /** Deterministic-IV variant, for tests only. */
    fun encryptWithIv(
        key: SecretKey,
        plaintext: String,
        iv: ByteArray
    ): Sealed {
        require(iv.size == IV_BYTES) { "GCM IV must be $IV_BYTES bytes" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.ENCRYPT_MODE, key,
            GCMParameterSpec(TAG_BITS, iv)
        )
        val sealed = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Sealed(
            ivBase64 = Base64.getEncoder().encodeToString(iv),
            cipherBase64 = Base64.getEncoder().encodeToString(sealed)
        )
    }

    /** Null on any failure (wrong key, corrupt data) — never throws. */
    fun decrypt(key: SecretKey, sealed: Sealed): String? =
        runCatching {
            val iv = Base64.getDecoder().decode(sealed.ivBase64)
            val bytes = Base64.getDecoder().decode(sealed.cipherBase64)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(TAG_BITS, iv)
            )
            String(cipher.doFinal(bytes), Charsets.UTF_8)
        }.getOrNull()
}
