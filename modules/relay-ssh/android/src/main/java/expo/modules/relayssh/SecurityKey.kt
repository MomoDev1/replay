package expo.modules.relayssh

import com.hierynomus.sshj.userauth.keyprovider.bcrypt.BCrypt
import com.yubico.yubikit.core.application.CommandState
import com.yubico.yubikit.core.fido.CtapException
import com.yubico.yubikit.fido.ctap.ClientPin
import com.yubico.yubikit.fido.ctap.Ctap2Session
import com.yubico.yubikit.fido.ctap.PinUvAuthProtocolV1
import com.yubico.yubikit.fido.ctap.PinUvAuthProtocolV2
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AbstractAuthMethod
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.util.encoders.Base64
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// OpenSSH FIDO keys (`ssh-keygen -t ed25519-sk` / `ecdsa-sk`). The "private key" file holds no secret,
// only the credential id ("key handle") the YubiKey needs to rebuild the real key and sign with it.
// Format: PROTOCOL.u2f in the OpenSSH sources.
//
// This file is plain JVM code (no Android API) so android-tests/ can run it against a real sshd;
// the USB part lives in YubiKeyUsb.kt.

const val SK_ED25519 = "sk-ssh-ed25519@openssh.com"
const val SK_ECDSA = "sk-ecdsa-sha2-nistp256@openssh.com"
internal const val SSH_APPLICATION = "ssh:"
internal const val COSE_EDDSA = -8
internal const val COSE_ES256 = -7
const val FLAG_USER_PRESENCE = 0x01
const val FLAG_USER_VERIFICATION = 0x04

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

fun skPublicKeyLine(key: SkKey) = "${key.type} ${Base64.toBase64String(key.publicBlob)}"

class GeneratedSkKey(val type: String, val privateKey: String, val publicKey: String, val publicBlob: ByteArray)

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

// MARK: - Talking to the authenticator

/** What a CTAP2 getAssertion returns: `authenticatorData` and the signature over `authData | clientDataHash`. */
class SkAssertion(val authenticatorData: ByteArray, val signature: ByteArray)

/** A PIN token, as the `pinUvAuthParam` / `pinUvAuthProtocol` pair getAssertion takes. */
class SkPinAuth(val protocol: Int, val authenticate: (ByteArray) -> ByteArray)

/** The CTAP2 calls a login needs, on one connection to the key. Errors are YubiKit `CtapException`s. */
interface SkAuthenticator {
  fun pinRetries(): Int?
  fun pinAuth(pin: String, rpId: String): SkPinAuth
  fun getAssertion(rpId: String, clientDataHash: ByteArray, keyHandle: ByteArray, userPresence: Boolean, pin: SkPinAuth?): SkAssertion
}

/** YubiKit implementation over a connected key. */
class Ctap2Authenticator(private val session: Ctap2Session, private val state: CommandState) : SkAuthenticator {
  private val protocol =
    if (session.cachedInfo.pinUvAuthProtocols.contains(PinUvAuthProtocolV2.VERSION)) PinUvAuthProtocolV2() else PinUvAuthProtocolV1()
  private val clientPin by lazy { ClientPin(session, protocol) }

  override fun pinRetries() = runCatching { clientPin.pinRetries.count }.getOrNull()

  override fun pinAuth(pin: String, rpId: String): SkPinAuth {
    val token = clientPin.getPinToken(pin.toCharArray(), ClientPin.PIN_PERMISSION_GA, rpId)
    return SkPinAuth(protocol.version) { protocol.authenticate(token, it) }
  }

  override fun getAssertion(rpId: String, clientDataHash: ByteArray, keyHandle: ByteArray, userPresence: Boolean, pin: SkPinAuth?): SkAssertion {
    val a = session.getAssertions(
      rpId,
      clientDataHash,
      listOf(mapOf("type" to "public-key", "id" to keyHandle)),
      null,
      mapOf("up" to userPresence),
      pin?.authenticate?.invoke(clientDataHash),
      pin?.protocol,
      state,
    ).first()
    return SkAssertion(a.authenticatorData, a.signature)
  }
}

/** Lets the YubiKey code talk to the user (via JS) while `authenticate` is blocked on the key. */
interface SkPrompt {
  /** `insert`, `pin`, `touch` or `done`. */
  fun status(state: String, extra: Map<String, Any?> = emptyMap())

  /** Asks the user for the YubiKey's FIDO PIN and blocks until it is typed; null if they cancel. */
  fun askPin(retries: Int?, wrong: Boolean): String?

  /** Unblocks a pending `askPin` (timeout or disconnect). */
  fun cancelPin()
}

/**
 * Gets the assertion for `clientDataHash`, asking for the PIN when the key was created with
 * `-O verify-required` or when the YubiKey itself demands one (alwaysUv). A wrong PIN is asked again.
 */
fun skAssert(auth: SkAuthenticator, key: SkKey, clientDataHash: ByteArray, prompt: SkPrompt): SkAssertion {
  val up = key.flags and FLAG_USER_PRESENCE != 0
  var needPin = key.flags and FLAG_USER_VERIFICATION != 0
  var wrongPin = false
  while (true) {
    var pin: SkPinAuth? = null
    if (needPin) {
      val typed = prompt.askPin(auth.pinRetries(), wrongPin) ?: throw SshError("AUTH_FAILED", "Saisie du code PIN annulée.")
      try {
        pin = auth.pinAuth(typed, key.application)
      } catch (e: CtapException) {
        if (e.ctapError != CtapException.ERR_PIN_INVALID) throw e
        wrongPin = true
        continue
      }
    }
    prompt.status("touch")
    try {
      return auth.getAssertion(key.application, clientDataHash, key.keyHandle, up, pin)
    } catch (e: CtapException) {
      // YubiKeys set to "always require UV" refuse an assertion without the PIN.
      if (needPin || e.ctapError != CtapException.ERR_PUAT_REQUIRED) throw e
      needPin = true
    }
  }
}

/** The SSH signature blob: `string type, string sig, byte flags, uint32 counter`. */
fun skSignatureBlob(key: SkKey, assertion: SkAssertion) = skSignatureBlob(key.type, assertion.authenticatorData, assertion.signature)

internal fun skSignatureBlob(type: String, authData: ByteArray, signature: ByteArray): ByteArray {
  // authenticatorData = rpIdHash (32) | flags (1) | signCount (4, big-endian) | …
  if (authData.size < 37) throw SshError("SSH", "Réponse de la YubiKey invalide")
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

/** Message shown to the user for an error from the key. */
fun skError(e: Throwable): SshError = when (e) {
  is SshError -> e
  is CtapException -> when (e.ctapError) {
    CtapException.ERR_NO_CREDENTIALS -> SshError("AUTH_FAILED", "Cette YubiKey ne correspond pas à la clé enregistrée.", e)
    CtapException.ERR_PUAT_REQUIRED -> SshError("PIN_REQUIRED", "Cette YubiKey demande son code PIN.", e)
    CtapException.ERR_PIN_INVALID -> SshError("PIN_INVALID", "Code PIN de la YubiKey incorrect.", e)
    CtapException.ERR_PIN_NOT_SET -> SshError("AUTH_FAILED", "Aucun code PIN n’est défini sur cette YubiKey (ykman fido access change-pin).", e)
    CtapException.ERR_PIN_BLOCKED -> SshError("AUTH_FAILED", "Code PIN de la YubiKey bloqué après trop d’erreurs. Seule une réinitialisation FIDO (qui efface ses clés) le débloque.", e)
    CtapException.ERR_PIN_AUTH_BLOCKED -> SshError("AUTH_FAILED", "Trop d’essais de code PIN : débranche puis rebranche la YubiKey avant de réessayer.", e)
    CtapException.ERR_OPERATION_DENIED, CtapException.ERR_KEEPALIVE_CANCEL,
    CtapException.ERR_ACTION_TIMEOUT, CtapException.ERR_USER_ACTION_TIMEOUT ->
      SshError("TIMEOUT", "YubiKey non touchée à temps.", e)
    else -> SshError("SSH", "Erreur YubiKey : ${e.message}", e)
  }
  is IOException ->
    SshError("SSH", "La communication USB avec la YubiKey a échoué (${e.message}). Débranche-la, rebranche-la et réessaie.", e)
  else -> SshError("SSH", "Erreur YubiKey : ${e.message ?: e.javaClass.simpleName}", e)
}

/** PIN requests waiting for the user, by session: `ask` blocks until `provide` (or `cancel`) is called. */
class PinBroker {
  private val pending = ConcurrentHashMap<String, CompletableFuture<String?>>()

  fun ask(id: String, timeoutMs: Long, announce: () -> Unit): String? {
    val request = CompletableFuture<String?>()
    pending.put(id, request)?.complete(null)
    announce()
    return try {
      request.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: Exception) {
      null
    } finally {
      pending.remove(id, request)
    }
  }

  /** Returns false if no PIN was being asked for this session. */
  fun provide(id: String, pin: String?): Boolean = pending.remove(id)?.complete(pin) ?: false

  fun cancel(id: String) {
    pending.remove(id)?.complete(null)
  }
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

/**
 * Signs an SSH message with `auth` (the whole login path minus USB): what the tests drive with a fake key.
 * Every failure comes out as an SshError with a message for the user, except transport errors (IOException):
 * YubiKeyUsb.kt retries those on a new connection.
 */
fun skSign(auth: SkAuthenticator, key: SkKey, message: ByteArray, prompt: SkPrompt): ByteArray {
  val clientDataHash = MessageDigest.getInstance("SHA-256").digest(message)
  return try {
    skSignatureBlob(key, skAssert(auth, key, clientDataHash, prompt))
  } catch (e: IOException) {
    throw e
  } catch (e: Exception) {
    throw skError(e)
  }
}
