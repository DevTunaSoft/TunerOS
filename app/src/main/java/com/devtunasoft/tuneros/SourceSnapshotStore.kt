package com.devtunasoft.tuneros

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.devtunasoft.tuneros.core.SourceSnapshotCodec
import com.devtunasoft.tuneros.core.SourceSnapshotStoreSeam
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Persisted last-good playlist/guide snapshots for offline cold-start restore.
 *
 * After a validated import the exact bytes the parser consumed are written here, encrypted
 * chunk-by-chunk with AES-GCM under the same Android Keystore alias family as
 * [SecureSourceStore]: playlists carry credentialed stream URLs, so no plaintext snapshot
 * ever touches disk. The plaintext header is only the versioned framing from
 * [SourceSnapshotCodec]; it contains no URL, credential or diagnostic text.
 *
 * Writes are atomic from the reader's point of view: bytes land in a `*.tmp` file in the
 * same private directory, are fsynced, then renamed over the current generation after the
 * previous current file has been rotated to `*.prev`. Rotation keeps exactly one older
 * generation so a corrupt or truncated current file falls back instead of losing the guide.
 * A failed or superseded import never reaches [save]; the commit gate lives in
 * [SourceRecoveryPolicy.mayPersistSnapshot] at the call site.
 *
 * All methods are blocking and must run on the existing background worker, never the UI
 * thread. Every failure returns null/false rather than throwing into the import path: a
 * snapshot problem must never break a live import or a cold start.
 */
internal class SourceSnapshotStore private constructor(
    directory: File,
    cipherFactory: () -> SourceSnapshotCodec.ChunkCipher,
) : SourceSnapshotStoreSeam(directory = directory, cipherFactory = cipherFactory) {

    constructor(context: Context) : this(
        directory = File(context.applicationContext.filesDir, SourceSnapshotStoreSeam.SNAPSHOT_DIR),
        cipherFactory = { AesGcmChunkCipher(sourceKey()) },
    )

    companion object {
        /** Test seam: a store over an arbitrary directory with an injected cipher. */
        internal fun forTest(
            directory: File,
            cipherFactory: () -> SourceSnapshotCodec.ChunkCipher,
        ): SourceSnapshotStore = SourceSnapshotStore(directory, cipherFactory)

        private fun sourceKey(): SecretKey {
            val alias = "tuneros_snapshots_v1"
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(alias, null) as? SecretKey
            if (existing != null) return existing
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }
    }
}

/**
 * Per-chunk AES-GCM: each blob is `nonce(12) || ciphertext || tag(16)`, produced by a
 * fresh cipher init per chunk so nonces never repeat under one key. Lives outside the
 * store class so the Android store and the JVM seam share one implementation.
 */
internal class AesGcmChunkCipher(private val key: SecretKey) : SourceSnapshotCodec.ChunkCipher {
    override fun encrypt(plaintext: ByteArray, offset: Int, length: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.iv + cipher.doFinal(plaintext, offset, length)
    }

    override fun decrypt(blob: ByteArray, offset: Int, length: Int): ByteArray {
        require(length > NONCE_BYTES) { "chunk blob too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key,
            GCMParameterSpec(TAG_BITS, blob, offset, NONCE_BYTES),
        )
        return cipher.doFinal(blob, offset + NONCE_BYTES, length - NONCE_BYTES)
    }

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
