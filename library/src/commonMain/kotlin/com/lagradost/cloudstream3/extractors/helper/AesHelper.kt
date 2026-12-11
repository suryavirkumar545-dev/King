@file:Suppress("UNUSED")

package com.lagradost.cloudstream3.extractors.helper

import com.lagradost.cloudstream3.base64DecodeArray
import com.lagradost.cloudstream3.base64Encode
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object AesHelper {
    private data class CryptoJson(
        val ct: String? = null,
        val s: String? = null,
        val iv: String? = null,
    )

    fun String.hexToByteArray(): ByteArray {
        val clean = trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun generateKeyAndIv(
        password: ByteArray,
        salt: ByteArray,
        keyLength: Int = 32,
        ivLength: Int = 16,
        iterations: Int = 1,
        digestAlgo: Int = 0,
    ): Pair<ByteArray, ByteArray> {
        val md = MessageDigest.getInstance("MD5")
        val totalLen = keyLength + ivLength
        val derived = ByteArray(totalLen)
        var offset = 0
        var prev = ByteArray(0)
        while (offset < totalLen) {
            md.reset()
            md.update(prev)
            md.update(password)
            md.update(salt)
            prev = md.digest()
            repeat(iterations - 1) {
                md.reset()
                prev = md.digest(prev)
            }
            val toCopy = minOf(prev.size, totalLen - offset)
            prev.copyInto(derived, offset, 0, toCopy)
            offset += toCopy
        }
        return derived.copyOfRange(0, keyLength) to derived.copyOfRange(keyLength, totalLen)
    }

    fun cryptoAESHandler(
        data: String,
        pass: ByteArray,
        encrypt: Boolean = true,
        cipherTransformation: String,
    ): String? {
        return try {
            if (encrypt) {
                val salt = ByteArray(8)
                val (key, iv) = generateKeyAndIv(pass, salt)
                val cipher = Cipher.getInstance(cipherTransformation)
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                base64Encode(cipher.doFinal(data.encodeToByteArray()))
            } else {
                val parsed = tryParseJson<CryptoJson>(data)
                if (parsed?.ct != null && parsed.s != null) {
                    val salt = parsed.s.hexToByteArray()
                    val (key, derivedIv) = generateKeyAndIv(pass, salt)
                    val iv = parsed.iv?.hexToByteArray() ?: derivedIv
                    val cipher = Cipher.getInstance(cipherTransformation)
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
                    val decrypted = cipher.doFinal(base64DecodeArray(parsed.ct))
                    decrypted.decodeToString()
                } else {
                    val raw = base64DecodeArray(data)
                    val cipher = Cipher.getInstance(cipherTransformation)
                    val keyBytes = pass.copyOf(32)
                    val ivBytes = ByteArray(16)
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ivBytes))
                    cipher.doFinal(raw).decodeToString()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun cryptoAESHandler(
        data: String,
        pass: ByteArray,
        encrypt: Boolean = true,
        isSalted: Boolean = true,
    ): String? = cryptoAESHandler(data, pass, encrypt, "AES/CBC/PKCS5Padding")
}
