package expo.modules.relayssh

import android.content.Context
import com.yubico.yubikit.android.YubiKitManager
import com.yubico.yubikit.android.transport.usb.UsbConfiguration
import com.yubico.yubikit.core.application.CommandState
import com.yubico.yubikit.core.fido.FidoConnection
import com.yubico.yubikit.fido.ctap.Ctap2Session
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Signs `message` with the YubiKey plugged in over USB and returns the SSH signature blob. Waits for the
 * key to be plugged in (YubiKit asks Android for USB access), then runs `skSign` on it.
 */
fun signWithSecurityKey(context: Context, key: SkKey, message: ByteArray, timeoutMs: Long, prompt: SkPrompt): ByteArray {
  val result = CompletableFuture<ByteArray>()
  val state = CommandState()
  val manager = YubiKitManager(context)
  prompt.status("insert")
  manager.startUsbDiscovery(UsbConfiguration()) { device ->
    if (result.isDone) return@startUsbDiscovery
    device.requestConnection(FidoConnection::class.java) { conn ->
      try {
        result.complete(skSign(Ctap2Authenticator(Ctap2Session(conn.value), state), key, message, prompt))
      } catch (e: Throwable) {
        result.completeExceptionally(e)
      }
    }
  }

  return try {
    result.get(timeoutMs, TimeUnit.MILLISECONDS)
  } catch (e: TimeoutException) {
    state.cancel()
    prompt.cancelPin()
    throw SshError("TIMEOUT", "YubiKey non détectée, code PIN non saisi ou clé non touchée à temps.")
  } catch (e: ExecutionException) {
    throw skError(e.cause ?: e)
  } finally {
    manager.stopUsbDiscovery()
    prompt.status("done")
  }
}
