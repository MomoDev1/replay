package expo.modules.relayssh

import android.content.Context
import android.util.Base64
import com.hierynomus.sshj.userauth.keyprovider.bcrypt.BCrypt
import com.yubico.yubikit.android.YubiKitManager
import com.yubico.yubikit.android.transport.usb.UsbConfiguration
import com.yubico.yubikit.core.application.CommandState
import com.yubico.yubikit.core.fido.CtapException
import com.yubico.yubikit.core.fido.FidoConnection
import com.yubico.yubikit.fido.ctap.Ctap2Session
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
  val result = CompletableFuture<Ctap2Session.AssertionData>()
  val state = CommandState()
  val manager = YubiKitManager(context)
  status("insert")
  manager.startUsbDiscovery(UsbConfiguration()) { device ->
    if (result.isDone) return@startUsbDiscovery
    device.requestConnection(FidoConnection::class.java) { conn ->
      try {
        val session = Ctap2Session(conn.value)
        status("touch")
        val assertions = session.getAssertions(
          key.application,
          clientDataHash,
          listOf(mapOf("type" to "public-key", "id" to key.keyHandle)),
          null,
          mapOf("up" to (key.flags and FLAG_USER_PRESENCE != 0)),
          null,
          null,
          state,
        )
        result.complete(assertions.first())
      } catch (e: Throwable) {
        result.completeExceptionally(e)
      }
    }
  }

  val assertion = try {
    result.get(timeoutMs, TimeUnit.MILLISECONDS)
  } catch (e: TimeoutException) {
    state.cancel()
    throw SshError("TIMEOUT", "YubiKey non détectée ou non touchée à temps.")
  } catch (e: ExecutionException) {
    val cause = e.cause ?: e
    throw when {
      cause is CtapException && cause.ctapError == CtapException.ERR_NO_CREDENTIALS ->
        SshError("AUTH_FAILED", "Cette YubiKey ne correspond pas à la clé enregistrée.", cause)
      else -> SshError("SSH", "Erreur YubiKey : ${cause.message ?: cause.javaClass.simpleName}", cause)
    }
  } finally {
    manager.stopUsbDiscovery()
    status("done")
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
