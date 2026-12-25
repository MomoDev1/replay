package expo.modules.relayssh

import android.content.Context
import com.yubico.yubikit.android.YubiKitManager
import com.yubico.yubikit.android.transport.usb.UsbConfiguration
import com.yubico.yubikit.android.transport.usb.UsbYubiKeyDevice
import com.yubico.yubikit.core.application.CommandState
import com.yubico.yubikit.core.fido.FidoConnection
import com.yubico.yubikit.fido.ctap.ClientPin
import com.yubico.yubikit.fido.ctap.Ctap2Session
import com.yubico.yubikit.fido.ctap.PinUvAuthProtocolV1
import com.yubico.yubikit.fido.ctap.PinUvAuthProtocolV2
import com.yubico.yubikit.fido.webauthn.AuthenticatorData
import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

typealias SkStatus = (state: String) -> Unit

/**
 * Signs `message` with the YubiKey plugged in over USB and returns the SSH signature blob. Waits for the
 * key to be plugged in (YubiKit asks Android for USB access), then runs `skSign` on it.
 */
fun signWithSecurityKey(context: Context, key: SkKey, message: ByteArray, timeoutMs: Long, prompt: SkPrompt): ByteArray =
  withYubiKey(context, timeoutMs, { prompt.status(it) }, prompt::cancelPin) { session, state ->
    skSign(Ctap2Authenticator(session, state), key, message, prompt)
  }

/** One YubiKey operation at a time: two CTAPHID channels talking to the key at once confuse each other. */
private val yubiKeyLock = Semaphore(1)

/** Attempts per operation: a fresh connection gets past a stale packet left on the key by an earlier exchange. */
private const val YUBIKEY_ATTEMPTS = 3

/**
 * Waits for a YubiKey over USB, runs [block] on its FIDO2 session and maps the usual failures to SshError.
 * [status] gets "insert" (waiting for the key) then "done"; [block] reports "pin" and "touch" itself.
 * [onEnd] runs before waiting for [block] to stop, to unblock it if it is waiting for the user.
 * Transport errors (e.g. "Wrong Channel ID": the key answered on another CTAPHID channel, left over from an
 * earlier exchange) are retried on a new connection; CTAP errors (wrong key, PIN…) are not.
 */
private fun <T> withYubiKey(context: Context, timeoutMs: Long, status: SkStatus, onEnd: () -> Unit = {}, block: (Ctap2Session, CommandState) -> T): T {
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
      throw SshError("TIMEOUT", "Code PIN non saisi ou YubiKey non touchée à temps.")
    }
  } catch (e: ExecutionException) {
    throw skError(e.cause ?: e)
  } finally {
    finished.set(true)
    state.cancel()
    onEnd()
    // Let a cancelled operation end before the next one may talk to the key.
    runCatching { worker?.get(3, TimeUnit.SECONDS) }
    manager.stopUsbDiscovery()
    status("done")
    yubiKeyLock.release()
  }
}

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
    status("touch")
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
