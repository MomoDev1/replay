package expo.modules.relayssh

import com.yubico.yubikit.core.fido.CtapException
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.userauth.UserAuthException
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import java.io.File
import java.io.StringReader
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.system.exitProcess

// End-to-end checks of SecurityKey.kt (the YubiKey login path minus USB) against a real OpenSSH server
// and FIDO keys made by the real ssh-keygen with OpenSSH's sk-dummy authenticator. Prepared by setup.sh.

val T: String = System.getenv("SSH_TEST_DIR") ?: "${File("").absolutePath}/.sshtest"
val port = (System.getenv("SSH_TEST_PORT") ?: "2223").toInt()
val user: String = System.getenv("SSH_TEST_USER") ?: "hoptest"
var failures = 0

fun check(ok: Boolean, what: String) {
  println(if (ok) "  ok   $what" else "  FAIL $what")
  if (!ok) failures++
}

fun section(name: String) = println("\n$name")
fun key(name: String) = File("$T/keys/$name").readText()
fun pub(name: String) = File("$T/keys/$name.pub").readText().trim().split(" ").take(2).joinToString(" ")
fun fp(name: String) = File("$T/keys/$name.fp").readText().split(" ")[1]
fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
fun fingerprint(blob: ByteArray) = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(sha256(blob))
fun hmac(k: ByteArray, m: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(k, "HmacSHA256")) }.doFinal(m)

fun errorOf(body: () -> Unit): Throwable? = try { body(); null } catch (e: Throwable) { e }

/**
 * A software YubiKey: answers getAssertion exactly like a CTAP2 authenticator (authData = SHA256(rpId) |
 * flags | counter; raw Ed25519 or DER ECDSA signature over authData | clientDataHash), using the private
 * key sk-dummy stored in the key handle. Has a FIDO PIN with a retry counter, and can require UV always.
 */
class FakeYubiKey(
  private val pin: String? = "1234",
  var retries: Int = 8,
  private val alwaysUv: Boolean = false,
  private val unknownCredential: Boolean = false,
) : SkAuthenticator {
  private val token = ByteArray(32) { 7 }
  var counter = 41L
  val calls = mutableListOf<String>()

  override fun pinRetries() = if (pin == null) null else retries

  override fun pinAuth(pin: String, rpId: String): SkPinAuth {
    calls += "pin"
    if (this.pin == null) throw CtapException(CtapException.ERR_PIN_NOT_SET)
    if (retries == 0) throw CtapException(CtapException.ERR_PIN_BLOCKED)
    if (pin != this.pin) {
      retries--
      throw CtapException(if (retries == 0) CtapException.ERR_PIN_BLOCKED else CtapException.ERR_PIN_INVALID)
    }
    retries = 8
    return SkPinAuth(2) { hmac(token, it).copyOf(32) }
  }

  override fun getAssertion(rpId: String, clientDataHash: ByteArray, keyHandle: ByteArray, userPresence: Boolean, pin: SkPinAuth?): SkAssertion {
    calls += "assert(up=$userPresence, pin=${pin != null})"
    if (unknownCredential) throw CtapException(CtapException.ERR_NO_CREDENTIALS)
    if (pin == null && alwaysUv) throw CtapException(CtapException.ERR_PUAT_REQUIRED)
    if (pin != null && !pin.authenticate(clientDataHash).contentEquals(hmac(token, clientDataHash).copyOf(32))) {
      throw CtapException(CtapException.ERR_PIN_AUTH_INVALID)
    }
    counter++
    val flags = (if (userPresence) FLAG_USER_PRESENCE else 0) or (if (pin != null) FLAG_USER_VERIFICATION else 0)
    val authData = sha256(rpId.toByteArray()) + flags.toByte() + ByteBuffer.allocate(4).putInt(counter.toInt()).array()
    val signed = authData + clientDataHash
    val signature = if (String(keyHandle).startsWith("-----BEGIN")) {
      val pair = PEMParser(StringReader(String(keyHandle))).readObject() as PEMKeyPair
      Signature.getInstance("SHA256withECDSA").run {
        initSign(JcaPEMKeyConverter().getKeyPair(pair).private)
        update(signed)
        sign()
      }
    } else {
      Ed25519Signer().run {
        init(true, Ed25519PrivateKeyParameters(keyHandle, 0))
        update(signed, 0, signed.size)
        generateSignature()
      }
    }
    return SkAssertion(authData, signature)
  }
}

/** Plays the user: answers PIN requests from a list (null or an empty list = "Annuler"). */
class User(vararg pins: String?) : SkPrompt {
  private val pins = pins.toMutableList()
  val events = mutableListOf<String>()
  val asked = mutableListOf<Pair<Int?, Boolean>>()

  override fun status(state: String, extra: Map<String, Any?>) {
    events += state
  }

  override fun askPin(retries: Int?, wrong: Boolean): String? {
    events += "pin"
    asked += retries to wrong
    return if (pins.isEmpty()) null else pins.removeAt(0)
  }

  override fun cancelPin() {}
}

/** Logs in to the test sshd with `AuthSecurityKey` and runs `echo ok`. Returns null on success, else why. */
fun login(name: String, auth: SkAuthenticator, who: User, passphrase: String? = null, tamper: Boolean = false): String? {
  val key = parseSkKey(key(name), passphrase) ?: return "not an sk key"
  SSHClient(DefaultConfig()).use { c ->
    c.addHostKeyVerifier(PromiscuousVerifier())
    c.connect("127.0.0.1", port)
    try {
      c.auth(user, AuthSecurityKey(key) { data ->
        val blob = skSign(auth, key, data, who)
        if (tamper) blob[blob.size - 40] = (blob[blob.size - 40].toInt() xor 1).toByte()
        blob
      })
    } catch (e: UserAuthException) {
      return "refused by server"
    } catch (e: SshError) {
      return "${e.code}: ${e.message}"
    }
    if (!c.isAuthenticated) return "not authenticated"
    c.startSession().use { s ->
      val cmd = s.exec("echo ok")
      val out = cmd.inputStream.readBytes().decodeToString().trim()
      cmd.join(5, TimeUnit.SECONDS)
      return if (out == "ok") null else "exec printed '$out'"
    }
  }
}

fun main() {
  section("Lecture des fichiers de clé (ssh-keygen + sk-dummy)")
  val files = mapOf(
    "sk_ed25519" to (null to FLAG_USER_PRESENCE),
    "sk_ed25519_enc" to ("pa ss" to FLAG_USER_PRESENCE),
    "sk_ecdsa" to (null to FLAG_USER_PRESENCE),
    "sk_ecdsa_enc" to ("x" to FLAG_USER_PRESENCE),
    "sk_ed25519_uv" to (null to (FLAG_USER_PRESENCE or FLAG_USER_VERIFICATION)),
    "sk_ed25519_notouch" to (null to 0),
  )
  for ((name, spec) in files) {
    val (pass, flags) = spec
    val k = parseSkKey(key(name), pass)
    check(k != null && skPublicKeyLine(k) == pub(name), "$name : clé publique identique au .pub")
    check(k != null && fingerprint(k.publicBlob) == fp(name), "$name : empreinte identique à ssh-keygen -l")
    check(k?.application == "ssh:" && k.flags == flags, "$name : application ssh:, flags 0x%02x".format(flags))
    check(k?.type == if (name.contains("ecdsa")) SK_ECDSA else SK_ED25519, "$name : type ${k?.type}")
  }
  check(errorOf { parseSkKey(key("sk_ed25519_enc"), "faux") }?.message == "Phrase de passe incorrecte", "phrase de passe incorrecte → message clair")
  check(errorOf { parseSkKey(key("sk_ecdsa_enc"), null) }?.message == "Clé privée chiffrée : saisis sa phrase de passe", "clé chiffrée sans phrase de passe → message clair")
  check(parseSkKey(key("ed25519"), null) == null, "clé ed25519 logicielle → laissée à sshj (null)")
  check(parseSkKey(key("rsa_pem"), null) == null, "clé RSA PEM → laissée à sshj (null)")
  check(parseSkKey("n’importe quoi", null) == null, "texte quelconque → null")

  section("Connexion au vrai sshd")
  check(login("sk_ed25519", FakeYubiKey(), User()) == null, "ed25519-sk : connexion acceptée")
  check(login("sk_ed25519_enc", FakeYubiKey(), User(), "pa ss") == null, "ed25519-sk chiffrée : connexion acceptée")
  var ecdsaOk = 0
  repeat(16) { if (login("sk_ecdsa", FakeYubiKey(), User()) == null) ecdsaOk++ }
  check(ecdsaOk == 16, "ecdsa-sk : 16 connexions acceptées sur 16 (r/s de toutes tailles) — $ecdsaOk")
  check(login("sk_ecdsa_enc", FakeYubiKey(), User(), "x") == null, "ecdsa-sk chiffrée : connexion acceptée")
  run {
    val yk = FakeYubiKey()
    val u = User()
    check(login("sk_ed25519_notouch", yk, u) == null && yk.calls == listOf("assert(up=false, pin=false)"), "no-touch-required : pas de toucher demandé, accepté")
  }
  run {
    val yk = FakeYubiKey()
    val u = User()
    val r = login("sk_ed25519", yk, u)
    check(r == null && u.events == listOf("touch") && yk.calls == listOf("assert(up=true, pin=false)"), "clé sans PIN : aucun PIN demandé, juste « touche »")
  }
  check(login("sk_ed25519_other", FakeYubiKey(), User()) == "refused by server", "clé absente d’authorized_keys → refusée (AUTH)")
  check(login("sk_ed25519", FakeYubiKey(), User(), tamper = true) == "refused by server", "signature altérée → refusée par sshd")
  check(login("sk_ed25519", FakeYubiKey(unknownCredential = true), User()) == "AUTH_FAILED: Cette YubiKey ne correspond pas à la clé enregistrée.", "autre YubiKey (NO_CREDENTIALS) → message clair")

  section("Code PIN (clé -O verify-required, authorized_keys verify-required)")
  run {
    val u = User("1234")
    val r = login("sk_ed25519_uv", FakeYubiKey(), u)
    check(r == null, "bon PIN → connexion acceptée ($r)")
    check(u.events == listOf("pin", "touch") && u.asked == listOf(8 to false), "PIN demandé une fois (8 essais), puis « touche »")
  }
  run {
    val u = User("0000", "9999", "1234")
    val r = login("sk_ed25519_uv", FakeYubiKey(), u)
    check(r == null, "2 mauvais PIN puis le bon → acceptée ($r)")
    check(u.asked == listOf(8 to false, 7 to true, 6 to true), "redemandé avec « incorrect » et les essais restants : ${u.asked}")
  }
  check(login("sk_ed25519_uv", FakeYubiKey(), User()) == "AUTH_FAILED: Saisie du code PIN annulée.", "Annuler → arrêt propre (AUTH_FAILED)")
  run {
    val r = login("sk_ed25519_uv", FakeYubiKey(retries = 1), User("0000"))
    check(r?.startsWith("AUTH_FAILED: Code PIN de la YubiKey bloqué") == true, "dernier essai raté → « PIN bloqué » ($r)")
  }
  check(login("sk_ed25519_uv", FakeYubiKey(pin = null), User("1234"))?.contains("Aucun code PIN") == true, "YubiKey sans PIN défini → message clair")
  run {
    val yk = FakeYubiKey()
    val u = User()
    check(login("sk_ed25519_srvuv", yk, u) == "refused by server" && "pin" !in u.events, "serveur verify-required, clé sans PIN → refusée par sshd (drapeau UV vérifié)")
  }
  run {
    val yk = FakeYubiKey(alwaysUv = true)
    val u = User("1234")
    val r = login("sk_ed25519_srvuv", yk, u)
    check(r == null && u.events == listOf("touch", "pin", "touch"), "YubiKey « toujours PIN » (PUAT_REQUIRED) → PIN demandé puis acceptée ($r, ${u.events})")
  }

  section("Messages d’erreur")
  fun msg(code: Byte) = skError(CtapException(code)).let { "${it.code}: ${it.message}" }
  check(msg(CtapException.ERR_PIN_AUTH_BLOCKED).startsWith("AUTH_FAILED: Trop d’essais"), "PIN_AUTH_BLOCKED → débrancher / rebrancher")
  check(msg(CtapException.ERR_OPERATION_DENIED).startsWith("TIMEOUT"), "OPERATION_DENIED → TIMEOUT (pas touchée)")
  check(msg(CtapException.ERR_USER_ACTION_TIMEOUT).startsWith("TIMEOUT"), "USER_ACTION_TIMEOUT → TIMEOUT")
  check(skError(IllegalStateException("boom")).message == "Erreur YubiKey : boom", "autre erreur → « Erreur YubiKey : … »")
  check(errorOf { skSignatureBlob(parseSkKey(key("sk_ed25519"), null)!!, SkAssertion(ByteArray(10), ByteArray(64))) }?.message == "Réponse de la YubiKey invalide", "authenticatorData tronqué → erreur, pas de crash")

  section("PinBroker (PIN tapé dans l’app → thread de connexion)")
  run {
    val b = PinBroker()
    check(!b.provide("s1", "1234"), "providePin sans demande en cours → ignoré")
    val asked = CountDownLatch(1)
    var got: String? = "?"
    val t = thread { got = b.ask("s1", 5_000) { asked.countDown() } }
    asked.await()
    check(b.provide("s1", "1234"), "providePin pendant la demande → accepté")
    t.join()
    check(got == "1234", "le thread de connexion reçoit le PIN")
  }
  run {
    val b = PinBroker()
    val asked = CountDownLatch(1)
    var got: String? = "?"
    val t = thread { got = b.ask("s2", 5_000) { asked.countDown() } }
    asked.await()
    b.cancel("s2")
    t.join()
    check(got == null, "déconnexion pendant la saisie → demande annulée (null)")
  }
  run {
    val start = System.nanoTime()
    val got = PinBroker().ask("s3", 200) {}
    check(got == null && System.nanoTime() - start < 2_000_000_000, "délai dépassé → null")
  }
  run {
    val b = PinBroker()
    val asked = CountDownLatch(1)
    var got: String? = "?"
    val t = thread { got = b.ask("s4", 5_000) { asked.countDown() } }
    asked.await()
    b.provide("autre-session", "0000")
    check(t.isAlive, "un PIN pour une autre session ne débloque pas celle-ci")
    b.provide("s4", null)
    t.join()
    check(got == null, "providePin(null) (Annuler) → null")
  }

  println(if (failures == 0) "\nTout est OK" else "\n$failures échec(s)")
  exitProcess(if (failures == 0) 0 else 1)
}
