package com.fastvpn.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The core encrypts account data with a random 256-bit key. The key is kept
// wrapped by an AES-GCM key in the Android Keystore, which never leaves it.
object KeyVault {
    private const val TAG = "KeyVault"
    private const val ALIAS = "fastvpn_data_wrap"
    private const val PREFS = "vault"
    private const val ITEM = "data_key"

    @Synchronized
    fun dataKeyHex(context: Context): String? = try {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wrapped = prefs.getString(ITEM, null)
        val key = wrapped?.let { runCatching { unwrap(it) }.getOrNull() } ?: run {
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            prefs.edit().putString(ITEM, wrap(fresh)).apply()
            fresh
        }
        key.joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        // The core then derives a key of its own for this device.
        Log.w(TAG, "keystore unavailable", e)
        null
    }

    private fun wrapKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun wrap(plain: ByteArray): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrapKey())
        return Base64.encodeToString(c.iv + c.doFinal(plain), Base64.NO_WRAP)
    }

    private fun unwrap(text: String): ByteArray {
        val raw = Base64.decode(text, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrapKey(), GCMParameterSpec(128, raw, 0, 12))
        return c.doFinal(raw, 12, raw.size - 12)
    }
}
