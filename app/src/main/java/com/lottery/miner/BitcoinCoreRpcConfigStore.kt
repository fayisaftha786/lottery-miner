package com.lottery.miner

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores Bitcoin Core RPC credentials encrypted with an Android Keystore AES-GCM key.
 * The password/cookie is never written to SharedPreferences in plaintext.
 */
class BitcoinCoreRpcConfigStore(context: Context) {
    data class Config(val endpoint: String, val authMaterial: String)

    private val preferences = context.applicationContext.getSharedPreferences(
        "bitcoin_core_rpc_config_v1",
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun save(endpoint: String, username: String, password: String) {
        val normalizedEndpoint = endpoint.trim()
        require(normalizedEndpoint.startsWith("https://", ignoreCase = true) ||
            normalizedEndpoint.startsWith("http://localhost", ignoreCase = true) ||
            normalizedEndpoint.startsWith("http://127.0.0.1", ignoreCase = true) ||
            normalizedEndpoint.startsWith("http://[::1]", ignoreCase = true)
        ) { "Remote Bitcoin Core RPC must use HTTPS; plain HTTP is allowed only for loopback" }
        require(username.isNotBlank() && !username.contains(':')) { "RPC username is invalid" }
        require(password.isNotEmpty() && !password.contains('\n') && !password.contains('\r')) {
            "RPC password is empty or contains a line break"
        }

        val encrypted = encrypt("$username:$password")
        check(preferences.edit()
            .putString(KEY_ENDPOINT, normalizedEndpoint)
            .putString(KEY_AUTH, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .commit()) { "Could not save Bitcoin Core RPC settings" }
    }

    @Synchronized
    fun load(): Config? {
        val endpoint = preferences.getString(KEY_ENDPOINT, null)?.takeIf { it.isNotBlank() } ?: return null
        val encoded = preferences.getString(KEY_AUTH, null)?.takeIf { it.isNotBlank() } ?: return null
        val encrypted = try {
            Base64.decode(encoded, Base64.NO_WRAP)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("Saved Bitcoin Core credential data is damaged", failure)
        }
        val auth = decrypt(encrypted)
        require(auth.contains(':')) { "Saved Bitcoin Core authentication material is malformed" }
        return Config(endpoint, auth)
    }

    @Synchronized
    fun clear() {
        preferences.edit().clear().commit()
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(KEY_ALIAS)) keyStore.deleteEntry(KEY_ALIAS)
    }

    private fun encrypt(value: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return cipher.iv + ciphertext
    }

    private fun decrypt(value: ByteArray): String {
        require(value.size > GCM_IV_BYTES + GCM_TAG_BYTES) { "Saved Bitcoin Core credentials are truncated" }
        val iv = value.copyOfRange(0, GCM_IV_BYTES)
        val ciphertext = value.copyOfRange(GCM_IV_BYTES, value.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "LotteryMiner.BitcoinCoreRpc.AesGcm.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_ENDPOINT = "endpoint"
        private const val KEY_AUTH = "encrypted_auth"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    }
}
