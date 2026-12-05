# Dex for the live OIDC test

`LiveDexLoginTest` (`kube-kmp-auth-ktor`, `jvmTest`) logs in against a real Dex: discovery over TLS with a
custom CA, authorization code with PKCE through Dex's password form, the kubelogin loopback ports, code
exchange, refresh and logout. It is skipped unless `KUBEKMP_IT_DEX_ISSUER` is set.

## Run it

Needs rootless podman (or Docker with `CONTAINER_CLI=docker`), `openssl` and `curl` (`htpasswd` optional; otherwise the `httpd` image provides it).

```
kube-kmp-auth-ktor/dex/start-dex.sh
source kube-kmp-auth-ktor/dex/.run/env
./gradlew :kube-kmp-auth-ktor:jvmTest --tests '*LiveDexLoginTest*'
kube-kmp-auth-ktor/dex/stop-dex.sh
```

`start-dex.sh` creates, in `dex/.run` (ignored by git):
- a CA and a server certificate for `127.0.0.1` and `localhost`, valid two days;
- `config.yaml`: issuer `https://127.0.0.1:5590/dex`, in-memory storage, approval screen skipped, the public
  client `kube-kmp-it` with the redirect URIs `http://localhost:8000` and `http://localhost:18000` (exactly what
  a kubelogin registration lists), and the user `admin@example.com` with a random password;
- `env` with the variables below.

It runs `ghcr.io/dexidp/dex:v2.45.1` as container `kubekmp-it-dex`, published on `127.0.0.1:5590` only. Override
with `DEX_IMAGE` and `DEX_PORT`. The test binds port 8000, or 18000 when 8000 is taken, like kubelogin.

| Variable | Meaning |
| --- | --- |
| `KUBEKMP_IT_DEX_ISSUER` | Issuer URL, exactly as Dex spells it. Enables the test |
| `KUBEKMP_IT_DEX_CLIENT_ID` | Public client id, default `kube-kmp-it` |
| `KUBEKMP_IT_DEX_USER` | Login (email) of a static user, default `admin@example.com` |
| `KUBEKMP_IT_DEX_PASSWORD` | Its password. Required |
| `KUBEKMP_IT_DEX_CA` | PEM file of the CA that signed Dex's certificate; system roots when unset |

## Against the k3d test cluster

The test talks only to Dex, so the container is enough. For the API server to accept the tokens as well, start
k3d with `--k3s-arg "--kube-apiserver-arg=oidc-issuer-url=https://<host-ip>:5590/dex@server:0"`, plus
`oidc-client-id=kube-kmp-it`, `oidc-username-claim=email` and `oidc-ca-file` pointing at a copy of `ca.crt`
mounted into the server node. The issuer must then use an address that both the host and the node reach, and
the certificate must name it.
