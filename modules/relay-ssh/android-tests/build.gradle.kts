// JVM harness for the Android YubiKey code: compiles ../android/.../SecurityKey.kt (plain JVM code) with
// the same libraries as the app and runs it against the sshd started by setup.sh. See README.md.
plugins {
  kotlin("jvm") version "2.2.10"
  application
}

repositories { mavenCentral() }

dependencies {
  // Same versions as ../android/build.gradle.
  implementation("com.hierynomus:sshj:0.39.0")
  implementation("org.bouncycastle:bcprov-jdk18on:1.80")
  implementation("org.bouncycastle:bcpkix-jdk18on:1.80")
  implementation("com.yubico.yubikit:fido:3.3.0")
  runtimeOnly("org.slf4j:slf4j-nop:2.0.17")
}


sourceSets.main {
  kotlin.srcDir("../android/src/main/java/expo/modules/relayssh")
  kotlin.include("SecurityKey.kt", "**/Harness.kt", "**/Stubs.kt")
}

application { mainClass.set("expo.modules.relayssh.HarnessKt") }

tasks.named<JavaExec>("run") {
  workingDir = projectDir
  jvmArgs("-Dstdout.encoding=UTF-8", "-Dfile.encoding=UTF-8")
  environment(System.getenv())
}
