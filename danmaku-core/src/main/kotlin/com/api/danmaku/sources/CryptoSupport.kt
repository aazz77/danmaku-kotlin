package com.api.danmaku.sources

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Shared crypto helpers for provider ports (migu / renren / hanjutv / leshi / maiduidui).
 * Mirrors the small hand-rolled AES/HMAC helpers used by huangxd-/danmu_api,
 * but delegates to javax.crypto which is available on JVM and Android.
 */
internal object CryptoSupport {
    private val random = SecureRandom()

    fun md5(input: String): String = md5(input.toByteArray(Charsets.UTF_8))

    fun md5(input: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(input)
        val sb = StringBuilder(32)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    fun hmacSha256Base64(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(Charsets.UTF_8)))
    }

    fun aesEcbDecryptNoPadding(cipher: ByteArray, key: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(cipher)
    }

    fun aesEcbDecryptPkcs7(cipher: ByteArray, key: ByteArray): ByteArray =
        stripPkcs7(aesEcbDecryptNoPadding(cipher, key))

    fun stripPkcs7(data: ByteArray): ByteArray {
        if (data.isEmpty()) throw IllegalArgumentException("Invalid padding")
        val pad = data[data.size - 1].toInt() and 0xFF
        if (pad < 1 || pad > 16 || pad > data.size) throw IllegalArgumentException("Invalid padding")
        for (i in data.size - pad until data.size) {
            if ((data[i].toInt() and 0xFF) != pad) throw IllegalArgumentException("Invalid padding")
        }
        return data.copyOfRange(0, data.size - pad)
    }

    fun aesCbcEncryptPkcs7ToBase64(plainText: String, key: ByteArray, iv: ByteArray): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return Base64.getEncoder().encodeToString(c.doFinal(plainText.toByteArray(Charsets.UTF_8)))
    }

    fun aesCbcDecryptNoPadding(cipher: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(cipher)
    }

    fun base64Decode(text: String): ByteArray = Base64.getDecoder().decode(text)

    fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray =
        Base64.getUrlDecoder().decode(text)

    fun randomBytes(length: Int): ByteArray {
        val out = ByteArray(length)
        random.nextBytes(out)
        return out
    }

    fun randomInt(maxExclusive: Int): Int =
        if (maxExclusive <= 0) 0 else (java.math.BigInteger.valueOf(maxExclusive.toLong())).let {
            java.math.BigInteger(32, random).mod(it).toInt()
        }

    fun randomFrom(chars: String, length: Int): String {
        val sb = StringBuilder(length)
        repeat(length) { sb.append(chars[randomInt(chars.length)]) }
        return sb.toString()
    }
}
