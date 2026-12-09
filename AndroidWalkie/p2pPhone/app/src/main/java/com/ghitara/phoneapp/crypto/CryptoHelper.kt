package com.ghitara.phoneapp.crypto

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class CryptoHelper(password: String) {
    private val keySpec: SecretKeySpec
    private val random = SecureRandom()

    init {
        val digest = MessageDigest.getInstance("SHA-256")
        val keyBytes = digest.digest(password.toByteArray(Charsets.UTF_8))
        keySpec = SecretKeySpec(keyBytes, "AES")
    }

    fun encrypt(plainBytes: ByteArray): ByteArray {
        val iv = ByteArray(12)
        random.nextBytes(iv)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        val cipherText = cipher.doFinal(plainBytes)
        return iv + cipherText
    }

    fun decrypt(payload: ByteArray): ByteArray? {
        if (payload.size <= 12) return null
        return try {
            val iv = payload.copyOfRange(0, 12)
            val cipherText = payload.copyOfRange(12, payload.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
            cipher.doFinal(cipherText)
        } catch (_: Exception) {
            null
        }
    }
}
