package com.shadow.agent.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest

/**
 * Encrypted store for the user's phone lock credential
 * (v1.5.19): PIN (4-8 digits) or pattern (3x3 sequence),
 * kept ONLY in EncryptedSharedPreferences (AES-256-GCM value
 * encryption, Keystore-backed master key).
 *
 * Hard rules:
 * - No plaintext fallback: if the Keystore/encrypted prefs
 *   cannot be created, the store reports unavailable and
 *   refuses to save — a lock credential is never written in
 *   the clear (unlike the API-key store's legacy fallback).
 * - The value is never logged, never sent to the LLM/Brain/
 *   any backend, and never included in a tool result. Only
 *   [PhoneLockController] (local gesture entry) and the
 *   re-entry verification below read it.
 * - Change/clear go through [LockCredentialAdmin]'s
 *   biometric / re-entry gate; the Settings UI (another
 *   agent's) calls that API, never the raw setters directly
 *   for an existing credential.
 */
class LockCredentialStore(context: Context) {

    private val prefs: SharedPreferences? = runCatching {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrNull()

    /** False when encrypted storage is unavailable on this device. */
    val isAvailable: Boolean get() = prefs != null

    fun hasCredential(): Boolean = credentialType() != null

    fun credentialType(): LockCredentialType? {
        val stored = runCatching {
            prefs?.getString(KEY_TYPE, null)
        }.getOrNull() ?: return null
        return LockCredentialType.entries.firstOrNull {
            it.name == stored
        }
    }

    /**
     * Save a validated credential. PIN value is the digits;
     * pattern value is the [LockCredentialLogic.encodePattern]
     * encoding. Returns false (saving nothing) when invalid
     * or encrypted storage is unavailable. Callers changing an
     * EXISTING credential must pass the admin gate first.
     */
    fun save(type: LockCredentialType, value: String): Boolean {
        val store = prefs ?: return false
        val normalized = when (type) {
            LockCredentialType.PIN -> value.takeIf {
                LockCredentialLogic.isValidPin(it)
            }
            LockCredentialType.PATTERN -> {
                val points = LockCredentialLogic
                    .decodePattern(value) ?: return false
                LockCredentialLogic.encodePattern(points)
            }
        } ?: return false
        return runCatching {
            store.edit()
                .putString(KEY_TYPE, type.name)
                .putString(KEY_VALUE, normalized)
                .commit()
        }.getOrDefault(false)
    }

    fun savePin(pin: String): Boolean =
        save(LockCredentialType.PIN, pin)

    fun savePattern(points: List<Int>): Boolean {
        val encoded = LockCredentialLogic.encodePattern(points)
            ?: return false
        return save(LockCredentialType.PATTERN, encoded)
    }

    /** Remove the credential and the attempt-limiter meta. */
    fun clear(): Boolean {
        val store = prefs ?: return false
        return runCatching {
            store.edit().clear().commit()
        }.getOrDefault(false)
    }

    /**
     * Read the credential for LOCAL entry only
     * ([PhoneLockController]). Never log or return this value
     * to any caller that could surface it.
     */
    internal fun readCredential():
        Pair<LockCredentialType, String>? {
        val type = credentialType() ?: return null
        val value = runCatching {
            prefs?.getString(KEY_VALUE, null)
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (!LockCredentialLogic.isValidCredential(type, value)) {
            return null
        }
        return type to value
    }

    /**
     * Re-entry check for the change/clear gate: constant-time
     * compare against the stored value. Pattern candidates may
     * be raw dot lists encoded by the caller; both sides are
     * normalized before comparing.
     */
    fun verify(type: LockCredentialType, candidate: String): Boolean {
        val (storedType, stored) = readCredential() ?: return false
        if (storedType != type) return false
        val normalizedCandidate = when (type) {
            LockCredentialType.PIN -> candidate
            LockCredentialType.PATTERN -> {
                val points = LockCredentialLogic
                    .decodePattern(candidate) ?: return false
                LockCredentialLogic.encodePattern(points)
                    ?: return false
            }
        }
        return MessageDigest.isEqual(
            stored.toByteArray(Charsets.UTF_8),
            normalizedCandidate.toByteArray(Charsets.UTF_8)
        )
    }

    // ---- Unlock attempt-limiter meta (counts/times only) ----

    fun attemptState(): UnlockAttemptLimiter.State {
        val store = prefs ?: return UnlockAttemptLimiter.State()
        return runCatching {
            UnlockAttemptLimiter.State(
                lastAttemptMs = store.getLong(KEY_LAST_ATTEMPT, 0L),
                lastFailureMs = store.getLong(KEY_LAST_FAILURE, 0L),
                failuresInWindow = store.getInt(KEY_FAILURES, 0),
                windowStartMs = store.getLong(KEY_WINDOW_START, 0L)
            )
        }.getOrDefault(UnlockAttemptLimiter.State())
    }

    fun saveAttemptState(state: UnlockAttemptLimiter.State) {
        val store = prefs ?: return
        runCatching {
            store.edit()
                .putLong(KEY_LAST_ATTEMPT, state.lastAttemptMs)
                .putLong(KEY_LAST_FAILURE, state.lastFailureMs)
                .putInt(KEY_FAILURES, state.failuresInWindow)
                .putLong(KEY_WINDOW_START, state.windowStartMs)
                .apply()
        }
    }

    companion object {
        private const val FILE_NAME = "nova_lock_credential"
        private const val KEY_TYPE = "lock_type"
        private const val KEY_VALUE = "lock_value"
        private const val KEY_LAST_ATTEMPT = "unlock_last_attempt"
        private const val KEY_LAST_FAILURE = "unlock_last_failure"
        private const val KEY_FAILURES = "unlock_failures"
        private const val KEY_WINDOW_START = "unlock_window_start"
    }
}

/**
 * Biometric / re-entry gate API for changing or clearing the
 * stored credential (v1.5.19). The Settings UI supplies:
 * - [biometricAvailable] from BiometricGate.canEnable, and
 * - [authenticate] = BiometricGate.authenticate(...), and
 * - [reenteredCurrent] when the gate decision asks for it.
 * First set (nothing stored) needs no gate; afterwards a
 * biometric success OR a correct re-entry is mandatory, so
 * someone holding the unlocked phone cannot silently swap
 * the credential Nova will type.
 */
object LockCredentialAdmin {

    enum class AdminResult {
        SAVED,
        CLEARED,
        INVALID_CREDENTIAL,
        STORE_UNAVAILABLE,
        GATE_FAILED,
        REENTRY_REQUIRED
    }

    suspend fun save(
        store: LockCredentialStore,
        type: LockCredentialType,
        value: String,
        biometricAvailable: Boolean,
        authenticate: suspend () -> Boolean,
        reenteredCurrent: Pair<LockCredentialType, String>? = null
    ): AdminResult {
        if (!LockCredentialLogic.isValidCredential(type, value)) {
            return AdminResult.INVALID_CREDENTIAL
        }
        if (!store.isAvailable) return AdminResult.STORE_UNAVAILABLE
        gateCheck(
            store, biometricAvailable, authenticate,
            reenteredCurrent
        )?.let { return it }
        return if (store.save(type, value)) {
            AdminResult.SAVED
        } else {
            AdminResult.STORE_UNAVAILABLE
        }
    }

    suspend fun clear(
        store: LockCredentialStore,
        biometricAvailable: Boolean,
        authenticate: suspend () -> Boolean,
        reenteredCurrent: Pair<LockCredentialType, String>? = null
    ): AdminResult {
        if (!store.hasCredential()) return AdminResult.CLEARED
        if (!store.isAvailable) return AdminResult.STORE_UNAVAILABLE
        gateCheck(
            store, biometricAvailable, authenticate,
            reenteredCurrent
        )?.let { return it }
        return if (store.clear()) {
            AdminResult.CLEARED
        } else {
            AdminResult.STORE_UNAVAILABLE
        }
    }

    /** Null = gate passed; otherwise the failure to report. */
    private suspend fun gateCheck(
        store: LockCredentialStore,
        biometricAvailable: Boolean,
        authenticate: suspend () -> Boolean,
        reenteredCurrent: Pair<LockCredentialType, String>?
    ): AdminResult? =
        when (
            CredentialGateLogic.gateFor(
                hasCredential = store.hasCredential(),
                biometricAvailable = biometricAvailable
            )
        ) {
            CredentialGate.FIRST_SET_ALLOWED -> null
            CredentialGate.BIOMETRIC ->
                if (authenticate()) null else AdminResult.GATE_FAILED
            CredentialGate.REENTER_CURRENT -> when {
                reenteredCurrent == null ->
                    AdminResult.REENTRY_REQUIRED
                store.verify(
                    reenteredCurrent.first, reenteredCurrent.second
                ) -> null
                else -> AdminResult.GATE_FAILED
            }
        }
}
