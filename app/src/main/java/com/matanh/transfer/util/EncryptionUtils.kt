package com.matanh.transfer.util

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.io.InputStream
import java.io.OutputStream
import android.util.Base64

/**
 * AES-256-CBC encryption utility for Transfer file encryption.
 */
object EncryptionUtils {
    private const val ALGORITHM = "AES"
    private const val TRANSFORMATION = "AES/CBC/PKCS5Padding"
    private const val KEY_SIZE = 32 // 256 bits

    @Volatile
    var encryptionKey: ByteArray? = null
        private set

    /**
     * Generates a fresh AES-256 key for the current server session.
     */
    fun generateKey(): String {
        val key = ByteArray(KEY_SIZE)
        SecureRandom().nextBytes(key)
        encryptionKey = key
        return Base64.encodeToString(key, Base64.NO_WRAP)
    }

    fun getKeyBase64(): String? {
        return encryptionKey?.let { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    fun clearKey() {
        encryptionKey = null
    }

    /**
     * Wraps an OutputStream with AES encryption. Writes the IV as the first 16 bytes.
     */
    fun encryptStream(output: OutputStream): CipherOutputStream {
        val key = encryptionKey ?: throw IllegalStateException("No encryption key set")
        val iv = ByteArray(16)
        SecureRandom().nextBytes(iv)
        output.write(iv)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, ALGORITHM), IvParameterSpec(iv))
        return CipherOutputStream(output, cipher)
    }

    /**
     * Wraps an InputStream with AES decryption. Reads the IV from the first 16 bytes.
     */
    fun decryptStream(input: InputStream): CipherInputStream {
        val key = encryptionKey ?: throw IllegalStateException("No encryption key set")
        val iv = ByteArray(16)
        var read = 0
        while (read < 16) {
            val r = input.read(iv, read, 16 - read)
            if (r == -1) throw IllegalStateException("Stream ended before IV could be read")
            read += r
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, ALGORITHM), IvParameterSpec(iv))
        return CipherInputStream(input, cipher)
    }
}
