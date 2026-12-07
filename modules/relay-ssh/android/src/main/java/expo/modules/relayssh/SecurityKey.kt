package expo.modules.relayssh

import android.content.Context
import android.util.Base64
import com.hierynomus.sshj.userauth.keyprovider.bcrypt.BCrypt
import com.yubico.yubikit.android.YubiKitManager
import com.yubico.yubikit.android.transport.usb.UsbConfiguration
import com.yubico.yubikit.core.application.CommandState
import com.yubico.yubikit.core.fido.CtapException
import com.yubico.yubikit.core.fido.FidoConnection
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
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// OpenSSH FIDO keys (`ssh-keygen -t ed25519-sk` / `ecdsa-sk`). The "private key" file holds no secret,
// only the credential id ("key handle") the YubiKey needs to rebuild the real key and sign with it.
// Format: PROTOCOL.u2f in the OpenSSH sources.

private const val SK_ED25519 = "sk-ssh-ed25519@openssh.com"
private const val SK_ECDSA = "sk-ecdsa-sha2-nistp256@openssh.com"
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
  val data = runCatching { Base64.decode(body.replace(Regex("\\s"), ""), Base64.DEFAULT) }.getOrNull() ?: return null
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

/** Lets the YubiKey code talk to the user (via JS) while `authenticate` is blocked on the key. */
interface SkPrompt {
  /** `insert`, `pin`, `touch` or `done`. */
  fun status(state: String, extra: Map<String, Any?> = emptyMap())

  /** Asks the user for the YubiKey's FIDO PIN and blocks until it is typed; null if they cancel. */
  fun askPin(retries: Int?, wrong: Boolean): String?

  /** Unblocks a pending `askPin` (timeout or disconnect). */
  fun cancelPin()
}

private fun ctapError(e: CtapException): SshError = when (e.ctapError) {
  CtapException.ERR_NO_CREDENTIALS -> SshError("AUTH_FAILED", "Cette YubiKey ne correspond pas à la clé enregistrée.", e)
  CtapException.ERR_PIN_NOT_SET -> SshError("AUTH_FAILED", "Aucun code PIN n’est défini sur cette YubiKey (ykman fido access change-pin).", e)
  CtapException.ERR_PIN_BLOCKED -> SshError("AUTH_FAILED", "Code PIN de la YubiKey bloqué après trop d’erreurs. Seule une réinitialisation FIDO (qui efface ses clés) le débloque.", e)
  CtapException.ERR_PIN_AUTH_BLOCKED -> SshError("AUTH_FAILED", "Trop d’essais de code PIN : débranche puis rebranche la YubiKey avant de réessayer.", e)
  CtapException.ERR_OPERATION_DENIED, CtapException.ERR_KEEPALIVE_CANCEL, CtapException.ERR_USER_ACTION_TIMEOUT ->
    SshError("TIMEOUT", "YubiKey non touchée à temps.", e)
  else -> SshError("SSH", "Erreur YubiKey : ${e.message}", e)
}

/**
 * Signs `message` with the YubiKey plugged in over USB (CTAP2 getAssertion) and returns the SSH signature
 * blob (`string type, string sig, byte flags, uint32 counter`). Asks for the PIN when the key was created
 * with `-O verify-required`, or when the YubiKey itself demands one.
 */
fun signWithSecurityKey(context: Context, key: SkKey, message: ByteArray, timeoutMs: Long, prompt: SkPrompt): ByteArray {
  val clientDataHash = MessageDigest.getInstance("SHA-256").digest(message)
  val allowList = listOf(mapOf("type" to "public-key", "id" to key.keyHandle))
  val options = mapOf("up" to (key.flags and FLAG_USER_PRESENCE != 0))
  val result = CompletableFuture<Ctap2Session.AssertionData>()
  val state = CommandState()
  val manager = YubiKitManager(context)
  prompt.status("insert")
  manager.startUsbDiscovery(UsbConfiguration()) { device ->
    if (result.isDone) return@startUsbDiscovery
    device.requestConnection(FidoConnection::class.java) { conn ->
      try {
        val session = Ctap2Session(conn.value)
        var needPin = key.flags and FLAG_USER_VERIFICATION != 0
        var wrongPin = false
        while (!result.isDone) {
          var pinUvAuthParam: ByteArray? = null
          var pinUvAuthProtocol: Int? = null
          if (needPin) {
            val protocol = if (session.cachedInfo.pinUvAuthProtocols.contains(PinUvAuthProtocolV2.VERSION)) PinUvAuthProtocolV2() else PinUvAuthProtocolV1()
            val clientPin = ClientPin(session, protocol)
            val retries = runCatching { clientPin.pinRetries.count }.getOrNull()
            val pin = prompt.askPin(retries, wrongPin) ?: throw SshError("AUTH_FAILED", "Saisie du code PIN annulée.")
            val token = try {
              clientPin.getPinToken(pin.toCharArray(), ClientPin.PIN_PERMISSION_GA, key.application)
            } catch (e: CtapException) {
              if (e.ctapError != CtapException.ERR_PIN_INVALID) throw e
              wrongPin = true
              continue
            }
            pinUvAuthParam = protocol.authenticate(token, clientDataHash)
            pinUvAuthProtocol = protocol.version
          }
          prompt.status("touch")
          try {
            val assertions = session.getAssertions(key.application, clientDataHash, allowList, null, options, pinUvAuthParam, pinUvAuthProtocol, state)
            result.complete(assertions.first())
          } catch (e: CtapException) {
            // YubiKeys set to "always require UV" refuse an assertion without the PIN.
            if (needPin || e.ctapError != CtapException.ERR_PUAT_REQUIRED) throw e
            needPin = true
          }
        }
      } catch (e: Throwable) {
        result.completeExceptionally(e)
      }
    }
  }

  val assertion = try {
    result.get(timeoutMs, TimeUnit.MILLISECONDS)
  } catch (e: TimeoutException) {
    state.cancel()
    prompt.cancelPin()
    throw SshError("TIMEOUT", "YubiKey non détectée, code PIN non saisi ou clé non touchée à temps.")
  } catch (e: ExecutionException) {
    throw when (val cause = e.cause ?: e) {
      is SshError -> cause
      is CtapException -> ctapError(cause)
      else -> SshError("SSH", "Erreur YubiKey : ${cause.message ?: cause.javaClass.simpleName}", cause)
    }
  } finally {
    manager.stopUsbDiscovery()
    prompt.status("done")
  }

  // authenticatorData = rpIdHash (32) | flags (1) | signCount (4, big-endian) | …
  val authData = assertion.authenticatorData
  val flags = authData[32]
  val counter = Buffer.PlainBuffer(authData.copyOfRange(33, 37)).readUInt32()

  val sig = if (key.type == SK_ECDSA) {
    // CTAP returns an ASN.1 DER ECDSA signature; SSH wants two mpints.
    val seq = ASN1Sequence.getInstance(assertion.signature)
    Buffer.PlainBuffer()
      .putMPInt(ASN1Integer.getInstance(seq.getObjectAt(0)).positiveValue)
      .putMPInt(ASN1Integer.getInstance(seq.getObjectAt(1)).positiveValue)
      .compactData
  } else {
    assertion.signature
  }

  return Buffer.PlainBuffer()
    .putString(key.type)
    .putString(sig)
    .putByte(flags)
    .putUInt32(counter)
    .compactData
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

fun skPublicKeyLine(key: SkKey) = "${key.type} ${Base64.encodeToString(key.publicBlob, Base64.NO_WRAP)}"
