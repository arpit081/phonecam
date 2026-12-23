package com.phonecam

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.os.ParcelFileDescriptor
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

private fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
private fun hex(data: ByteArray) = data.joinToString("") { "%02x".format(it) }

/** The secret in a pairing code, "phonecam:1:<32 bytes as base64url>", or null if it is something else. */
fun pairingSecret(code: String): ByteArray? = try {
    code.takeIf { it.startsWith("phonecam:1:") }?.let { Base64.getUrlDecoder().decode(it.substring(11)) }?.takeIf { it.size == 32 }
} catch (e: IllegalArgumentException) {
    null
}

/** Names a secret without giving it away. */
fun pairingId(secret: ByteArray) = hex(sha256(secret)).take(16)

/** Shows knowledge of the secret, for this certificate only, so that nobody in between can pass it on. */
fun pairingProof(secret: ByteArray, side: String, certificate: ByteArray): String =
    hex(Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }.doFinal(side.toByteArray() + sha256(certificate)))

/** The PCs that may use this phone. */
object Pairing {
    private fun pcs(context: Context) = context.getSharedPreferences("pcs", Context.MODE_PRIVATE)

    fun add(context: Context, code: String): Boolean {
        val secret = pairingSecret(code) ?: return false
        return pcs(context).edit().putString(pairingId(secret), code).commit()
    }

    fun secret(context: Context, id: String) = pcs(context).getString(id, null)?.let { pairingSecret(it) }
    fun count(context: Context) = pcs(context).all.size
    fun clear(context: Context) = pcs(context).edit().clear().apply()
}

/** Pairs over USB. Only adb can send this: the manifest demands a permission that apps cannot get. */
class PairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.getStringExtra("code")?.let { Pairing.add(context, it) }
        StreamService.onStatus?.invoke()
    }
}

/** Encrypts connections with a key that never leaves this phone's key store. The PC trusts it because of the proof. */
class Encryption {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val context: SSLContext
    val certificate: ByteArray

    init {
        if (!store.containsAlias("tls")) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder("tls", KeyProperties.PURPOSE_SIGN)
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .build())
            }.generateKeyPair()
        }
        certificate = store.getCertificate("tls").encoded
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, null) }
        context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
    }

    fun wrap(socket: Socket): SSLSocket =
        (context.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket).apply {
            useClientMode = false
            startHandshake()
        }
}

/** Whether the other side starts with encryption; PC apps before 1.2 do not. Leaves the data in place. */
fun startsEncrypted(socket: Socket): Boolean = ParcelFileDescriptor.fromSocket(socket).use {
    val data = StructPollfd().apply { fd = it.fileDescriptor; events = OsConstants.POLLIN.toShort() }
    if (Os.poll(arrayOf(data), 5000) == 0) return false
    val first = ByteArray(1)
    Os.recvfrom(it.fileDescriptor, first, 0, 1, OsConstants.MSG_PEEK, null) == 1 && first[0].toInt() == 0x16
}
