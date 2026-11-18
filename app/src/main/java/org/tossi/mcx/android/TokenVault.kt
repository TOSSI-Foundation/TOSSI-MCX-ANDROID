// SPDX-FileCopyrightText: 2026 TOSSI Foundation
// SPDX-License-Identifier: Apache-2.0

package org.tossi.mcx.android

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import org.json.JSONObject
import java.security.KeyStore
import java.security.ProviderException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the signed-in [Session] across app restarts: AES-256-GCM under a non-exportable AndroidKeyStore key
 * (StrongBox when the device has one), ciphertext and IV in app-private preferences. The password is never stored.
 * Any decryption failure (key invalidated, data tampered, restored from another device) clears the vault.
 * Call off the main thread: key store operations can be slow.
 */
class TokenVault(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @SuppressLint("ApplySharedPref") // on an I/O thread, and the session must be on disk before the service reads it
    @Synchronized
    fun save(session: Session) {
        val plain = JSONObject()
            .put("accessToken", session.accessToken)
            .put("expiresAt", session.expiresAtMillis)
            .put("mcpttId", session.mcpttId)
            .apply { session.refreshToken?.let { put("refreshToken", it) } }
            .toString()
            .toByteArray(Charsets.UTF_8)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key()) // the key store picks a fresh random IV
            cipher.updateAAD(AAD)
            val sealed = cipher.doFinal(plain)
            val b64 = Base64.getEncoder()
            prefs.edit()
                .putString(KEY_IV, b64.encodeToString(cipher.iv))
                .putString(KEY_DATA, b64.encodeToString(sealed))
                .commit()
        } finally {
            plain.fill(0)
        }
    }

    /** The stored session if it is still valid for at least [EXPIRY_MARGIN_MS]; otherwise clears and returns null. */
    @Synchronized
    fun load(nowMillis: Long = System.currentTimeMillis()): Session? {
        val iv = prefs.getString(KEY_IV, null) ?: return null
        val data = prefs.getString(KEY_DATA, null) ?: return null
        val session = try {
            val b64 = Base64.getDecoder()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, b64.decode(iv)))
            cipher.updateAAD(AAD)
            val plain = cipher.doFinal(b64.decode(data))
            try {
                val o = JSONObject(String(plain, Charsets.UTF_8))
                Session(
                    o.getString("accessToken"), o.getLong("expiresAt"), o.getString("mcpttId"),
                    o.optString("refreshToken").takeIf { it.isNotEmpty() },
                )
            } finally {
                plain.fill(0)
            }
        } catch (e: Exception) {
            AppLog.failure("vault unreadable, cleared", e)
            clear()
            return null
        }
        // an expired access token is still good for a renewal when there is a refresh token; the IdMS decides
        if (!session.isValid(nowMillis, EXPIRY_MARGIN_MS) && !session.renewable) {
            AppLog.info("vault session expired, cleared")
            clear()
            return null
        }
        return session
    }

    /** Forgets the session (the remembered username stays: it is not a secret). */
    @SuppressLint("ApplySharedPref") // a sign-out must not leave the token behind if the process dies right after
    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY_IV).remove(KEY_DATA).commit()
    }

    /** The last username that signed in, to pre-fill the form; not a secret, never the password. */
    var lastUsername: String
        @Synchronized get() = prefs.getString(KEY_USER, null).orEmpty()
        @Synchronized set(value) {
            prefs.edit().putString(KEY_USER, value.take(MAX_USER)).apply()
        }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return try {
            generate(strongBox = true)
        } catch (e: StrongBoxUnavailableException) {
            generate(strongBox = false)
        } catch (e: ProviderException) { // some StrongBox chips fail the generation itself: the TEE key is still non-exportable
            AppLog.failure("strongbox key refused, using the TEE", e)
            generate(strongBox = false)
        }
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setIsStrongBoxBacked(strongBox)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val ALIAS = "tossi-mcx-token"
        const val EXPIRY_MARGIN_MS = 60_000L
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private const val PREFS = "tossi-mcx-vault"
        private const val KEY_IV = "iv"
        private const val KEY_DATA = "session"
        private const val KEY_USER = "username"
        private const val MAX_USER = 128
        private val AAD = "tossi-mcx-session-v1".toByteArray(Charsets.US_ASCII)
    }
}
