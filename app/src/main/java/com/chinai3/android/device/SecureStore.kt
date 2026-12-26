package com.chinai3.android.device

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 锁屏密码的本地保险箱.
 *
 * The lock-screen PIN is the most sensitive thing this app can hold, so:
 *
 *  - it is encrypted with an AES-256-GCM key that lives in the **Android
 *    Keystore** and never leaves it (the key material is not exportable, not
 *    even to this process);
 *  - only the ciphertext + IV sit in SharedPreferences;
 *  - **the PIN never reaches the model.** The agent's tool takes no arguments and
 *    its return value never echoes the pin, so it cannot end up in a request to
 *    the provider or in the chat history.
 *
 * On a rooted device the key can still be used by an attacker with code execution,
 * so this is "protected at rest", not "unbreakable".
 */
object SecureStore {

    private const val TAG = "SecureStore"
    private const val PREF = "chinai3_secure"
    private const val FIELD_PIN = "lock_pin"
    private const val ALIAS = "chinai3.vault.v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        fun generate(bits: Int): SecretKey {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(bits)
                    .build(),
            )
            return gen.generateKey()
        }
        // 256 first; a few old devices only do 128.
        return runCatching { generate(256) }.getOrElse { generate(128) }
    }

    fun hasPin(ctx: Context): Boolean = !prefs(ctx).getString(FIELD_PIN, null).isNullOrBlank()

    fun putPin(ctx: Context, pin: String): Boolean {
        val clean = pin.trim()
        if (clean.isEmpty()) return false
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val body = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            val blob = cipher.iv + body
            prefs(ctx).edit()
                .putString(FIELD_PIN, Base64.encodeToString(blob, Base64.NO_WRAP))
                .apply()
            true
        }.onFailure { Log.w(TAG, "cannot store pin", it) }.getOrDefault(false)
    }

    fun getPin(ctx: Context): String? {
        val encoded = prefs(ctx).getString(FIELD_PIN, null) ?: return null
        if (encoded.isBlank()) return null
        return runCatching {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            val iv = blob.copyOfRange(0, 12)
            val body = blob.copyOfRange(12, blob.size)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        }.onFailure {
            // A re-generated key (factory reset, cleared credentials) makes old
            // ciphertext undecryptable; drop it rather than failing forever.
            Log.w(TAG, "cannot read pin, dropping it", it)
            clearPin(ctx)
        }.getOrNull()
    }

    fun clearPin(ctx: Context) {
        prefs(ctx).edit().remove(FIELD_PIN).apply()
    }
}
