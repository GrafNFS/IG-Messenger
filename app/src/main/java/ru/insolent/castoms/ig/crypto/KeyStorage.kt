package ru.insolent.castoms.ig.crypto

import android.content.Context
import android.util.Base64
import ru.insolent.castoms.ig.utils.SessionManager

/**
 * Хранение libsodium ключей (X25519) в SecureKeyStore.
 * Ключи: identity (долгоживущий) + preKey (one-time, для shared secret).
 */
class KeyStorage(private val context: Context) {
    private val secureStore = SecureKeyStore(context)
    private val sessionManager = SessionManager(context)

    private fun prefix(): String {
        val userId = sessionManager.getUserId() ?: ""
        val deviceId = sessionManager.getCryptoDeviceId()
        return "${userId}_${deviceId}_"
    }

    // Identity keypair
    fun saveIdentityKeyPair(publicKey: ByteArray, privateKey: ByteArray) {
        val p = prefix()
        secureStore.putString("${p}libsodium_identity_public", Base64.encodeToString(publicKey, Base64.NO_WRAP))
        secureStore.putString("${p}libsodium_identity_private", Base64.encodeToString(privateKey, Base64.NO_WRAP))
    }

    fun getIdentityPublic(): ByteArray? {
        val b64 = secureStore.getString("${prefix()}libsodium_identity_public", null) ?: return null
        return Base64.decode(b64, Base64.NO_WRAP)
    }

    fun getIdentityPrivate(): ByteArray {
        val b64 = secureStore.getString("${prefix()}libsodium_identity_private", null)
            ?: throw IllegalStateException("Identity key not found")
        return Base64.decode(b64, Base64.NO_WRAP)
    }

    // PreKey (one-time)
    fun savePreKey(keyId: Int, publicKey: ByteArray, privateKey: ByteArray) {
        val p = prefix()
        secureStore.putString("${p}libsodium_prekey_${keyId}_public", Base64.encodeToString(publicKey, Base64.NO_WRAP))
        secureStore.putString("${p}libsodium_prekey_${keyId}_private", Base64.encodeToString(privateKey, Base64.NO_WRAP))
    }

    fun getPreKeyPrivate(keyId: Int): ByteArray {
        val b64 = secureStore.getString("${prefix()}libsodium_prekey_${keyId}_private", null)
            ?: throw IllegalStateException("PreKey $keyId not found")
        return Base64.decode(b64, Base64.NO_WRAP)
    }

    fun hasKeys(): Boolean {
        return secureStore.getString("${prefix()}libsodium_identity_public", null) != null
    }
}
