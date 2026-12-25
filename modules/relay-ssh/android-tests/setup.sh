#!/usr/bin/env bash
# Starts a throwaway sshd on 127.0.0.1:${SSH_TEST_PORT:-2223} and creates FIDO (sk-) keys with the real
# ssh-keygen, backed by OpenSSH's software authenticator sk-dummy (built here from the OpenSSH sources
# unless SK_PROVIDER points to one). Linux (Debian/Ubuntu), as root. Usage: sudo ./setup.sh  then  gradle run
set -euo pipefail
cd "$(dirname "$0")"
T="${SSH_TEST_DIR:-$PWD/.sshtest}"
PORT="${SSH_TEST_PORT:-2223}"
USER_NAME="${SSH_TEST_USER:-hoptest}"

command -v sshd >/dev/null || [ -x /usr/sbin/sshd ] || apt-get install -y -qq openssh-server openssh-client >/dev/null

[ -f "$T/sshd.pid" ] && kill "$(cat "$T/sshd.pid")" 2>/dev/null || true
rm -rf "$T"; mkdir -p "$T/keys"

# sk-dummy: signs like a real authenticator, but keeps the private key in the key handle.
SK="${SK_PROVIDER:-}"
if [ -z "$SK" ]; then
  SK="$PWD/.sk-dummy/sk-dummy.so"
  if [ ! -f "$SK" ]; then
    apt-get install -y -qq build-essential autoconf libssl-dev zlib1g-dev dpkg-dev >/dev/null
    grep -q '^Types: deb deb-src' /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null \
      || sed -i 's/^Types: deb$/Types: deb deb-src/' /etc/apt/sources.list.d/ubuntu.sources 2>/dev/null || true
    apt-get update -qq
    rm -rf .sk-dummy && mkdir .sk-dummy
    (cd .sk-dummy && apt-get source -qq openssh >/dev/null 2>&1 && cd openssh-*/ \
      && autoreconf -fi >/dev/null 2>&1 && ./configure -q >/dev/null \
      && make -s -j"$(nproc)" libssh.a openbsd-compat/libopenbsd-compat.a >/dev/null 2>&1 \
      && make -s regress/misc/sk-dummy/sk-dummy.so >/dev/null 2>&1 \
      && cp regress/misc/sk-dummy/sk-dummy.so "$SK")
  fi
fi
export SSH_SK_PROVIDER="$SK"

ssh-keygen -q -t ed25519 -N '' -f "$T/host_ed25519" -C host
cat > "$T/sshd_config" <<CONF
Port $PORT
ListenAddress 127.0.0.1
HostKey $T/host_ed25519
PidFile $T/sshd.pid
PasswordAuthentication no
KbdInteractiveAuthentication no
PubkeyAuthentication yes
UsePAM yes
CONF

id "$USER_NAME" >/dev/null 2>&1 || useradd -m -s /bin/bash "$USER_NAME"

cd "$T/keys"
sk() { ssh-keygen -q -w "$SK" "$@" </dev/null >/dev/null; }
sk -t ed25519-sk -N '' -C plain -f sk_ed25519
sk -t ed25519-sk -N 'pa ss' -C enc -f sk_ed25519_enc
sk -t ecdsa-sk -N '' -C ecdsa -f sk_ecdsa
sk -t ecdsa-sk -N 'x' -C ecdsa-enc -f sk_ecdsa_enc
sk -t ed25519-sk -N '' -O verify-required -C uv -f sk_ed25519_uv
sk -t ed25519-sk -N '' -O no-touch-required -C notouch -f sk_ed25519_notouch
sk -t ed25519-sk -N '' -C server-wants-pin -f sk_ed25519_srvuv
sk -t ed25519-sk -N '' -C not-authorized -f sk_ed25519_other
ssh-keygen -q -t ed25519 -N '' -C software -f ed25519
ssh-keygen -q -t rsa -b 2048 -m PEM -N '' -f rsa_pem
for k in *.pub; do ssh-keygen -lf "$k" > "${k%.pub}.fp"; done

HOME_DIR=$(getent passwd "$USER_NAME" | cut -d: -f6)
install -d -o "$USER_NAME" -m 700 "$HOME_DIR/.ssh"
{
  cat sk_ed25519.pub sk_ed25519_enc.pub sk_ecdsa.pub sk_ecdsa_enc.pub
  echo "verify-required $(cat sk_ed25519_uv.pub)"
  echo "no-touch-required $(cat sk_ed25519_notouch.pub)"
  echo "verify-required $(cat sk_ed25519_srvuv.pub)"
} > "$HOME_DIR/.ssh/authorized_keys"
chown "$USER_NAME" "$HOME_DIR/.ssh/authorized_keys"; chmod 600 "$HOME_DIR/.ssh/authorized_keys"

mkdir -p /run/sshd
/usr/sbin/sshd -f "$T/sshd_config"
echo "sshd on 127.0.0.1:$PORT, fixtures in $T"
