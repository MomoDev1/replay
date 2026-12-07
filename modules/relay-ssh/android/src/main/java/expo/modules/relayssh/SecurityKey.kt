package expo.modules.relayssh

import android.content.Context
import com.hierynomus.sshj.userauth.keyprovider.bcrypt.BCrypt
import com.yubico.yubikit.android.YubiKitManager
import com.yubico.yubikit.android.transport.usb.UsbYubiKeyDevice
import com.yubico.yubikit.android.transport.usb.UsbConfiguration
import com.yubico.yubikit.core.application.CommandState
import com.yubico.yubikit.core.fido.CtapException
import com.yubico.yubikit.core.fido.FidoConnection
import com.yubico.yubikit.fido.ctap.ClientPin
import com.yubico.yubikit.fido.ctap.Ctap2Session
import com.yubico.yubikit.fido.ctap.PinUvAuthProtocolV1
import com.yubico.yubikit.fido.ctap.PinUvAuthProtocolV2
import com.yubico.yubikit.fido.webauthn.AuthenticatorData
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AbstractAuthMethod
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.util.encoders.Base64
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// OpenSSH FIDO keys (`ssh-keygen -t ed25519-sk` / `ecdsa-sk`). The "private key" file holds no secret,
// only the credential id ("key handle") the YubiKey needs to rebuild the real key and sign with it.
// Format: PROTOCOL.u2f in the OpenSSH sources.

internal const val SK_ED25519 = "sk-ssh-ed25519@openssh.com"
internal const val SK_ECDSA = "sk-ecdsa-sha2-nistp256@openssh.com"
private const val FLAG_USER_PRESENCE = 0x01
private const val FLAG_USER_VERIFICATION = 0x04

class SkKey(
  val type: String,
  val publicBlob: ByteArray,
  val application: String,
  val flags: Int,
  val keyHandle: ByteArray,
)

/** Reads the key type of an openssh-key-v1 file without decrypting it; null for any other format. */
private fun openSshPublicType(pem: String): Pair<Buffer.PlainBuffer, String>? {
  val body = Regex("-----BEGIN OPENSSH PRIVATE KEY-----([\\s\\S]*?)-----END OPENSSH PRIVATE KEY-----").find(pem)?.groupValues?.get(1)
    ?: return null
  val data = runCatching { Base64.decode(body.replace(Regex("\\s"), "")) }.getOrNull() ?: return null
  val magic = "openssh-key-v1\u0000".toByteArray()
  if (data.size < magic.size || !data.copyOfRange(0, magic.size).contentEquals(magic)) return null
  val buf = Buffer.PlainBuffer(data.copyOfRange(magic.size, data.size))
  val peek = Buffer.PlainBuffer(buf)
  return runCatching {
    peek.readString(); peek.readString(); peek.readBytes() // cipher, kdf, kdf options
    if (peek.readUInt32AsInt() != 1) return null
    buf to Buffer.PlainBuffer(peek.readBytes()).readString()
  }.getOrNull()
}

/** Parses an `id_ed25519_sk` / `id_ecdsa_sk` file. Returns null if the file is not a FIDO key. */
fun parseSkKey(pem: String, passphrase: String?): SkKey? {
  val (buf, type) = openSshPublicType(pem) ?: return null
  if (!type.startsWith("sk-")) return null
  if (type != SK_ED25519 && type != SK_ECDSA) throw SshError("BAD_KEY", "Clé de sécurité « $type » non prise en charge")
  try {
    val cipher = buf.readString()
    val kdf = buf.readString()
    val kdfOptions = Buffer.PlainBuffer(buf.readBytes())
    buf.readUInt32AsInt()
    val publicBlob = buf.readBytes()
    var section = buf.readBytes()

    if (cipher != "none") {
      if (passphrase.isNullOrEmpty()) throw SshError("BAD_KEY", "Clé privée chiffrée : saisis sa phrase de passe")
      if (kdf != "bcrypt") throw SshError("BAD_KEY", "Clé privée illisible : dérivation « $kdf » non prise en charge")
      val (transform, keyLength) = when (cipher) {
        "aes128-ctr" -> "AES/CTR/NoPadding" to 16
        "aes192-ctr" -> "AES/CTR/NoPadding" to 24
        "aes256-ctr" -> "AES/CTR/NoPadding" to 32
        "aes256-cbc" -> "AES/CBC/NoPadding" to 32
        else -> throw SshError("BAD_KEY", "Clé privée illisible : chiffrement « $cipher » non pris en charge")
      }
      val salt = kdfOptions.readBytes()
      val rounds = kdfOptions.readUInt32AsInt()
      val derived = ByteArray(keyLength + 16)
      BCrypt().pbkdf(passphrase.toByteArray(), salt, rounds, derived)
      val c = Cipher.getInstance(transform)
      c.init(Cipher.DECRYPT_MODE, SecretKeySpec(derived, 0, keyLength, "AES"), IvParameterSpec(derived, keyLength, 16))
      section = c.doFinal(section)
    }

    val p = Buffer.PlainBuffer(section)
    if (p.readUInt32() != p.readUInt32()) {
      throw SshError("BAD_KEY", if (cipher == "none") "Clé privée illisible : données corrompues" else "Phrase de passe incorrecte")
    }
    if (p.readString() != type) throw SshError("BAD_KEY", "Clé privée illisible : type incohérent")
    if (type == SK_ECDSA) p.readString() // curve name
    p.readBytes() // public key (already in publicBlob)
    val application = p.readString()
    val flags = p.readByte().toInt() and 0xff
    val keyHandle = p.readBytes()
    return SkKey(type, publicBlob, application, flags, keyHandle)
  } catch (e: SshError) {
    throw e
  } catch (e: Exception) {
    throw SshError("BAD_KEY", "Clé de sécurité illisible : ${e.message}", e)
  }
}

/** What the YubiKey is waiting for, reported to JS so the connection screen can tell the user. */
typealias SkStatus = (state: String) -> Unit

/**
 * Signs `message` with the YubiKey plugged in over USB (CTAP2 getAssertion) and returns the SSH signature
 * blob (`string type, string sig, byte flags, uint32 counter`).
 */
fun signWithSecurityKey(context: Context, key: SkKey, message: ByteArray, timeoutMs: Long, status: SkStatus): ByteArray {
  if (key.flags and FLAG_USER_VERIFICATION != 0) {
    throw SshError("UNSUPPORTED", "Cette clé exige le code PIN de la YubiKey (créée avec -O verify-required), ce n’est pas encore pris en charge.")
  }
  val clientDataHash = MessageDigest.getInstance("SHA-256").digest(message)
  val assertion = withYubiKey(context, timeoutMs, status) { session, state ->
    session.getAssertions(
      key.application,
      clientDataHash,
      listOf(mapOf("type" to "public-key", "id" to key.keyHandle)),
      null,
      mapOf("up" to (key.flags and FLAG_USER_PRESENCE != 0)),
      null,
      null,
      state,
    ).first()
  }

  return skSignatureBlob(key.type, assertion.authenticatorData, assertion.signature)
}

/** SSH signature blob (`string type, string sig, byte flags, uint32 counter`) from a CTAP assertion. */
internal fun skSignatureBlob(type: String, authData: ByteArray, signature: ByteArray): ByteArray {
  // authenticatorData = rpIdHash (32) | flags (1) | signCount (4, big-endian) | …
  val flags = authData[32]
  val counter = Buffer.PlainBuffer(authData.copyOfRange(33, 37)).readUInt32()

  val sig = if (type == SK_ECDSA) {
    // CTAP returns an ASN.1 DER ECDSA signature; SSH wants two mpints.
    val seq = ASN1Sequence.getInstance(signature)
    Buffer.PlainBuffer()
      .putMPInt(ASN1Integer.getInstance(seq.getObjectAt(0)).positiveValue)
      .putMPInt(ASN1Integer.getInstance(seq.getObjectAt(1)).positiveValue)
      .compactData
  } else {
    signature
  }

  return Buffer.PlainBuffer()
    .putString(type)
    .putString(sig)
    .putByte(flags)
    .putUInt32(counter)
    .compactData
}

/** One YubiKey operation at a time: two CTAPHID channels talking to the key at once confuse each other. */
private val yubiKeyLock = Semaphore(1)

/** Attempts per operation: a fresh connection gets past a stale packet left on the key by an earlier exchange. */
private const val YUBIKEY_ATTEMPTS = 3

/**
 * Waits for a YubiKey over USB, runs [block] on its FIDO2 session and maps the usual failures to SshError.
 * [status] gets "insert" (waiting for the key), "touch" (key found, waiting for the touch) then "done".
 * Transport errors (e.g. "Wrong Channel ID": the key answered on another CTAPHID channel, left over from an
 * earlier exchange) are retried on a new connection; CTAP errors (wrong key, PIN…) are not.
 */
private fun <T> withYubiKey(context: Context, timeoutMs: Long, status: SkStatus, block: (Ctap2Session, CommandState) -> T): T {
  val deadline = System.currentTimeMillis() + timeoutMs
  fun remaining() = maxOf(1L, deadline - System.currentTimeMillis())
  if (!yubiKeyLock.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
    throw SshError("TIMEOUT", "La YubiKey est occupée par une autre opération, réessaie.")
  }
  val state = CommandState()
  val finished = AtomicBoolean(false)
  val manager = YubiKitManager(context)
  var worker: CompletableFuture<T>? = null
  try {
    status("insert")
    val found = CompletableFuture<UsbYubiKeyDevice>()
    manager.startUsbDiscovery(UsbConfiguration()) { device -> found.complete(device) }
    val device = try {
      found.get(remaining(), TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
      throw SshError("TIMEOUT", "YubiKey non détectée : branche-la en USB-C et accepte l’accès USB.")
    }
    status("touch")

    fun attempt(): T {
      var n = 1
      while (true) {
        try {
          return device.openConnection(FidoConnection::class.java).use { conn -> block(Ctap2Session(conn), state) }
        } catch (e: IOException) {
          if (n >= YUBIKEY_ATTEMPTS || finished.get()) throw e
          n++
          Thread.sleep(250)
        }
      }
    }
    val job = CompletableFuture.supplyAsync { attempt() }
    worker = job
    return try {
      job.get(remaining(), TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
      throw SshError("TIMEOUT", "YubiKey non touchée à temps.")
    }
  } catch (e: ExecutionException) {
    val cause = e.cause ?: e
    if (cause is SshError) throw cause
    throw when ((cause as? CtapException)?.ctapError) {
      CtapException.ERR_NO_CREDENTIALS -> SshError("AUTH_FAILED", "Cette YubiKey ne correspond pas à la clé enregistrée.", cause)
      CtapException.ERR_PUAT_REQUIRED -> SshError("PIN_REQUIRED", "Cette YubiKey demande son code PIN.", cause)
      CtapException.ERR_PIN_INVALID -> SshError("PIN_INVALID", "Code PIN de la YubiKey incorrect.", cause)
      CtapException.ERR_PIN_BLOCKED, CtapException.ERR_PIN_AUTH_BLOCKED ->
        SshError("PIN_BLOCKED", "Code PIN bloqué : débranche et rebranche la YubiKey (ou réinitialise-la si le PIN est bloqué définitivement).", cause)
      CtapException.ERR_OPERATION_DENIED, CtapException.ERR_ACTION_TIMEOUT, CtapException.ERR_USER_ACTION_TIMEOUT ->
        SshError("TIMEOUT", "YubiKey non touchée à temps.", cause)
      null -> if (cause is IOException) {
        SshError("SSH", "La communication USB avec la YubiKey a échoué (${cause.message}). Débranche-la, rebranche-la et réessaie.", cause)
      } else {
        SshError("SSH", "Erreur YubiKey : ${cause.message ?: cause.javaClass.simpleName}", cause)
      }
      else -> SshError("SSH", "Erreur YubiKey : ${cause.message ?: cause.javaClass.simpleName}", cause)
    }
  } finally {
    finished.set(true)
    state.cancel()
    // Let a cancelled operation end before the next one may talk to the key.
    runCatching { worker?.get(3, TimeUnit.SECONDS) }
    manager.stopUsbDiscovery()
    status("done")
    yubiKeyLock.release()
  }
}

internal const val SSH_APPLICATION = "ssh:"
internal const val COSE_EDDSA = -8
internal const val COSE_ES256 = -7

class GeneratedSkKey(val type: String, val privateKey: String, val publicKey: String, val publicBlob: ByteArray)

/**
 * Creates a new FIDO credential on the YubiKey, like `ssh-keygen -t ed25519-sk` (falls back to ecdsa-sk on
 * keys without Ed25519), and returns it as an OpenSSH sk private key file (which only holds the key handle).
 * [pin] is needed only when the YubiKey has a PIN and refuses to create a credential without it.
 */
fun generateSecurityKey(context: Context, comment: String, pin: String?, timeoutMs: Long, status: SkStatus): GeneratedSkKey {
  val clientDataHash = ByteArray(32).also { SecureRandom().nextBytes(it) }
  val cred = withYubiKey(context, timeoutMs, status) { session, state ->
    var pinUvAuthParam: ByteArray? = null
    var pinUvAuthProtocol: Int? = null
    if (!pin.isNullOrEmpty()) {
      val info = session.info
      if (info.options["clientPin"] != true) throw SshError("PIN_NOT_SET", "Cette YubiKey n’a pas de code PIN : laisse le champ vide.")
      val protocol = if (info.pinUvAuthProtocols.contains(2)) PinUvAuthProtocolV2() else PinUvAuthProtocolV1()
      val clientPin = ClientPin(session, protocol)
      val token = clientPin.getPinToken(pin.toCharArray(), ClientPin.PIN_PERMISSION_MC, SSH_APPLICATION)
      pinUvAuthParam = protocol.authenticate(token, clientDataHash)
      pinUvAuthProtocol = protocol.version
    }
    session.makeCredential(
      clientDataHash,
      mapOf("id" to SSH_APPLICATION, "name" to SSH_APPLICATION),
      mapOf("id" to ByteArray(32), "name" to "openssh", "displayName" to "openssh"),
      listOf(mapOf("type" to "public-key", "alg" to COSE_EDDSA), mapOf("type" to "public-key", "alg" to COSE_ES256)),
      null,
      null,
      mapOf("rk" to false),
      pinUvAuthParam,
      pinUvAuthProtocol,
      null,
      state,
    )
  }

  val attested = AuthenticatorData.parseFrom(ByteBuffer.wrap(cred.authenticatorData)).attestedCredentialData
    ?: throw SshError("SSH", "La YubiKey n’a pas renvoyé de clé")
  return skKeyFile(attested.cosePublicKey, attested.credentialId, comment, SecureRandom().nextInt())
}

/**
 * OpenSSH sk private key file (unencrypted openssh-key-v1, PROTOCOL.u2f) for a credential whose COSE public key
 * is [cose]. [check] is the random check value OpenSSH repeats at the start of the private section.
 */
internal fun skKeyFile(cose: Map<Int, *>, keyHandle: ByteArray, comment: String, check: Int): GeneratedSkKey {
  // Public part, in the order PROTOCOL.u2f puts it in both the public blob and the private section.
  val (type, keyFields) = when ((cose[3] as? Number)?.toInt()) {
    COSE_EDDSA -> SK_ED25519 to Buffer.PlainBuffer().putBytes(cose[-2] as ByteArray)
    COSE_ES256 -> SK_ECDSA to Buffer.PlainBuffer()
      .putString("nistp256")
      .putBytes(byteArrayOf(0x04) + (cose[-2] as ByteArray) + (cose[-3] as ByteArray))
    else -> throw SshError("BAD_KEY", "Algorithme de la YubiKey non pris en charge (${cose[3]})")
  }
  val publicBlob = Buffer.PlainBuffer().putString(type).putRawBytes(keyFields.compactData).putString(SSH_APPLICATION).compactData

  val section = Buffer.PlainBuffer()
    .putUInt32(check.toLong() and 0xffffffffL)
    .putUInt32(check.toLong() and 0xffffffffL)
    .putString(type)
    .putRawBytes(keyFields.compactData)
    .putString(SSH_APPLICATION)
    .putByte(FLAG_USER_PRESENCE.toByte())
    .putBytes(keyHandle)
    .putString("") // reserved
    .putString(comment)
  var pad = 1
  while (section.available() % 8 != 0) section.putByte((pad++).toByte())

  val file = Buffer.PlainBuffer()
    .putRawBytes("openssh-key-v1\u0000".toByteArray())
    .putString("none")
    .putString("none")
    .putString("")
    .putUInt32(1)
    .putBytes(publicBlob)
    .putBytes(section.compactData)
    .compactData
  val body = Base64.toBase64String(file).chunked(70).joinToString("\n")
  return GeneratedSkKey(
    type,
    "-----BEGIN OPENSSH PRIVATE KEY-----\n$body\n-----END OPENSSH PRIVATE KEY-----\n",
    "$type ${Base64.toBase64String(publicBlob)} $comment",
    publicBlob,
  )
}

/** `publickey` authentication whose signature comes from the YubiKey. Sends the signed request directly. */
class AuthSecurityKey(
  private val key: SkKey,
  private val sign: (ByteArray) -> ByteArray,
) : AbstractAuthMethod("publickey") {
  override fun buildReq(): SSHPacket {
    val req = super.buildReq()
      .putBoolean(true)
      .putString(key.type)
      .putString(key.publicBlob)
    val toSign = Buffer.PlainBuffer()
      .putString(params.transport.sessionID)
      .putBuffer(req)
      .compactData
    return req.putString(sign(toSign))
  }

  override fun handle(msg: Message, buf: SSHPacket) {
    if (msg == Message.USERAUTH_60) throw UserAuthException("Réponse inattendue du serveur")
    super.handle(msg, buf)
  }
}

fun skPublicKeyLine(key: SkKey) = "${key.type} ${Base64.toBase64String(key.publicBlob)}"
