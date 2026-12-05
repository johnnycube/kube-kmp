package io.github.johnnycube.kubekmp.crypto

/**
 * Throwaway self-signed CA certificates generated with OpenSSL 4.1.0 for these tests; the private keys were deleted.
 *
 * ```
 * openssl req -x509 -newkey rsa:2048 -nodes -subj "/CN=kubernetes" -addext "basicConstraints=critical,CA:TRUE" ...
 * openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=k3s-server-ca@1764936000" ...
 * openssl req -x509 -newkey ed25519 -nodes -subj "/O=talos/CN=talos-ca" ...
 * ```
 *
 * Pins from `openssl x509 -pubkey -noout | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64`
 * (and `-hex` for the hex form).
 */
internal object Certificates {
    val RSA_CA: String = """
        -----BEGIN CERTIFICATE-----
        MIIC6jCCAdKgAwIBAgIUGWcczrU4UOBNHsk6NtseiSApPDIwDQYJKoZIhvcNAQEL
        BQAwFTETMBEGA1UEAwwKa3ViZXJuZXRlczAeFw0yNjEyMDUxMjIzNTlaFw0zNjEy
        MDIxMjIzNTlaMBUxEzARBgNVBAMMCmt1YmVybmV0ZXMwggEiMA0GCSqGSIb3DQEB
        AQUAA4IBDwAwggEKAoIBAQCSp0lSbLFiArIMBRfi0dJfVwW6EKEFKHTbJwwir1q0
        +HPYunj/Ezbn8QtPM2qfeh6OFh+um5VjtJbAljGRmgLmR9OxvdR2d+fM2EhmE0tg
        7++/BxCobK1Z4YnJyB/2DJOBsuDfP6lNORlLrYNC/7EDNpndo2nFhNNsUnM+ZNlB
        bOFf5oOnAFTp0az4zoCCI99bgQKnAsHUk25gp50izgM9JyBJ7ZeTIqzhBFtv1SE4
        Tmb1XlIG+67rD+n/pK5k8m25HegTQOs2zz0lV6avIr196Fur4bzOeuCy2zEH/YOi
        btQNnDmlpGG/Nop5Lo0DKDRdtoexI34aItRsU7mOmb9VAgMBAAGjMjAwMB0GA1Ud
        DgQWBBTeeqd3h6z8yM2/s0geU/8LU4bmrTAPBgNVHRMBAf8EBTADAQH/MA0GCSqG
        SIb3DQEBCwUAA4IBAQCDC90vErPKEyRKbkae4NqS2CiTPpOgDudomHEYdERi+h9/
        YgrU3qcTOw+PF12vlCOa0fqyucRAG6bgdeWgJTdf2TWzGJVmlGyRThtTwjkxqPvq
        qGBBBwPZtDgj29tg8w3wu6N2wO9fYiFoW/HHLcHiQtBth/AT93XEc4g7l0bIwUfd
        c3fWMNcvsB4FbiTc05j5HZJwJ4FaCaiQIM62ZQ7TtCxTQB65g5Ohj1n48UMepE+j
        GyLsfn4WSS7E/uRJcNVN4GXigjsaKvvBB6RJQhFCaj1voU92yIdpPGKwfkJzJvif
        FxHsF34kGil5D2ruzLoRwcCLQNB9CARIpI4keJoF
        -----END CERTIFICATE-----
    """.trimIndent()

    val P256_CA: String = """
        -----BEGIN CERTIFICATE-----
        MIIBejCCASCgAwIBAgIUX5CedV/9AfUJ7rgHcF3uI9FNvzUwCgYIKoZIzj0EAwIw
        IzEhMB8GA1UEAwwYazNzLXNlcnZlci1jYUAxNzY0OTM2MDAwMB4XDTI2MTIwNTEy
        MjM1OVoXDTM2MTIwMjEyMjM1OVowIzEhMB8GA1UEAwwYazNzLXNlcnZlci1jYUAx
        NzY0OTM2MDAwMFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEEGfxXCt2XOvGegWv
        uoIjBosANiPrvyr9E/QlwRvtPsX3VQb1iNFO/7Ctx3dzYyCf7/jYO7/XfkwGgb+e
        QQ+yAKMyMDAwHQYDVR0OBBYEFBeTQfzrnw8j8xiytWsshjuUlJvpMA8GA1UdEwEB
        /wQFMAMBAf8wCgYIKoZIzj0EAwIDSAAwRQIgFvYUW27tRRT6Si4sFwQV1UOHHl0g
        CXYAO37a/lCKj+ECIQDj+IvhqSbUimfugXZn1S4q6v2W1n747DcfW4vczHMY+w==
        -----END CERTIFICATE-----
    """.trimIndent()

    val ED25519_CA: String = """
        -----BEGIN CERTIFICATE-----
        MIIBOTCB7KADAgECAhQvKx5CG9o9Ff9ssp2fIOTL9BK9FTAFBgMrZXAwIzEOMAwG
        A1UECgwFdGFsb3MxETAPBgNVBAMMCHRhbG9zLWNhMB4XDTI2MTIwNTEyMjM1OVoX
        DTM2MTIwMjEyMjM1OVowIzEOMAwGA1UECgwFdGFsb3MxETAPBgNVBAMMCHRhbG9z
        LWNhMCowBQYDK2VwAyEAXdGH9chb+0LoUR5xhY5EVC0huIi4S05Z7bDMKCXvSZKj
        MjAwMB0GA1UdDgQWBBQWkv7XYQmmo2PJq3GXrzeaT2WuSjAPBgNVHRMBAf8EBTAD
        AQH/MAUGAytlcANBAJdOivWN6kDuIk/LL+fObQm+ABCx69g2GvLr66wCV21iuHPo
        sqQh+bEjvWvH5X52RR7D9ezwxxJnQn3Qg94g7Qc=
        -----END CERTIFICATE-----
    """.trimIndent()

    const val RSA_PIN: String = "W85nC6ygvlbG1L14N/86qTd+J1lwQjkD20Bua3zFaLU="
    const val RSA_PIN_HEX: String = "5bce670baca0be56c6d4bd7837ff3aa9377e275970423903db406e6b7cc568b5"
    const val P256_PIN: String = "9JA6Nyryx8cloNbHbM8qB5bxxNkiCtF5yXHSVENGsEs="
    const val P256_PIN_HEX: String = "f4903a372af2c7c725a0d6c76ccf2a0796f1c4d9220ad179c971d2544346b04b"
    const val ED25519_PIN: String = "x8C4FD/HIblMBtGGx7GzVy8GmSGquOkYUAS71CqIaSE="
    const val ED25519_PIN_HEX: String = "c7c0b8143fc721b94c06d186c7b1b3572f069921aab8e9185004bbd42a886921"
}
