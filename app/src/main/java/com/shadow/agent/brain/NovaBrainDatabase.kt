package com.shadow.agent.brain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import com.shadow.agent.security.VaultCrypto
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Nova Brain storage (v1.5.19): Room database where the memory
 * TEXT is encrypted at rest with an AndroidKeyStore AES-256-GCM
 * key (same [VaultCrypto] pattern as the API-key vault, separate
 * alias). Room only ever sees ciphertext + IV; category/pinned/
 * confidence/timestamps stay plaintext so stats and ordering do
 * not need decryption. Search decrypts in memory (bounded by
 * [BrainLogic.MAX_MEMORIES]) — no plaintext index on disk.
 */
@Entity(tableName = "brain_memories")
data class BrainMemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val category: String,
    /** Base64 AES-GCM ciphertext of the memory text. */
    val textCipher: String,
    /** Base64 12-byte GCM IV, fresh per write. */
    val textIv: String,
    val pinned: Boolean,
    val confidence: Float,
    val createdAt: Long,
    val updatedAt: Long
)

@Dao
interface BrainMemoryDao {

    @Query("SELECT * FROM brain_memories ORDER BY updatedAt DESC")
    suspend fun all(): List<BrainMemoryEntity>

    @Insert
    suspend fun insert(entity: BrainMemoryEntity): Long

    @Update
    suspend fun update(entity: BrainMemoryEntity)

    @Query("DELETE FROM brain_memories WHERE id = :id")
    suspend fun deleteById(id: Long): Int

    @Query("DELETE FROM brain_memories")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM brain_memories")
    suspend fun count(): Int
}

@Database(
    entities = [BrainMemoryEntity::class],
    version = 1,
    exportSchema = false
)
abstract class NovaBrainDatabase : RoomDatabase() {

    abstract fun brainMemoryDao(): BrainMemoryDao

    companion object {
        @Volatile
        private var instance: NovaBrainDatabase? = null

        fun get(context: Context): NovaBrainDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    NovaBrainDatabase::class.java,
                    "nova_brain.db"
                ).build().also { instance = it }
            }
    }
}

/** Text encryption seam: Keystore in production, fake in tests. */
interface BrainTextCipher {
    /** Null = encryption unavailable; caller must not store. */
    fun encrypt(plaintext: String): VaultCrypto.Sealed?
    fun decrypt(sealed: VaultCrypto.Sealed): String?
}

/**
 * AndroidKeyStore AES/GCM cipher for Brain text. The key never
 * leaves the Keystore; if the Keystore is unavailable encrypt
 * returns null and the repository refuses the write instead of
 * falling back to plaintext.
 */
class KeystoreBrainCipher(context: Context) : BrainTextCipher {

    private val appContext = context.applicationContext

    override fun encrypt(plaintext: String): VaultCrypto.Sealed? =
        runCatching {
            VaultCrypto.encrypt(brainKey(), plaintext)
        }.getOrNull()

    override fun decrypt(sealed: VaultCrypto.Sealed): String? =
        runCatching {
            VaultCrypto.decrypt(brainKey(), sealed)
        }.getOrNull()

    private fun brainKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply {
            load(null)
        }
        (keyStore.getEntry(KEY_ALIAS, null)
            as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or
                    KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(
                    KeyProperties.ENCRYPTION_PADDING_NONE
                )
                .setKeySize(VaultCrypto.KEY_BITS)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "nova_brain_text"
    }
}
