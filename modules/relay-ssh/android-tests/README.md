# relay-ssh — tests YubiKey du code Android

`SecurityKey.kt` (dans `../android`) ne dépend pas d'Android : ce projet Gradle le compile sur la JVM avec
les mêmes bibliothèques que l'app (sshj, BouncyCastle, YubiKit FIDO) et l'exerce contre un vrai `sshd`
et des clés FIDO produites par le vrai `ssh-keygen`.

Pas de YubiKey ici : `setup.sh` compile **sk-dummy**, l'authentificateur logiciel des tests d'OpenSSH, pour
que `ssh-keygen -t ed25519-sk / ecdsa-sk` crée de vraies clés. Le harnais joue ensuite la YubiKey
(`FakeYubiKey`) : il répond à getAssertion comme un authentificateur CTAP2 (authData = SHA256(rpId) |
flags | compteur ; signature Ed25519 brute ou ECDSA DER), avec un code PIN et son compteur d'essais.
C'est `sshd` qui juge les signatures.

Couvert : lecture des fichiers `id_*_sk` (ed25519-sk, ecdsa-sk, chiffrés ou non, `verify-required`,
`no-touch-required` ; clé publique et empreinte identiques à ssh-keygen ; mauvaise phrase de passe) ;
connexion acceptée par sshd (ed25519-sk, 16 × ecdsa-sk, no-touch-required) ; refus d'une clé non
autorisée et d'une signature altérée ; autre YubiKey (NO_CREDENTIALS) ; code PIN : bon PIN, mauvais PIN
redemandé avec les essais restants, Annuler, PIN bloqué, PIN non défini, serveur `verify-required` sans
PIN (refusé par sshd), YubiKey « toujours PIN » (PUAT_REQUIRED) ; messages d'erreur ; `PinBroker`
(passage du PIN tapé dans l'app au thread de connexion, annulation, délai, sessions séparées).

Non couvert ici (à valider sur un téléphone Android avec la YubiKey) : `YubiKeyUsb.kt` (détection USB,
autorisation Android, vraie YubiKey) et `RelaySshModule.kt` (pont Expo). Ces deux fichiers sont
seulement compilés à part contre le framework Android et l'API Expo (voir le message de commit).

```bash
sudo ./setup.sh   # Linux (Debian/Ubuntu), root : sk-dummy, clés sk-, sshd jetable sur 127.0.0.1:2223
gradle run        # JDK ≥ 17, Gradle ≥ 8
```

Variables : `SSH_TEST_DIR`, `SSH_TEST_PORT`, `SSH_TEST_USER`, `SK_PROVIDER` (un sk-dummy.so déjà compilé).
