package com.shadow.agent.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat

/**
 * Android side of contacts/comms (v1.5.20 slice B): real
 * ContactsContract / CallLog queries and in-call audio helpers.
 *
 * Permission contract: every read checks its runtime permission
 * first and returns a typed [ReadResult.PermissionMissing] instead
 * of throwing or returning fake data. Nothing here requests a
 * permission, writes a contact, places a call or sends an SMS —
 * the parent integration owns prompts, SafetyGate and intents.
 * Results are RAM-only; callers must not persist phone numbers.
 *
 * Permissions declared in the manifest (v1.5.20, on-demand):
 * READ_CONTACTS (contacts), READ_CALL_LOG (call log), CALL_PHONE
 * (ACTION_CALL direct dial), ANSWER_PHONE_CALLS (end/answer via
 * TelecomManager, API 26+). READ_SMS / SEND_SMS / WRITE_CONTACTS
 * are deliberately NOT declared: no SMS reading, SMS is draft-only
 * in the composer, contacts are edited only in the system editor.
 */
class ContactsProviderReader(context: Context) {

    private val appContext = context.applicationContext

    sealed class ReadResult<out T> {
        data class Ok<T>(val value: T) : ReadResult<T>()
        data class PermissionMissing(
            val permission: String
        ) : ReadResult<Nothing>()
        data class Failed(val reason: String) : ReadResult<Nothing>()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(
            appContext, permission
        ) == PackageManager.PERMISSION_GRANTED

    fun hasContactsPermission(): Boolean =
        hasPermission(Manifest.permission.READ_CONTACTS)

    fun hasCallLogPermission(): Boolean =
        hasPermission(Manifest.permission.READ_CALL_LOG)

    fun hasCallPhonePermission(): Boolean =
        hasPermission(Manifest.permission.CALL_PHONE)

    fun hasAnswerPhoneCallsPermission(): Boolean =
        hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)

    /**
     * All contacts that have at least one phone number, grouped by
     * contact id. Capped at [MAX_CONTACTS] rows scanned so a huge
     * address book cannot stall a voice turn; de-duplicates the
     * same number stored twice on one contact.
     */
    fun readContacts(
        limit: Int = MAX_CONTACTS
    ): ReadResult<List<ContactEntry>> {
        if (!hasContactsPermission()) {
            return ReadResult.PermissionMissing(
                Manifest.permission.READ_CONTACTS
            )
        }
        return runCatching<ReadResult<List<ContactEntry>>> {
            val uri = ContactsContract.CommonDataKinds.Phone
                .CONTENT_URI
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.STARRED,
                ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY
            )
            val byId = LinkedHashMap<Long, ContactEntry>()
            appContext.contentResolver.query(
                uri, projection, null, null,
                ContactsContract.CommonDataKinds.Phone
                    .DISPLAY_NAME + " ASC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(
                    projection[0]
                )
                val nameIdx = cursor.getColumnIndexOrThrow(
                    projection[1]
                )
                val numberIdx = cursor.getColumnIndexOrThrow(
                    projection[2]
                )
                val starredIdx = cursor.getColumnIndexOrThrow(
                    projection[3]
                )
                val lookupIdx = cursor.getColumnIndexOrThrow(
                    projection[4]
                )
                var scanned = 0
                while (cursor.moveToNext() &&
                    scanned < limit.coerceIn(1, MAX_CONTACTS)
                ) {
                    scanned++
                    val id = cursor.getLong(idIdx)
                    val name = cursor.getString(nameIdx)
                        ?.trim().orEmpty()
                    val number = cursor.getString(numberIdx)
                        ?.trim().orEmpty()
                    if (name.isEmpty() || number.isEmpty()) continue
                    val existing = byId[id]
                    if (existing == null) {
                        byId[id] = ContactEntry(
                            id = id,
                            displayName = name,
                            phones = listOf(number),
                            starred = cursor.getInt(starredIdx) == 1,
                            lookupKey = cursor.getString(lookupIdx)
                                .orEmpty()
                        )
                    } else if (existing.phones.none {
                            ContactsAndCommsEngine
                                .canonicalPhoneDigits(it) ==
                                ContactsAndCommsEngine
                                    .canonicalPhoneDigits(number)
                        }
                    ) {
                        byId[id] = existing.copy(
                            phones = existing.phones + number
                        )
                    }
                }
            }
            ReadResult.Ok(byId.values.toList())
        }.getOrElse { error ->
            if (error is SecurityException) {
                ReadResult.PermissionMissing(
                    Manifest.permission.READ_CONTACTS
                )
            } else {
                ReadResult.Failed(
                    "Contacts read failed: ${error.javaClass.simpleName}"
                )
            }
        }
    }

    /** Recent call-log rows, newest first. RAM-only. */
    fun readCallLog(
        limit: Int = 30
    ): ReadResult<List<CallLogEntry>> {
        if (!hasCallLogPermission()) {
            return ReadResult.PermissionMissing(
                Manifest.permission.READ_CALL_LOG
            )
        }
        return runCatching<ReadResult<List<CallLogEntry>>> {
            val projection = arrayOf(
                CallLog.Calls.NUMBER,
                CallLog.Calls.CACHED_NAME,
                CallLog.Calls.TYPE,
                CallLog.Calls.DATE,
                CallLog.Calls.DURATION
            )
            val out = mutableListOf<CallLogEntry>()
            appContext.contentResolver.query(
                CallLog.Calls.CONTENT_URI, projection, null, null,
                CallLog.Calls.DATE + " DESC"
            )?.use { cursor ->
                val numberIdx = cursor.getColumnIndexOrThrow(
                    projection[0]
                )
                val nameIdx = cursor.getColumnIndexOrThrow(
                    projection[1]
                )
                val typeIdx = cursor.getColumnIndexOrThrow(
                    projection[2]
                )
                val dateIdx = cursor.getColumnIndexOrThrow(
                    projection[3]
                )
                val durationIdx = cursor.getColumnIndexOrThrow(
                    projection[4]
                )
                while (cursor.moveToNext() &&
                    out.size < limit.coerceIn(1, 100)
                ) {
                    out += CallLogEntry(
                        number = cursor.getString(numberIdx)
                            .orEmpty(),
                        cachedName = cursor.getString(nameIdx)
                            .orEmpty(),
                        type = cursor.getInt(typeIdx),
                        dateMs = cursor.getLong(dateIdx),
                        durationSec = cursor.getLong(durationIdx)
                    )
                }
            }
            ReadResult.Ok(out)
        }.getOrElse { error ->
            if (error is SecurityException) {
                ReadResult.PermissionMissing(
                    Manifest.permission.READ_CALL_LOG
                )
            } else {
                ReadResult.Failed(
                    "Call log read failed: " +
                        error.javaClass.simpleName
                )
            }
        }
    }

    /**
     * Recent SMS inbox rows with bodies redacted at read time, so
     * raw OTP/banking text never leaves this class. Needs READ_SMS
     * (not declared yet — parent decides if this tool ships; Play
     * policy restricts READ_SMS, prefer notification access).
     */
    fun readRecentSms(
        limit: Int = 20
    ): ReadResult<List<SmsEntry>> {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            return ReadResult.PermissionMissing(
                Manifest.permission.READ_SMS
            )
        }
        return runCatching<ReadResult<List<SmsEntry>>> {
            val uri = Uri.parse("content://sms/inbox")
            val projection = arrayOf("address", "body", "date", "read")
            val out = mutableListOf<SmsEntry>()
            appContext.contentResolver.query(
                uri, projection, null, null, "date DESC"
            )?.use { cursor ->
                val addressIdx = cursor.getColumnIndexOrThrow(
                    "address"
                )
                val bodyIdx = cursor.getColumnIndexOrThrow("body")
                val dateIdx = cursor.getColumnIndexOrThrow("date")
                val readIdx = cursor.getColumnIndexOrThrow("read")
                while (cursor.moveToNext() &&
                    out.size < limit.coerceIn(1, 50)
                ) {
                    val rawBody = cursor.getString(bodyIdx).orEmpty()
                    val sender = cursor.getString(addressIdx)
                        .orEmpty()
                    out += SmsEntry(
                        address = sender,
                        body = if (
                            ContactsAndCommsEngine
                                .isSensitiveSms(sender, rawBody)
                        ) {
                            "[sensitive SMS - content withheld]"
                        } else {
                            ContactsAndCommsEngine.redactSms(rawBody)
                        },
                        dateMs = cursor.getLong(dateIdx),
                        read = cursor.getInt(readIdx) == 1
                    )
                }
            }
            ReadResult.Ok(out)
        }.getOrElse { error ->
            if (error is SecurityException) {
                ReadResult.PermissionMissing(
                    Manifest.permission.READ_SMS
                )
            } else {
                ReadResult.Failed(
                    "SMS read failed: ${error.javaClass.simpleName}"
                )
            }
        }
    }

    companion object {
        const val MAX_CONTACTS = 2000
    }
}

/**
 * In-call audio / call-state helpers. Speaker and mute go through
 * AudioManager (MODIFY_AUDIO_SETTINGS, already declared); end /
 * answer need ANSWER_PHONE_CALLS and are refused without it.
 * Every method returns a plain Boolean the parent must verify
 * against the call UI before reporting success.
 */
class CallAudioHelper(context: Context) {

    private val appContext = context.applicationContext

    private fun audioManager(): AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager

    fun setSpeaker(on: Boolean): Boolean = runCatching {
        val audio = audioManager() ?: return false
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = on
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn == on
    }.getOrDefault(false)

    fun isSpeakerOn(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        audioManager()?.isSpeakerphoneOn == true
    }.getOrDefault(false)

    fun setMuted(muted: Boolean): Boolean = runCatching {
        val audio = audioManager() ?: return false
        audio.isMicrophoneMute = muted
        audio.isMicrophoneMute == muted
    }.getOrDefault(false)

    fun isMuted(): Boolean = runCatching {
        audioManager()?.isMicrophoneMute == true
    }.getOrDefault(false)

    private fun telecom(): TelecomManager? =
        appContext.getSystemService(Context.TELECOM_SERVICE)
            as? TelecomManager

    fun isInCall(): Boolean = runCatching {
        telecom()?.isInCall == true
    }.getOrDefault(false)

    /**
     * End the current call. Needs ANSWER_PHONE_CALLS; returns
     * false (never throws) without it. API 26+ for endCall().
     */
    fun endCall(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        if (ContextCompat.checkSelfPermission(
                appContext, Manifest.permission.ANSWER_PHONE_CALLS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching { telecom()?.endCall() == true }
            .getOrDefault(false)
    }

    /** Answer a ringing call; same permission gate as [endCall]. */
    fun answerCall(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        if (ContextCompat.checkSelfPermission(
                appContext, Manifest.permission.ANSWER_PHONE_CALLS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return runCatching {
            telecom()?.acceptRingingCall()
            true
        }.getOrDefault(false)
    }
}
