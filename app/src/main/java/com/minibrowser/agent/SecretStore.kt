package com.minibrowser.agent

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 智能体 API Key 加密存储（对应桌面端 safeStorage / DPAPI）：
 * 使用 Android Keystore 生成的 AES-256-GCM 密钥加密后存 SharedPreferences。
 */
object SecretStore {
    private const val ALIAS = "mb_agent_api_key"
    private const val STORE = "AndroidKeyStore"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance(STORE).apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val iv = cipher.iv
            val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val all = ByteArray(iv.size + ct.size)
            System.arraycopy(iv, 0, all, 0, iv.size)
            System.arraycopy(ct, 0, all, iv.size, ct.size)
            "enc:" + Base64.encodeToString(all, Base64.NO_WRAP)
        } catch (e: Exception) {
            // Keystore 不可用时退回明文编码，保证功能可用（仍不直接落明文）
            "b64:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        }
    }

    fun decrypt(stored: String): String {
        if (stored.isEmpty()) return ""
        return try {
            when {
                stored.startsWith("enc:") -> {
                    val all = Base64.decode(stored.removePrefix("enc:"), Base64.NO_WRAP)
                    if (all.size < 13) return ""
                    val iv = all.copyOfRange(0, 12)
                    val ct = all.copyOfRange(12, all.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                    String(cipher.doFinal(ct), Charsets.UTF_8)
                }
                stored.startsWith("b64:") -> String(
                    Base64.decode(stored.removePrefix("b64:"), Base64.NO_WRAP), Charsets.UTF_8
                )
                else -> stored
            }
        } catch (e: Exception) {
            ""
        }
    }
}
