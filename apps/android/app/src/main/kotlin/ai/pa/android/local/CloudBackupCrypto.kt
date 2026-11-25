package ai.pa.android.local

import android.util.Base64
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal class CloudBackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Client-side zero-knowledge encryption for R2 cloud backups (CR-028).
 * Wire format PABK v1:
 *   [4B magic "PABK"] [1B version=1] [1B kdf=1(PBKDF2-HMAC-SHA256)]
 *   [4B iterations BE] [16B salt] [12B GCM IV] [ciphertext + 16B GCM auth tag]
 * The 38-byte header is authenticated as AES-GCM AAD so any header or ciphertext tampering fails decryption.
 */
internal object CloudBackupCrypto {
    private val MAGIC = byteArrayOf(0x50, 0x41, 0x42, 0x4B) // "PABK"
    private const val VERSION: Byte = 1
    private const val KDF_PBKDF2_SHA256: Byte = 1
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val HEADER_BYTES = 4 + 1 + 1 + 4 + SALT_BYTES + IV_BYTES // 38
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    const val DEFAULT_ITERATIONS = 120_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 600_000
    const val MIN_PASSPHRASE_LENGTH = 6
    private val usernameRegex = Regex("^[a-zA-Z0-9._@-]{3,40}$")

    private val secureRandom = SecureRandom()

    fun normalizeUsername(raw: String): String {
        val clean = raw.trim().lowercase()
        if (!usernameRegex.matches(clean)) {
            throw CloudBackupException("用户名需为 3～40 位字母、数字或 . _ @ -")
        }
        return clean
    }

    /**
     * Zero-knowledge split-key derivation (CR-029):
     * - authVerifier: sent over HTTPS to authenticate against the backup server.
     * - vaultPassphrase: NEVER leaves the device; used locally to derive AES-256-GCM encryption keys.
     * Because the two salts are domain-separated, the server cannot compute vaultPassphrase.
     */
    fun deriveAccountSecrets(rawUsername: String, rawPassword: String): Pair<String, String> {
        val username = normalizeUsername(rawUsername)
        validatePassphrase(rawPassword)
        val password = rawPassword.trim()
        val authBytes = deriveRawKey(password, "pa-auth-v1:$username".toByteArray(Charsets.UTF_8), DEFAULT_ITERATIONS)
        val vaultBytes = deriveRawKey(password, "pa-vault-v1:$username".toByteArray(Charsets.UTF_8), DEFAULT_ITERATIONS)
        val flags = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        return Base64.encodeToString(authBytes, flags) to Base64.encodeToString(vaultBytes, flags)
    }

    fun validatePassphrase(passphrase: String) {
        val clean = passphrase.trim()
        if (clean.length < MIN_PASSPHRASE_LENGTH) {
            throw CloudBackupException("加密口令至少需要 $MIN_PASSPHRASE_LENGTH 位字符（建议 8 位以上并自行妥善保存）")
        }
        if (clean.length > 256 || clean.any { it.isISOControl() }) {
            throw CloudBackupException("加密口令格式无效")
        }
    }

    fun encrypt(plaintext: ByteArray, passphrase: String, iterations: Int = DEFAULT_ITERATIONS): ByteArray {
        validatePassphrase(passphrase)
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Invalid PBKDF2 iterations: $iterations" }
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val header = ByteBuffer.allocate(HEADER_BYTES).apply {
            put(MAGIC)
            put(VERSION)
            put(KDF_PBKDF2_SHA256)
            putInt(iterations)
            put(salt)
            put(iv)
        }.array()
        val key = deriveKey(passphrase.trim(), salt, iterations)
        val ciphertext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(header)
            cipher.doFinal(plaintext)
        } catch (e: GeneralSecurityException) {
            throw CloudBackupException("本地 AES-256-GCM 加密失败", e)
        }
        return ByteArray(HEADER_BYTES + ciphertext.size).apply {
            System.arraycopy(header, 0, this, 0, HEADER_BYTES)
            System.arraycopy(ciphertext, 0, this, HEADER_BYTES, ciphertext.size)
        }
    }

    fun decrypt(payload: ByteArray, passphrase: String): ByteArray {
        if (passphrase.isBlank()) {
            throw CloudBackupException("请输入备份加密口令后再解密")
        }
        if (payload.size < HEADER_BYTES + TAG_BYTES) {
            throw CloudBackupException("云端密文不完整或格式错误")
        }
        for (i in MAGIC.indices) {
            if (payload[i] != MAGIC[i]) {
                throw CloudBackupException("不是有效的加密备份文件（PABK 头不匹配）")
            }
        }
        if (payload[4] != VERSION || payload[5] != KDF_PBKDF2_SHA256) {
            throw CloudBackupException("不支持的加密备份格式版本")
        }
        val header = payload.copyOfRange(0, HEADER_BYTES)
        val buf = ByteBuffer.wrap(header)
        buf.position(6)
        val iterations = buf.int
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw CloudBackupException("加密参数异常，拒绝解密")
        }
        val salt = ByteArray(SALT_BYTES).also { buf.get(it) }
        val iv = ByteArray(IV_BYTES).also { buf.get(it) }
        val key = deriveKey(passphrase.trim(), salt, iterations)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(header)
            cipher.doFinal(payload, HEADER_BYTES, payload.size - HEADER_BYTES)
        } catch (e: GeneralSecurityException) {
            throw CloudBackupException("备份口令错误或云端密文已损坏，解密失败（本机数据未受任何影响）", e)
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun deriveRawKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): SecretKeySpec =
        SecretKeySpec(deriveRawKey(passphrase, salt, iterations), "AES")
}
