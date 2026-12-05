#!/usr/bin/env bash
# Starts a throwaway Dex for LiveDexLoginTest: TLS with its own CA, one public client registered for kubelogin's
# loopback redirects (http://localhost:8000 and http://localhost:18000), one static user with a random password.
# Writes everything to dex/.run and prints the variables the test reads. Stop it with stop-dex.sh.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
RUN="$DIR/.run"
IMAGE="${DEX_IMAGE:-ghcr.io/dexidp/dex:v2.45.1}"
# 5556 is the Android emulator's console port, so Dex listens elsewhere.
PORT="${DEX_PORT:-5590}"
NAME="kubekmp-it-dex"
# Rootless podman by default; CONTAINER_CLI=docker works as well.
CLI="${CONTAINER_CLI:-podman}"
ISSUER="https://127.0.0.1:$PORT/dex"
CLIENT_ID="kube-kmp-it"
USER_EMAIL="admin@example.com"

if ! "$CLI" info >/dev/null 2>&1; then
  echo "$CLI is not available; install it (or set CONTAINER_CLI) and run this script again." >&2
  exit 2
fi

mkdir -p "$RUN"
cd "$RUN"
rm -f ./ca.crt ./ca.key ./ca.srl ./tls.crt ./tls.key ./tls.csr ./tls.ext ./config.yaml ./env

# A CA for this run only, and a server certificate for 127.0.0.1 and localhost.
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj "/CN=kubekmp-it-dex-ca" \
  -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -keyout ca.key -out ca.crt 2>/dev/null
openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=127.0.0.1" -keyout tls.key -out tls.csr 2>/dev/null
printf 'subjectAltName=IP:127.0.0.1,DNS:localhost\nextendedKeyUsage=serverAuth\nbasicConstraints=critical,CA:FALSE\n' > tls.ext
openssl x509 -req -in tls.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 2 -extfile tls.ext -out tls.crt 2>/dev/null
rm -f ./ca.key ./tls.csr ./tls.ext ./ca.srl
# Dex runs as an unprivileged user in the container. The key is test material of this run only.
chmod 644 tls.key tls.crt ca.crt

PASSWORD="$(openssl rand -hex 16)"
if command -v htpasswd >/dev/null 2>&1; then
  RAW_HASH="$(htpasswd -bnBC 10 "" "$PASSWORD")"
else
  RAW_HASH="$("$CLI" run --rm --entrypoint htpasswd docker.io/library/httpd:2.4-alpine -bnBC 10 "" "$PASSWORD")"
fi
# htpasswd prints ":<hash>" with the $2y$ prefix; Go's bcrypt reads $2a$, which is the same algorithm.
HASH="$(printf '%s' "$RAW_HASH" | tr -d ':\n' | sed 's/^[$]2y[$]/$2a$/')"

cat > config.yaml <<YAML
issuer: $ISSUER
storage:
  type: memory
web:
  https: 0.0.0.0:5556
  tlsCert: /etc/dex/tls.crt
  tlsKey: /etc/dex/tls.key
oauth2:
  skipApprovalScreen: true
expiry:
  idTokens: 10m
enablePasswordDB: true
staticClients:
  - id: $CLIENT_ID
    name: kube-kmp integration test
    public: true
    redirectURIs:
      - http://localhost:8000
      - http://localhost:18000
staticPasswords:
  - email: $USER_EMAIL
    hash: "$HASH"
    username: admin
    userID: 08a8684b-db88-4b73-90a9-3cd1661f5466
YAML
chmod 644 config.yaml

"$CLI" rm -f "$NAME" >/dev/null 2>&1 || true
"$CLI" run -d --name "$NAME" -p "127.0.0.1:$PORT:5556" -v "$RUN:/etc/dex:ro,z" "$IMAGE" dex serve /etc/dex/config.yaml >/dev/null

for _ in $(seq 1 60); do
  if curl -fsS --cacert ca.crt "$ISSUER/.well-known/openid-configuration" >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
curl -fsS --cacert ca.crt "$ISSUER/.well-known/openid-configuration" >/dev/null || {
  echo "Dex did not come up; $CLI logs $NAME:" >&2
  "$CLI" logs "$NAME" >&2
  exit 1
}

cat > env <<ENV
export KUBEKMP_IT_DEX_ISSUER=$ISSUER
export KUBEKMP_IT_DEX_CLIENT_ID=$CLIENT_ID
export KUBEKMP_IT_DEX_USER=$USER_EMAIL
export KUBEKMP_IT_DEX_PASSWORD=$PASSWORD
export KUBEKMP_IT_DEX_CA=$RUN/ca.crt
ENV
chmod 600 env

echo "Dex is up at $ISSUER. Run:"
echo "  source $RUN/env && ./gradlew :kube-kmp-auth-ktor:jvmTest --tests '*LiveDexLoginTest*'"
