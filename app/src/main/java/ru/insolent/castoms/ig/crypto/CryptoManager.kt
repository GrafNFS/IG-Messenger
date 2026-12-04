package ru.insolent.castoms.ig.crypto

import android.content.Context
import android.util.Base64
import android.util.Log
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.insolent.castoms.ig.network.KeysUploadRequest
import ru.insolent.castoms.ig.network.NetworkClient
import ru.insolent.castoms.ig.utils.SessionManager

class CryptoManager(private val context: Context) {
    private val simpleCrypto = SimpleCryptoManager()
    private val keyStorage = KeyStorage(context)
    private val sessionManager = SessionManager(context)
    private val sodium = LazySodiumAndroid(SodiumAndroid())

    companion object { private const val TAG = "CryptoManager" }
    val deviceId: Int = sessionManager.getCryptoDeviceId()

    suspend fun ensureKeysUploaded(userId: String): Boolean = withContext(Dispatchers.IO) {
        try {
            if (!keyStorage.hasKeys()) {
                val identity = simpleCrypto.generateIdentityKeyPair()
                val preKey = simpleCrypto.generatePreKey()
                keyStorage.saveIdentityKeyPair(identity.publicKey.asBytes, identity.secretKey.asBytes)
                keyStorage.savePreKey(1, preKey.publicKey.asBytes, preKey.secretKey.asBytes)
                Log.i(TAG, "✅ Generated libsodium keys for device $deviceId")
            }
            uploadKeys(userId)
        } catch (e: Exception) { Log.e(TAG, "ensureKeysUploaded failed", e); false }
    }

    private suspend fun uploadKeys(userId: String): Boolean {
        val identityPublic = keyStorage.getIdentityPublic() ?: return false
        val preKeyPrivate = keyStorage.getPreKeyPrivate(1)
        val preKeyPublic = ByteArray(32)
        sodium.cryptoScalarMultBase(preKeyPublic, preKeyPrivate)

        val request = KeysUploadRequest(
            deviceId = deviceId.toString(), userId = userId,
            identityKey = Base64.encodeToString(identityPublic, Base64.NO_WRAP),
            preKey = Base64.encodeToString(preKeyPublic, Base64.NO_WRAP),
            preKeyId = 1, oneTimeKeys = emptyList(), registrationId = deviceId
        )
        return NetworkClient.apiService.uploadKeys(request).isSuccessful
    }

    suspend fun generateAndUploadKeys(userId: String): Boolean = ensureKeysUploaded(userId)
    suspend fun refillOneTimePreKeysIfNeeded(userId: String): Boolean = true
}
