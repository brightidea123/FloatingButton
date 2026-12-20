package com.example.floatingbutton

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
 * Encrypted storage for the Android lock-screen PIN used by [UnlockInjector].
 *
 * The PIN is encrypted with AES-256-GCM using a key that lives in the
 * Android Keystore (hardware-backed where available). The raw PIN and the
 * key never touch plain SharedPreferences, so a pulled prefs file or a
 * rooted-device readout yields only ciphertext. There is no fallback
 * default PIN anywhere in the code: a device without a stored PIN simply
 * skips the injection step.
 */
object SecurePinStore {

    private const val KEY_ALIAS = "fb_unlock_pin_key"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_LEN = 12

    /**
     * Stores the PIN encrypted. Returns false when the Keystore is
     * unavailable, in which case callers must not pretend the PIN is saved.
     */
    fun savePin(context: Context, pin: String): Boolean = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(pin.toByteArray())
        val prefs = context.getSharedPreferences(
            FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE
        )
        prefs.edit()
            .putString(KEY_PIN, ciphertextEncoded(iv, ciphertext))
            .remove(FloatingButtonApp.KEY_UNLOCK_PIN) // wipe any legacy plaintext
            .apply()
        true
    }.getOrElse { false }

    /**
     * The stored PIN, decrypted; null when nothing is stored or decryption
     * fails. Never returns a built-in default.
     */
    fun getPin(context: Context): String? = runCatching {
        val prefs = context.getSharedPreferences(
            FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE
        )
        val stored = prefs.getString(KEY_PIN, null) ?: return null
        val combined = Base64.decode(stored, Base64.NO_WRAP)
        if (combined.size <= GCM_IV_LEN) return null
        val iv = combined.copyOfRange(0, GCM_IV_LEN)
        val ciphertext = combined.copyOfRange(GCM_IV_LEN, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            getOrCreateKey(),
            GCMParameterSpec(GCM_TAG_BITS, iv)
        )
        String(cipher.doFinal(ciphertext))
    }.getOrNull()

    /** True when a usable PIN is stored (decryptable). */
    fun hasPin(context: Context): Boolean = getPin(context) != null

    private fun ciphertextEncoded(iv: ByteArray, ciphertext: ByteArray): String =
        Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    private const val KEY_PIN = "unlock_pin_encrypted"
}