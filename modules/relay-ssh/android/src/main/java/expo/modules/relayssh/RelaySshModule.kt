package expo.modules.relayssh

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Security
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

class SshError(code: String, message: String, cause: Throwable? = null) : CodedException(code, message, cause)

class ConnectOptions : Record {
  @Field val host: String = ""
  @Field val port: Int = 22
  @Field val knownFingerprint: String? = null
  @Field val timeoutMs: Int = 15000
}

class AuthOptions : Record {
  @Field val user: String = ""
  @Field val password: String? = null
  @Field val privateKey: String? = null
  @Field val passphrase: String? = null
}

private class Conn(val client: SSHClient) {
  var session: Session? = null
  @Volatile var shell: Session.Shell? = null

  /** LC_CTYPE for the shell; null = the server's own. */
  @Volatile var locale: String? = null

  /** Last keystroke, output or command, for the idle timeout. */
  @Volatile var lastActivity = SystemClock.elapsedRealtime()
  fun touch() { lastActivity = SystemClock.elapsedRealtime() }
}

private fun sha256Fingerprint(blob: ByteArray): String {
  val digest = MessageDigest.getInstance("SHA-256").digest(blob)
  return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
}

private fun fingerprint(key: PublicKey): String = sha256Fingerprint(Buffer.PlainBuffer().putPublicKey(key).compactData)

private fun pem(label: String, data: ByteArray): String {
  val body = Base64.encodeToString(data, Base64.NO_WRAP).chunked(70).joinToString("\n")
  return "-----BEGIN $label-----\n$body\n-----END $label-----\n"
}

private const val MAX_EXEC_OUTPUT = 2 * 1024 * 1024

// Reads the whole stream but keeps at most MAX_EXEC_OUTPUT bytes, so a huge diff can't exhaust memory.
private fun readCapped(input: InputStream): ByteArray {
  val out = ByteArrayOutputStream()
  val buf = ByteArray(8192)
  while (true) {
    val n = input.read(buf)
    if (n < 0) break
    val room = MAX_EXEC_OUTPUT - out.size()
    if (room > 0) out.write(buf, 0, minOf(n, room))
  }
  return out.toByteArray()
}

private fun mapError(e: Throwable, host: String, port: Int): SshError = when (e) {
  is SshError -> e
  is UnknownHostException -> SshError("DNS", "Hôte introuvable : $host", e)
  is SocketTimeoutException, is NoRouteToHostException -> SshError("TIMEOUT", "ssh: connect to host $host port $port: Connection timed out", e)
  is ConnectException ->
    if (e.message?.contains("refused", true) == true) SshError("REFUSED", "ssh: connect to host $host port $port: Connection refused", e)
    else SshError("TIMEOUT", "ssh: connect to host $host port $port: ${e.message}", e)
  is UserAuthException -> SshError("AUTH_FAILED", "Authentification refusée", e)
  else -> SshError("SSH", e.message ?: e.javaClass.simpleName, e)
}

class RelaySshModule : Module() {
  private val conns = ConcurrentHashMap<String, Conn>()
  // YubiKey PIN requests waiting for `providePin`.
  private val pins = PinBroker()
  private val local = ConcurrentHashMap<String, Process>()

  // JS timers stop while the app is in the background, so the idle timeout is enforced here. 0 = never.
  @Volatile private var idleTimeoutMs = 0L
  private var idleChecker: ScheduledExecutorService? = null

  private fun closeIdle() {
    val limit = idleTimeoutMs
    if (limit <= 0) return
    val now = SystemClock.elapsedRealtime()
    conns.filterValues { it.shell != null && now - it.lastActivity >= limit }
      .keys.forEach { close(it, "Déconnexion automatique après inactivité") }
  }

  private var serviceContext: Context? = null

  /** Runs the foreground service while at least one shell is open. */
  @Synchronized private fun updateKeepAlive() {
    // Kept because reactContext may already be gone in OnDestroy, where the service must still be stopped.
    val context = appContext.reactContext?.applicationContext?.also { serviceContext = it } ?: serviceContext ?: return
    SshKeepAliveService.update(context, conns.values.count { it.shell != null })
  }

  private fun conn(id: String) = conns[id] ?: throw SshError("NO_SESSION", "Session inconnue : $id")

  private fun close(id: String, reason: String?) {
    pins.cancel(id)
    val c = conns.remove(id) ?: return
    runCatching { c.shell?.close() }
    runCatching { c.session?.close() }
    runCatching { c.client.disconnect() }
    updateKeepAlive()
    sendEvent("onClose", mapOf("sessionId" to id, "reason" to reason))
  }

  override fun definition() = ModuleDefinition {
    Name("RelaySsh")

    Events("onData", "onClose", "onSecurityKey")

    OnCreate {
      // Android ships a stripped-down "BC" provider; replace it with the full one so ed25519 / curve25519 work.
      Security.removeProvider("BC")
      Security.insertProviderAt(BouncyCastleProvider(), 1)
      idleChecker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-ssh-idle").apply { isDaemon = true } }
        .apply { scheduleWithFixedDelay({ runCatching { closeIdle() } }, 30, 30, TimeUnit.SECONDS) }
    }

    OnDestroy {
      idleChecker?.shutdownNow()
      conns.keys.toList().forEach { close(it, null) }
      local.values.forEach { runCatching { it.destroyForcibly() } }
      local.clear()
    }

    // Opens the transport and returns the host key fingerprint. Credentials are only sent by `authenticate`,
    // so the caller can ask the user to trust an unknown fingerprint first.
    AsyncFunction("connect") Coroutine { opts: ConnectOptions ->
      withContext(Dispatchers.IO) {
        var seen: String? = null
        val client = SSHClient(DefaultConfig())
        client.connectTimeout = opts.timeoutMs
        client.addHostKeyVerifier(object : HostKeyVerifier {
          override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            seen = fingerprint(key)
            return opts.knownFingerprint == null || opts.knownFingerprint == seen
          }

          override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
        })
        // Must be set before connect(): sshj only starts its keep-alive thread there, and only if it is enabled.
        client.connection.keepAlive.keepAliveInterval = 30
        val started = System.nanoTime()
        try {
          client.connect(opts.host, opts.port)
        } catch (e: TransportException) {
          runCatching { client.disconnect() }
          if (seen != null && opts.knownFingerprint != null && seen != opts.knownFingerprint) {
            throw SshError("HOST_KEY_MISMATCH", "L’empreinte du serveur a changé : $seen", e)
          }
          throw mapError(e, opts.host, opts.port)
        } catch (e: Exception) {
          runCatching { client.disconnect() }
          throw mapError(e, opts.host, opts.port)
        }
        val id = UUID.randomUUID().toString()
        conns[id] = Conn(client)
        mapOf(
          "sessionId" to id,
          "fingerprint" to seen,
          "latencyMs" to (System.nanoTime() - started) / 1_000_000,
        )
      }
    }

    AsyncFunction("authenticate") Coroutine { id: String, opts: AuthOptions ->
      withContext(Dispatchers.IO) {
        val c = conn(id)
        try {
          val sk = opts.privateKey?.let { parseSkKey(it, opts.passphrase) }
          if (sk != null) {
            // FIDO key (YubiKey): the signature is made by the key itself, which the user plugs in and touches.
            val context = appContext.reactContext ?: throw SshError("SSH", "Contexte Android indisponible")
            // Room to plug the key in, type the PIN and touch it (OpenSSH's LoginGraceTime is 120 s).
            val waitMs = 110_000L
            c.client.transport.timeoutMs = maxOf(c.client.transport.timeoutMs, waitMs.toInt())
            val prompt = object : SkPrompt {
              override fun status(state: String, extra: Map<String, Any?>) {
                sendEvent("onSecurityKey", mapOf("sessionId" to id, "state" to state) + extra)
              }

              override fun askPin(retries: Int?, wrong: Boolean) =
                pins.ask(id, waitMs) { status("pin", mapOf("retries" to retries, "wrongPin" to wrong)) }

              override fun cancelPin() = pins.cancel(id)
            }
            c.client.auth(opts.user, AuthSecurityKey(sk) { data -> signWithSecurityKey(context, sk, data, waitMs, prompt) })
          } else if (opts.privateKey != null) {
            val finder = opts.passphrase?.let { p ->
              object : PasswordFinder {
                override fun reqPassword(resource: Resource<*>?) = p.toCharArray()
                override fun shouldRetry(resource: Resource<*>?) = false
              }
            }
            c.client.authPublickey(opts.user, c.client.loadKeys(opts.privateKey, null, finder))
          } else {
            c.client.authPassword(opts.user, opts.password ?: "")
          }
        } catch (e: Exception) {
          close(id, null)
          throw mapError(e, "", 0)
        }
      }
    }

    // Answers an `onSecurityKey` "pin" event; null cancels the login.
    Function("providePin") { id: String, pin: String? ->
      pins.provide(id, pin)
      Unit
    }

    // Closes shells left without any activity for `minutes`; null = never.
    Function("setIdleTimeout") { minutes: Int? ->
      idleTimeoutMs = (minutes ?: 0) * 60_000L
    }

    // LC_CTYPE for the next startShell.
    Function("setShellLocale") { id: String, locale: String ->
      conn(id).locale = locale
      Unit
    }

    AsyncFunction("startShell") Coroutine { id: String, cols: Int, rows: Int ->
      withContext(Dispatchers.IO) {
        val c = conn(id)
        val session = c.client.startSession()
        session.allocatePTY("xterm-256color", cols, rows, 0, 0, emptyMap())
        // Servers refuse variables missing from their AcceptEnv: the shell then keeps the server's locale.
        c.locale?.let { runCatching { session.setEnvVar("LC_CTYPE", it) } }
        val shell = session.startShell()
        c.session = session
        c.shell = shell
        c.touch()
        updateKeepAlive()
        Thread({
          val buf = ByteArray(8192)
          var reason: String? = null
          try {
            val input = shell.inputStream
            while (true) {
              val n = input.read(buf)
              if (n < 0) break
              c.touch()
              sendEvent("onData", mapOf("sessionId" to id, "data" to Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)))
            }
          } catch (e: Exception) {
            reason = e.message
          }
          close(id, reason)
        }, "relay-ssh-$id").apply { isDaemon = true }.start()
      }
    }

    AsyncFunction("write") Coroutine { id: String, data: String ->
      withContext(Dispatchers.IO) {
        val c = conn(id)
        c.touch()
        val out = c.shell?.outputStream ?: throw SshError("NO_SHELL", "Aucun shell ouvert")
        out.write(Base64.decode(data, Base64.NO_WRAP))
        out.flush()
      }
    }

    AsyncFunction("resize") Coroutine { id: String, cols: Int, rows: Int ->
      withContext(Dispatchers.IO) {
        conn(id).shell?.changeWindowDimensions(cols, rows, 0, 0)
        Unit
      }
    }

    // Runs a one-off command on its own channel of the existing connection; the interactive shell is untouched.
    AsyncFunction("exec") Coroutine { id: String, command: String, timeoutMs: Int? ->
      withContext(Dispatchers.IO) {
        val c = conn(id)
        c.touch()
        c.client.startSession().use { session ->
          val cmd = session.exec(command)
          // Drain both streams on their own threads: a full stderr window would block the server, and a
          // blocking read here would defeat the timeout. Closing the session on timeout unblocks them.
          var out = ByteArray(0)
          var err = ByteArray(0)
          val readers = listOf(
            Thread { runCatching { out = readCapped(cmd.inputStream) } },
            Thread { runCatching { err = readCapped(cmd.errorStream) } },
          )
          readers.forEach { it.isDaemon = true; it.start() }
          val deadline = System.currentTimeMillis() + (timeoutMs ?: 120_000)
          readers.forEach { it.join(maxOf(1L, deadline - System.currentTimeMillis())) }
          cmd.join(maxOf(1L, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
          val code = cmd.exitStatus ?: throw SshError("TIMEOUT", "Commande interrompue (délai dépassé)")
          mapOf(
            "stdout" to String(out, Charsets.UTF_8),
            "stderr" to String(err, Charsets.UTF_8),
            "exitCode" to code,
          )
        }
      }
    }

    // Local terminal: runs a command line with the device's /system/bin/sh in `cwd` (no PTY, stdin closed).
    AsyncFunction("localExec") Coroutine { token: String, command: String, cwd: String, timeoutMs: Int? ->
      withContext(Dispatchers.IO) {
        val home = appContext.reactContext?.filesDir
        val pb = ProcessBuilder("/system/bin/sh", "-c", command)
          .directory(java.io.File(cwd).takeIf { it.isDirectory } ?: home)
        pb.environment()["TERM"] = "dumb"
        home?.let { pb.environment()["HOME"] = it.absolutePath }
        val proc = try {
          pb.start()
        } catch (e: Exception) {
          throw SshError("SSH", e.message ?: "Impossible de lancer sh", e)
        }
        // No PTY and no input: closing stdin makes commands that read it see EOF instead of hanging.
        runCatching { proc.outputStream.close() }
        local[token] = proc
        try {
          var out = ByteArray(0)
          var err = ByteArray(0)
          val readers = listOf(
            Thread { runCatching { out = readCapped(proc.inputStream) } },
            Thread { runCatching { err = readCapped(proc.errorStream) } },
          )
          readers.forEach { it.isDaemon = true; it.start() }
          if (!proc.waitFor((timeoutMs ?: 60_000).toLong(), TimeUnit.MILLISECONDS)) {
            proc.destroyForcibly()
            throw SshError("TIMEOUT", "Commande interrompue (délai dépassé)")
          }
          readers.forEach { it.join(2000) }
          mapOf(
            "stdout" to String(out, Charsets.UTF_8),
            "stderr" to String(err, Charsets.UTF_8),
            "exitCode" to proc.exitValue(),
          )
        } finally {
          local.remove(token)
        }
      }
    }

    AsyncFunction("localKill") { token: String ->
      local.remove(token)?.destroyForcibly()
      Unit
    }

    AsyncFunction("disconnect") Coroutine { id: String ->
      withContext(Dispatchers.IO) { close(id, null) }
    }

    AsyncFunction("generateKey") Coroutine { comment: String ->
      withContext(Dispatchers.Default) {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val pair = gen.generateKeyPair()
        val priv = pair.private as Ed25519PrivateKeyParameters
        val pubBlob = OpenSSHPublicKeyUtil.encodePublicKey(pair.public as Ed25519PublicKeyParameters)
        mapOf(
          "privateKey" to pem("OPENSSH PRIVATE KEY", OpenSSHPrivateKeyUtil.encodePrivateKey(priv)),
          "publicKey" to "ssh-ed25519 ${Base64.encodeToString(pubBlob, Base64.NO_WRAP)} $comment",
          "fingerprint" to sha256Fingerprint(pubBlob),
        )
      }
    }

    // Creates a key on the YubiKey plugged in over USB (like `ssh-keygen -t ed25519-sk`).
    // Progress is reported through onSecurityKey with sessionId "generate".
    AsyncFunction("generateSecurityKey") Coroutine { comment: String, pin: String? ->
      withContext(Dispatchers.IO) {
        val context = appContext.reactContext ?: throw SshError("SSH", "Contexte Android indisponible")
        val g = generateSecurityKey(context, comment, pin, 60_000L) { state ->
          sendEvent("onSecurityKey", mapOf("sessionId" to "generate", "state" to state))
        }
        mapOf(
          "type" to g.type,
          "privateKey" to g.privateKey,
          "publicKey" to g.publicKey,
          "fingerprint" to sha256Fingerprint(g.publicBlob),
        )
      }
    }

    // Validates an imported private key and returns its public half.
    AsyncFunction("inspectKey") Coroutine { privateKey: String, passphrase: String? ->
      withContext(Dispatchers.Default) {
        parseSkKey(privateKey, passphrase)?.let { sk ->
          return@withContext mapOf(
            "type" to sk.type,
            "publicKey" to skPublicKeyLine(sk),
            "fingerprint" to sha256Fingerprint(sk.publicBlob),
          )
        }
        val finder = passphrase?.let { p ->
          object : PasswordFinder {
            override fun reqPassword(resource: Resource<*>?) = p.toCharArray()
            override fun shouldRetry(resource: Resource<*>?) = false
          }
        }
        val pub = try {
          SSHClient(DefaultConfig()).loadKeys(privateKey, null, finder).public
        } catch (e: Exception) {
          throw SshError("BAD_KEY", "Clé privée illisible : ${e.message}", e)
        }
        val blob = Buffer.PlainBuffer().putPublicKey(pub).compactData
        val type = net.schmizz.sshj.common.KeyType.fromKey(pub).toString()
        mapOf(
          "type" to type,
          "publicKey" to "$type ${Base64.encodeToString(blob, Base64.NO_WRAP)}",
          "fingerprint" to sha256Fingerprint(blob),
        )
      }
    }
  }
}
