package com.shadow.agent.persona

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.shadow.agent.brain.BrainTextCipher
import com.shadow.agent.brain.KeystoreBrainCipher
import com.shadow.agent.security.VaultCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Persona-partitioned chat + voice logs (v1.5.23).
 *
 * One Room database, every row carries [personaMode]:
 * Normal chat history and GF chat history are separate
 * partitions of the same table and are only ever read
 * back for their own mode; voice (Live) logs likewise.
 * Text is Keystore AES-GCM ciphertext (same cipher seam
 * as Nova Brain) — Room never sees plaintext, so GF chat
 * is protected at rest even before the optional biometric
 * gate. Clear-GF deletes only GF rows.
 */
@Entity(tableName = "persona_chat_messages")
data class PersonaChatMessageEntity(
    @androidx.room.PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    /** NovaPersonaMode name: NORMAL | GF. */
    val personaMode: String,
    /** USER | NOVA. */
    val role: String,
    val textCipher: String,
    val textIv: String,
    val createdAt: Long
)

@Entity(tableName = "persona_voice_logs")
data class PersonaVoiceLogEntity(
    @androidx.room.PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val personaMode: String,
    val role: String,
    val textCipher: String,
    val textIv: String,
    val createdAt: Long
)

@Dao
interface PersonaChatDao {
    @Query(
        "SELECT * FROM persona_chat_messages " +
            "WHERE personaMode = :mode " +
            "ORDER BY createdAt ASC, id ASC LIMIT :limit"
    )
    suspend fun chatForMode(
        mode: String,
        limit: Int
    ): List<PersonaChatMessageEntity>

    @Insert
    suspend fun insertChat(
        entity: PersonaChatMessageEntity
    ): Long

    @Query(
        "DELETE FROM persona_chat_messages " +
            "WHERE personaMode = :mode"
    )
    suspend fun deleteChatForMode(mode: String): Int

    @Query(
        "SELECT * FROM persona_voice_logs " +
            "WHERE personaMode = :mode " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit"
    )
    suspend fun voiceLogsForMode(
        mode: String,
        limit: Int
    ): List<PersonaVoiceLogEntity>

    @Insert
    suspend fun insertVoiceLog(
        entity: PersonaVoiceLogEntity
    ): Long

    @Query(
        "DELETE FROM persona_voice_logs " +
            "WHERE personaMode = :mode"
    )
    suspend fun deleteVoiceLogsForMode(mode: String): Int
}

@Database(
    entities = [
        PersonaChatMessageEntity::class,
        PersonaVoiceLogEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class PersonaChatDatabase : RoomDatabase() {
    abstract fun personaChatDao(): PersonaChatDao

    companion object {
        @Volatile
        private var instance: PersonaChatDatabase? = null

        fun get(context: Context): PersonaChatDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    PersonaChatDatabase::class.java,
                    "persona_chat.db"
                ).build().also { instance = it }
            }
    }
}

/** One decrypted chat/voice turn. */
data class PersonaTurn(
    val id: Long,
    val mode: NovaPersonaMode,
    val fromUser: Boolean,
    val text: String,
    val createdAt: Long
)

/**
 * Repository over [PersonaChatDao]. Every read/write is
 * scoped to one [NovaPersonaMode]; there is deliberately
 * no unscoped read, so Normal and GF threads cannot leak
 * into each other. Encryption failure refuses the write
 * (never plaintext fallback).
 */
class PersonaChatRepository(
    private val dao: PersonaChatDao,
    private val cipher: BrainTextCipher,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    suspend fun chatHistory(
        mode: NovaPersonaMode,
        limit: Int = MAX_TURNS
    ): List<PersonaTurn> = withContext(Dispatchers.IO) {
        dao.chatForMode(
            NovaPersonaMode.encode(mode),
            limit.coerceIn(1, MAX_TURNS)
        ).mapNotNull { entity ->
            decrypt(entity.textIv, entity.textCipher)?.let {
                PersonaTurn(
                    id = entity.id,
                    mode = mode,
                    fromUser = entity.role == ROLE_USER,
                    text = it,
                    createdAt = entity.createdAt
                )
            }
        }
    }

    /** Returns row id, or -1 when refused (blank/encrypt). */
    suspend fun appendChat(
        mode: NovaPersonaMode,
        fromUser: Boolean,
        text: String
    ): Long = withContext(Dispatchers.IO) {
        val clean = text.trim().take(MAX_TEXT_CHARS)
        if (clean.isEmpty()) return@withContext -1L
        val sealed = cipher.encrypt(clean)
            ?: return@withContext -1L
        dao.insertChat(
            PersonaChatMessageEntity(
                personaMode = NovaPersonaMode.encode(mode),
                role = if (fromUser) ROLE_USER else ROLE_NOVA,
                textCipher = sealed.cipherBase64,
                textIv = sealed.ivBase64,
                createdAt = clock()
            )
        )
    }

    suspend fun voiceLogs(
        mode: NovaPersonaMode,
        limit: Int = MAX_TURNS
    ): List<PersonaTurn> = withContext(Dispatchers.IO) {
        dao.voiceLogsForMode(
            NovaPersonaMode.encode(mode),
            limit.coerceIn(1, MAX_TURNS)
        ).mapNotNull { entity ->
            decrypt(entity.textIv, entity.textCipher)?.let {
                PersonaTurn(
                    id = entity.id,
                    mode = mode,
                    fromUser = entity.role == ROLE_USER,
                    text = it,
                    createdAt = entity.createdAt
                )
            }
        }
    }

    suspend fun appendVoiceLog(
        mode: NovaPersonaMode,
        fromUser: Boolean,
        text: String
    ): Long = withContext(Dispatchers.IO) {
        val clean = text.trim().take(MAX_TEXT_CHARS)
        if (clean.isEmpty()) return@withContext -1L
        val sealed = cipher.encrypt(clean)
            ?: return@withContext -1L
        dao.insertVoiceLog(
            PersonaVoiceLogEntity(
                personaMode = NovaPersonaMode.encode(mode),
                role = if (fromUser) ROLE_USER else ROLE_NOVA,
                textCipher = sealed.cipherBase64,
                textIv = sealed.ivBase64,
                createdAt = clock()
            )
        )
    }

    /**
     * Clear one mode's chat + voice logs (Clear GF Chat &
     * Memory uses GF; Normal rows are untouched by
     * construction — the DELETE is mode-scoped).
     */
    suspend fun clearMode(mode: NovaPersonaMode): Int =
        withContext(Dispatchers.IO) {
            val encoded = NovaPersonaMode.encode(mode)
            dao.deleteChatForMode(encoded) +
                dao.deleteVoiceLogsForMode(encoded)
        }

    private fun decrypt(iv: String, cipherText: String):
        String? = cipher.decrypt(VaultCrypto.Sealed(iv, cipherText))

    companion object {
        const val ROLE_USER = "USER"
        const val ROLE_NOVA = "NOVA"
        const val MAX_TURNS = 500
        const val MAX_TEXT_CHARS = 8_000

        @Volatile
        private var sharedInstance: PersonaChatRepository? =
            null

        fun create(context: Context): PersonaChatRepository =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: PersonaChatRepository(
                    dao = PersonaChatDatabase
                        .get(context.applicationContext)
                        .personaChatDao(),
                    cipher = KeystoreBrainCipher(
                        context.applicationContext
                    )
                ).also { sharedInstance = it }
            }
    }
}
