package ru.insolent.castoms.ig.crypto

import android.util.Base64
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import com.goterl.lazysodium.interfaces.SecretBox
import com.goterl.lazysodium.utils.KeyPair
import java.security.SecureRandom

class SimpleCryptoManager {
    private val sodium = LazySodiumAndroid(SodiumAndroid())
    private val random = SecureRandom()

    fun generateIdentityKeyPair(): KeyPair = sodium.cryptoBoxKeypair()

    fun generatePreKey(): KeyPair = sodium.cryptoBoxKeypair()

    fun computeSharedSecret(myPrivateKey: ByteArray, theirPublicKey: ByteArray): ByteArray {
        val sharedSecret = ByteArray(SecretBox.KEYBYTES)
        sodium.cryptoScalarMult(sharedSecret, myPrivateKey, theirPublicKey)
        return sharedSecret
    }

    fun encrypt(sharedSecret: ByteArray, plaintext: String): String {
        val nonce = ByteArray(SecretBox.NONCEBYTES)
        random.nextBytes(nonce)
        val plaintextBytes = plaintext.toByteArray(Charsets.UTF_8)
        val ciphertext = ByteArray(plaintextBytes.size + SecretBox.MACBYTES)
        sodium.cryptoSecretBoxEasy(ciphertext, plaintextBytes, plaintextBytes.size.toLong(), nonce, sharedSecret)
        return Base64.encodeToString(nonce + ciphertext, Base64.NO_WRAP)
    }

    fun decrypt(sharedSecret: ByteArray, encrypted: String): String {
        val combined = Base64.decode(encrypted, Base64.NO_WRAP)
        val nonce = combined.copyOfRange(0, SecretBox.NONCEBYTES)
        val ciphertext = combined.copyOfRange(SecretBox.NONCEBYTES, combined.size)
        val plaintext = ByteArray(ciphertext.size - SecretBox.MACBYTES)
        sodium.cryptoSecretBoxOpenEasy(plaintext, ciphertext, ciphertext.size.toLong(), nonce, sharedSecret)
        return String(plaintext, Charsets.UTF_8)
    }
}