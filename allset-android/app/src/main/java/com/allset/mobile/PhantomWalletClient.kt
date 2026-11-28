package com.allset.mobile

import android.app.Activity
import android.content.Intent
import android.net.Uri
import com.iwebpp.crypto.TweetNaclFast
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.math.BigInteger
import java.security.SecureRandom

/** Receives Phantom's allset://wallet redirect while MainActivity is singleTask. */
internal object PhantomRedirects {
    private val channel = Channel<Uri>(Channel.BUFFERED)

    fun deliver(uri: Uri?) {
        if (uri?.scheme == "allset" && uri.host == "wallet") channel.trySend(uri)
    }

    suspend fun next(): Uri = withTimeout(180_000) { channel.receive() }

    fun clearPending() {
        while (true) {
            if (channel.tryReceive().isFailure) break
        }
    }
}

/** Native Phantom deeplink client. Only the ephemeral dapp key is kept in memory. */
internal class PhantomWalletClient(private val activity: Activity) {
    private data class Session(
        val address: String,
        val token: String,
        val appKeyPair: TweetNaclFast.Box.KeyPair,
        val phantomEncryptionKey: ByteArray,
    )

    private val random = SecureRandom()
    private var session: Session? = null

    suspend fun connect(): String {
        val appKeyPair = TweetNaclFast.Box.keyPair()
        val appPublicKey = base58Encode(appKeyPair.publicKey)
        val redirect = "allset://wallet"
        val link = Uri.parse("https://phantom.com/ul/v1/connect").buildUpon()
            .appendQueryParameter("app_url", APP_URL)
            .appendQueryParameter("dapp_encryption_public_key", appPublicKey)
            .appendQueryParameter("redirect_link", redirect)
            .appendQueryParameter("cluster", "devnet")
            .build()
        val response = openPhantom(link)
        rejectIfError(response)
        val phantomKey = base58Decode(response.getQueryParameter("phantom_encryption_public_key")
            ?: throw IllegalStateException("Phantom did not provide an encryption key."))
        val nonce = base58Decode(response.getQueryParameter("nonce")
            ?: throw IllegalStateException("Phantom did not complete the connection handshake."))
        val encrypted = base58Decode(response.getQueryParameter("data")
            ?: throw IllegalStateException("The Phantom connection response is incomplete."))
        val clear = decrypt(encrypted, nonce, phantomKey, appKeyPair.secretKey)
        val body = JSONObject(clear)
        val address = body.getString("public_key")
        val token = body.getString("session")
        session = Session(address, token, appKeyPair, phantomKey)
        return address
    }

    suspend fun signMessage(message: String, expectedAddress: String): String {
        val current = currentSession(expectedAddress)
        val payload = JSONObject()
            .put("message", base58Encode(message.toByteArray(Charsets.UTF_8)))
            .put("session", current.token)
            .put("display", "utf8")
        val result = invokeEncrypted("signMessage", payload, current)
        return JSONObject(result).getString("signature")
    }

    suspend fun signTransaction(unsignedTransactionBase64: String, expectedAddress: String): String {
        val current = currentSession(expectedAddress)
        val unsigned = android.util.Base64.decode(unsignedTransactionBase64, android.util.Base64.DEFAULT)
        val payload = JSONObject()
            .put("transaction", base58Encode(unsigned))
            .put("session", current.token)
        val result = invokeEncrypted("signTransaction", payload, current)
        val signed = JSONObject(result).getString("transaction")
        val signedBytes = base58Decode(signed)
        return android.util.Base64.encodeToString(signedBytes, android.util.Base64.NO_WRAP)
    }

    private suspend fun currentSession(expectedAddress: String): Session {
        val current = session
        if (current == null || current.address != expectedAddress) {
            val connected = connect()
            if (connected != expectedAddress) {
                session = null
                throw IllegalStateException("The wallet connected in Phantom does not match the wallet linked to your AllSet account. Connect the correct wallet.")
            }
        }
        return checkNotNull(session)
    }

    private suspend fun invokeEncrypted(method: String, payload: JSONObject, current: Session): String {
        val nonce = ByteArray(TweetNaclFast.Box.nonceLength).also(random::nextBytes)
        val box = TweetNaclFast.Box(current.phantomEncryptionKey, current.appKeyPair.secretKey)
        val encrypted = box.box(payload.toString().toByteArray(Charsets.UTF_8), nonce)
            ?: throw IllegalStateException("The request could not be encrypted for Phantom.")
        val link = Uri.parse("https://phantom.com/ul/v1/$method").buildUpon()
            .appendQueryParameter("dapp_encryption_public_key", base58Encode(current.appKeyPair.publicKey))
            .appendQueryParameter("nonce", base58Encode(nonce))
            .appendQueryParameter("redirect_link", "allset://wallet")
            .appendQueryParameter("payload", base58Encode(encrypted))
            .build()
        val response = openPhantom(link)
        rejectIfError(response)
        val responseNonce = base58Decode(response.getQueryParameter("nonce")
            ?: throw IllegalStateException("The Phantom signature response is missing its nonce."))
        val responseData = base58Decode(response.getQueryParameter("data")
            ?: throw IllegalStateException("The Phantom signature response is incomplete."))
        return decrypt(responseData, responseNonce, current.phantomEncryptionKey, current.appKeyPair.secretKey)
    }

    private suspend fun openPhantom(link: Uri): Uri {
        PhantomRedirects.clearPending()
        withContext(Dispatchers.Main) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, link))
            } catch (error: Exception) {
                throw IllegalStateException("Could not open Phantom. Install the Phantom app on your phone and try again.", error)
            }
        }
        return PhantomRedirects.next()
    }

    private fun rejectIfError(uri: Uri) {
        val code = uri.getQueryParameter("errorCode") ?: return
        throw IllegalStateException("Phantom rejected the request ($code).")
    }

    private fun decrypt(ciphertext: ByteArray, nonce: ByteArray, peerKey: ByteArray, secretKey: ByteArray): String {
        val clear = TweetNaclFast.Box(peerKey, secretKey).open(ciphertext, nonce)
            ?: throw IllegalStateException("The Phantom response could not be decrypted.")
        return clear.toString(Charsets.UTF_8)
    }

    private companion object {
        const val APP_URL = "https://github.com/tabareksaa/allset"
        const val BASE58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

        fun base58Encode(bytes: ByteArray): String {
            if (bytes.isEmpty()) return ""
            val zeroCount = bytes.takeWhile { it == 0.toByte() }.size
            var number = BigInteger(1, bytes)
            val radix = BigInteger.valueOf(58)
            val out = StringBuilder()
            while (number.signum() > 0) {
                val division = number.divideAndRemainder(radix)
                out.append(BASE58_ALPHABET[division[1].toInt()])
                number = division[0]
            }
            repeat(zeroCount) { out.append('1') }
            return out.reverse().toString()
        }

        fun base58Decode(value: String): ByteArray {
            require(value.isNotEmpty()) { "Base58 value cannot be empty." }
            val zeroCount = value.takeWhile { it == '1' }.length
            var number = BigInteger.ZERO
            val radix = BigInteger.valueOf(58)
            value.forEach { character ->
                val digit = BASE58_ALPHABET.indexOf(character)
                require(digit >= 0) { "Invalid Base58 value." }
                number = number.multiply(radix).add(BigInteger.valueOf(digit.toLong()))
            }
            val bytes = number.toByteArray().let { if (it.size > 1 && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
            return ByteArray(zeroCount) + bytes
        }
    }
}
