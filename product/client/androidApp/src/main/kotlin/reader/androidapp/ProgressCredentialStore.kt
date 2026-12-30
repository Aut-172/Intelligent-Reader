package reader.androidapp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class ProgressCredentialScope(
    val gatewayOrigin: String,
    val sessionId: String,
    val deviceId: String,
    private val allowLoopbackLab: Boolean = false,
) {
    init {
        require(gatewayOrigin.length in 1..255) { "Invalid gateway origin" }
        val uri = try { URI(gatewayOrigin) } catch (_: Exception) { null }
        val validOrigin = uri != null && uri.host != null &&
            uri.userInfo == null && uri.rawPath.isNullOrEmpty() &&
            uri.rawQuery == null && uri.rawFragment == null &&
            uri.port in -1..65535 && uri.port != 0
        require(validOrigin && uri != null && (if (allowLoopbackLab) {
            uri.port > 0 && gatewayOrigin == "http://127.0.0.1:${uri.port}"
        } else {
            gatewayOrigin == "https://${uri.host.lowercase()}${if (uri.port == -1) "" else ":${uri.port}"}"
        })) {
            "Expected a canonical HTTPS gateway origin"
        }
        require(isCanonicalUuid(sessionId) && isCanonicalUuid(deviceId)) { "Invalid session or device ID" }
    }

    private fun isCanonicalUuid(value: String): Boolean =
        try { UUID.fromString(value).toString() == value } catch (_: IllegalArgumentException) { false }

    companion object {
        fun loopbackLab(origin: String, sessionId: String, deviceId: String): ProgressCredentialScope =
            ProgressCredentialScope(origin, sessionId, deviceId, allowLoopbackLab = true)
    }
}

internal class ProgressCredentialStore(
    context: Context,
    storageId: String = "primary",
) {
    init {
        require(storageId.matches(Regex("[a-z0-9-]{1,64}"))) { "Invalid storage ID" }
    }

    private val alias = "reader.progress.credential.$storageId.v1"
    private val file = File(context.noBackupFilesDir, "progress-credential-$storageId.bin")
    private val atomicFile = AtomicFile(file)

    fun put(scope: ProgressCredentialScope, token: String) = synchronized(lock) {
        require(token.length in 1..MAX_TOKEN_BYTES && !token.any { it.isSurrogate() }) {
            "Invalid credential length or encoding"
        }
        val plaintext = token.toByteArray(StandardCharsets.UTF_8)
        require(plaintext.size <= MAX_TOKEN_BYTES) { "Invalid credential length" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        cipher.updateAAD(scope.aad())
        val encrypted = cipher.doFinal(plaintext)
        val iv = cipher.iv
        check(iv.size == IV_BYTES && encrypted.size <= MAX_CIPHERTEXT_BYTES)
        val output = atomicFile.startWrite()
        try {
            DataOutputStream(output).apply {
                writeInt(MAGIC)
                writeInt(VERSION)
                writeInt(iv.size)
                writeInt(encrypted.size)
                write(iv)
                write(encrypted)
                flush()
            }
            atomicFile.finishWrite(output)
        } catch (failure: Exception) {
            atomicFile.failWrite(output)
            throw failure
        }
    }

    fun read(scope: ProgressCredentialScope): String? = synchronized(lock) {
        if (!file.exists() && !File(file.path + ".bak").exists()) return@synchronized null
        val key = existingKey() ?: throw SecurityException("Progress credential key is unavailable")
        val (iv, encrypted) = try {
            atomicFile.openRead().use { input ->
                DataInputStream(input).use { data ->
                    if (data.readInt() != MAGIC || data.readInt() != VERSION ||
                        data.readInt() != IV_BYTES) throw IOException("Invalid credential record")
                    val size = data.readInt()
                    if (size !in TAG_BYTES..MAX_CIPHERTEXT_BYTES) throw IOException("Invalid credential size")
                    val iv = ByteArray(IV_BYTES).also { data.readFully(it) }
                    val encrypted = ByteArray(size).also { data.readFully(it) }
                    if (data.read() != -1) throw IOException("Trailing credential data")
                    iv to encrypted
                }
            }
        } catch (_: IOException) {
            throw SecurityException("Progress credential record is unavailable or invalid")
        }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv))
            cipher.updateAAD(scope.aad())
            val plaintext = cipher.doFinal(encrypted)
            if (plaintext.size !in 1..MAX_TOKEN_BYTES) throw SecurityException("Invalid credential length")
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(plaintext)).toString()
        } catch (_: Exception) {
            throw SecurityException("Progress credential cannot be authenticated")
        }
    }

    fun delete() = synchronized(lock) {
        keyStore().apply {
            if (containsAlias(alias)) deleteEntry(alias)
        }
        atomicFile.delete()
        if (file.exists() || File(file.path + ".bak").exists()) {
            throw IOException("Progress credential deletion failed")
        }
    }

    private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    private fun getOrCreateKey(): SecretKey {
        existingKey()?.let { return it }
        if (file.exists() || File(file.path + ".bak").exists()) {
            throw SecurityException("Progress credential key is unavailable; delete before replacing")
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .setKeySize(256)
                .build())
        }.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun ProgressCredentialScope.aad(): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { data ->
            data.writeInt(VERSION)
            data.writeUTF(gatewayOrigin)
            data.writeUTF(sessionId)
            data.writeUTF(deviceId)
        }
    }.toByteArray()

    private companion object {
        val lock = Any()
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val MAGIC = 0x50435631
        const val VERSION = 1
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val MAX_TOKEN_BYTES = 4096
        const val MAX_CIPHERTEXT_BYTES = MAX_TOKEN_BYTES + TAG_BYTES
    }
}
