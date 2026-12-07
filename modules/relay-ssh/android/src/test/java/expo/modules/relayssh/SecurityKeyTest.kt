package expo.modules.relayssh

import net.schmizz.sshj.common.Buffer
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.util.encoders.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit

/**
 * The YubiKey itself can't run in a JVM test, so these tests play its part in software (same COSE key and
 * signature formats as CTAP2) and let the real OpenSSH (`ssh-keygen`) check the files and signatures we produce.
 */
class SecurityKeyTest {
  companion object {
    @BeforeClass @JvmStatic fun provider() {
      Security.removeProvider("BC")
      Security.insertProviderAt(BouncyCastleProvider(), 1)
    }
  }

  // --- software authenticator --------------------------------------------------------------------------

  private class SoftEd25519 {
    val priv: Ed25519PrivateKeyParameters
    val pub: ByteArray
    init {
      val gen = Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(SecureRandom())) }
      val pair = gen.generateKeyPair()
      priv = pair.private as Ed25519PrivateKeyParameters
      pub = (pair.public as Ed25519PublicKeyParameters).encoded
    }
    val cose: Map<Int, Any> get() = mapOf(1 to 1, 3 to COSE_EDDSA, -1 to 6, -2 to pub)
    fun sign(data: ByteArray): ByteArray = Ed25519Signer().run { init(true, priv); update(data, 0, data.size); generateSignature() }
  }

  private class SoftP256 {
    val pair: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun fixed(n: BigInteger) = n.toByteArray().let { b -> ByteArray(32).also { b.takeLast(32).toByteArray().copyInto(it, 32 - minOf(32, b.size)) } }
    val cose: Map<Int, Any> get() {
      val w = (pair.public as ECPublicKey).w
      return mapOf(1 to 2, 3 to COSE_ES256, -1 to 1, -2 to fixed(w.affineX), -3 to fixed(w.affineY))
    }
    // DER-encoded, like CTAP2 ES256 signatures.
    fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(data); sign() }
  }

  private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
  private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

  /** What signWithSecurityKey makes the YubiKey sign: authenticatorData || SHA-256(message). */
  private fun assertion(message: ByteArray, counter: Long, sign: (ByteArray) -> ByteArray): Pair<ByteArray, ByteArray> {
    val authData = sha256(SSH_APPLICATION.toByteArray()) + byteArrayOf(0x01) + Buffer.PlainBuffer().putUInt32(counter).compactData
    return authData to sign(authData + sha256(message))
  }

  // --- ssh-keygen helpers --------------------------------------------------------------------------------

  private val sshKeygen: String? = listOf("/usr/bin/ssh-keygen", "/opt/homebrew/bin/ssh-keygen", "/usr/local/bin/ssh-keygen").firstOrNull { File(it).canExecute() }

  private fun run(vararg cmd: String, stdin: ByteArray? = null): Pair<Int, String> {
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
    p.outputStream.use { if (stdin != null) it.write(stdin) }
    val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
    assertTrue("ssh-keygen timed out", p.waitFor(30, TimeUnit.SECONDS))
    return p.exitValue() to out.trim()
  }

  private fun keyFile(pem: String): File = File.createTempFile("relay-sk", "").apply {
    deleteOnExit()
    writeText(pem)
    setReadable(false, false); setReadable(true, true); setWritable(false, false); setWritable(true, true)
  }

  /** Wraps an SSH signature blob as an `ssh-keygen -Y sign` file so that `ssh-keygen -Y check-novalidate` can check it. */
  private fun sshsig(publicBlob: ByteArray, namespace: String, message: ByteArray, sign: (ByteArray) -> ByteArray): String {
    val signed = "SSHSIG".toByteArray() + Buffer.PlainBuffer()
      .putString(namespace).putString("").putString("sha512")
      .putBytes(MessageDigest.getInstance("SHA-512").digest(message)).compactData
    val blob = "SSHSIG".toByteArray() + Buffer.PlainBuffer()
      .putUInt32(1).putBytes(publicBlob).putString(namespace).putString("").putString("sha512")
      .putBytes(sign(signed)).compactData
    return "-----BEGIN SSH SIGNATURE-----\n" + Base64.toBase64String(blob).chunked(70).joinToString("\n") + "\n-----END SSH SIGNATURE-----\n"
  }

  // --- key file ------------------------------------------------------------------------------------------

  @Test fun ed25519FileRoundTrips() {
    val yk = SoftEd25519()
    val handle = random(64)
    val g = skKeyFile(yk.cose, handle, "me@relay", 42)
    assertEquals(SK_ED25519, g.type)
    val k = parseSkKey(g.privateKey, null)!!
    assertEquals(SK_ED25519, k.type)
    assertEquals(SSH_APPLICATION, k.application)
    assertEquals(0x01, k.flags)
    assertArrayEquals(handle, k.keyHandle)
    assertArrayEquals(g.publicBlob, k.publicBlob)
    assertEquals(g.publicKey, skPublicKeyLine(k) + " me@relay")
    // public blob = string type | string key | string application
    val b = Buffer.PlainBuffer(g.publicBlob)
    assertEquals(SK_ED25519, b.readString())
    assertArrayEquals(yk.pub, b.readBytes())
    assertEquals(SSH_APPLICATION, b.readString())
    assertEquals(0, b.available())
  }

  @Test fun ecdsaFileRoundTrips() {
    val yk = SoftP256()
    val handle = random(40)
    val g = skKeyFile(yk.cose, handle, "me@relay", -7)
    assertEquals(SK_ECDSA, g.type)
    val k = parseSkKey(g.privateKey, null)!!
    assertEquals(SK_ECDSA, k.type)
    assertArrayEquals(handle, k.keyHandle)
    val b = Buffer.PlainBuffer(g.publicBlob)
    assertEquals(SK_ECDSA, b.readString())
    assertEquals("nistp256", b.readString())
    val q = b.readBytes()
    assertEquals(65, q.size)
    assertEquals(0x04.toByte(), q[0])
    assertEquals(SSH_APPLICATION, b.readString())
  }

  @Test fun unknownAlgorithmIsRejected() {
    try {
      skKeyFile(mapOf(3 to -257), random(16), "x", 1)
      fail("RS256 should be rejected")
    } catch (e: SshError) {
      assertEquals("BAD_KEY", e.code)
    }
  }

  @Test fun nonSkKeysAreNotParsedAsSk() {
    assertNull(parseSkKey("-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----\n", null))
    assertNull(parseSkKey("pas une clé", null))
  }

  @Test fun opensshReadsGeneratedFiles() {
    val keygen = sshKeygen
    assumeTrue("ssh-keygen introuvable", keygen != null)
    // Every comment length, so every padding length (1..7) is exercised.
    for (len in 0..15) {
      for (yk in listOf(SoftEd25519().cose, SoftP256().cose)) {
        val comment = "c".repeat(len)
        val g = skKeyFile(yk, random(64), comment, SecureRandom().nextInt())
        val (code, out) = run(keygen!!, "-y", "-f", keyFile(g.privateKey).path)
        assertEquals("ssh-keygen -y : $out", 0, code)
        assertEquals(g.publicKey.trim(), out)
      }
    }
  }

  @Test fun passphraseProtectedFilesAreDecrypted() {
    val keygen = sshKeygen
    assumeTrue("ssh-keygen introuvable", keygen != null)
    val handle = random(64)
    val g = skKeyFile(SoftEd25519().cose, handle, "me@relay", 7)
    val f = keyFile(g.privateKey)
    // Same as protecting a key created by ssh-keygen -t ed25519-sk with a passphrase.
    val (code, out) = run(keygen!!, "-p", "-q", "-f", f.path, "-N", "secret phrase")
    assertEquals("ssh-keygen -p : $out", 0, code)
    val pem = f.readText()
    assertTrue(pem != g.privateKey)

    val k = parseSkKey(pem, "secret phrase")!!
    assertArrayEquals(handle, k.keyHandle)
    assertArrayEquals(g.publicBlob, k.publicBlob)

    for (wrong in listOf(null, "", "nope")) {
      try {
        parseSkKey(pem, wrong)
        fail("passphrase $wrong should be refused")
      } catch (e: SshError) {
        assertEquals("BAD_KEY", e.code)
      }
    }
  }

  // --- signatures ----------------------------------------------------------------------------------------

  @Test fun signatureBlobLayout() {
    val yk = SoftP256()
    val (authData, der) = assertion("hello".toByteArray(), 0x01020304, yk::sign)
    val b = Buffer.PlainBuffer(skSignatureBlob(SK_ECDSA, authData, der))
    assertEquals(SK_ECDSA, b.readString())
    val inner = Buffer.PlainBuffer(b.readBytes())
    assertNotNull(inner.readMPInt())
    assertNotNull(inner.readMPInt())
    assertEquals(0, inner.available())
    assertEquals(0x01.toByte(), b.readByte())
    assertEquals(0x01020304L, b.readUInt32())
    assertEquals(0, b.available())
  }

  private fun opensshVerifies(cose: Map<Int, Any>, sign: (ByteArray) -> ByteArray) {
    val keygen = sshKeygen
    assumeTrue("ssh-keygen introuvable", keygen != null)
    val g = skKeyFile(cose, random(64), "me@relay", 3)
    val message = "relay test ${System.nanoTime()}".toByteArray()
    val sig = sshsig(g.publicBlob, "file", message) { data ->
      val (authData, raw) = assertion(data, 5, sign)
      skSignatureBlob(g.type, authData, raw)
    }
    val sigFile = File.createTempFile("sig", ".sig").apply { deleteOnExit(); writeText(sig) }
    val (code, out) = run(keygen!!, "-Y", "check-novalidate", "-n", "file", "-s", sigFile.path, stdin = message)
    assertEquals("ssh-keygen -Y check-novalidate : $out", 0, code)

    val (bad, _) = run(keygen, "-Y", "check-novalidate", "-n", "file", "-s", sigFile.path, stdin = message + byteArrayOf(1))
    assertTrue("a tampered message must not verify", bad != 0)
  }

  @Test fun opensshAcceptsEd25519Signatures() {
    val yk = SoftEd25519()
    opensshVerifies(yk.cose, yk::sign)
  }

  @Test fun opensshAcceptsEcdsaSignatures() {
    val yk = SoftP256()
    opensshVerifies(yk.cose, yk::sign)
  }
}
