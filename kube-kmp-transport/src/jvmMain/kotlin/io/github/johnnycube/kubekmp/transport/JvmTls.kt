package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.crypto.CertificateFormatException
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import io.github.johnnycube.kubekmp.crypto.Spki
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManager
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * The JSSE objects of one engine: everything that decides which servers are accepted and which client
 * certificate is presented. Built from a [TlsConfig] alone, never from global state, so a custom CA or a
 * client certificate can never leak into another engine (transport requirements 2, 7 and 8).
 */
internal class JvmTlsSetup private constructor(
    val socketFactory: SSLSocketFactory,
    val trustManager: X509TrustManager,
    /** Null means: keep the engine's default verifier (OkHttp's, which checks DNS and IP SANs of the URL host). */
    val hostnameVerifier: HostnameVerifier?,
    /** The certificates of a custom CA bundle that the trust manager takes as anchors, in order; empty otherwise. */
    val caCertificates: List<X509Certificate>,
) {
    companion object {
        /**
         * Builds the setup for [tls]. [defaultVerifier] is the engine's own hostname verifier; with a
         * [TlsConfig.serverName] it is asked about that name instead of the URL host, so verification is moved,
         * never switched off (requirement 4).
         */
        fun of(tls: TlsConfig, defaultVerifier: HostnameVerifier): JvmTlsSetup {
            val caCertificates = customCa(tls.trust)?.let { JvmCertificates.parsePem(it.pemBundle) }.orEmpty()
            val trustManager = trustManagerFor(tls.trust, caCertificates)
            val keyManagers: Array<KeyManager>? = when (val identity = tls.clientIdentity) {
                null -> null
                is JvmClientIdentity -> arrayOf(identity.keyManager())
                else -> throw IllegalArgumentException(
                    "Client identity ${identity.id} does not implement JvmClientIdentity",
                )
            }
            val context = SSLContext.getInstance("TLS")
            context.init(keyManagers, arrayOf(trustManager), null)
            val insecure = tls.trust is TlsTrust.InsecureAcknowledged
            val serverName = tls.serverName
            val socketFactory = serverName?.let { ServerNameSocketFactory(context.socketFactory, it) } ?: context.socketFactory
            val verifier = when {
                insecure -> HostnameVerifier { _, _ -> true }
                serverName != null -> HostnameVerifier { _, session -> defaultVerifier.verify(serverName, session) }
                else -> null
            }
            return JvmTlsSetup(socketFactory, trustManager, verifier, caCertificates)
        }

        private fun customCa(trust: TlsTrust): TlsTrust.CustomCa? = when (trust) {
            is TlsTrust.CustomCa -> trust
            is TlsTrust.Pinned -> customCa(trust.base)
            else -> null
        }

        /** The trust manager of [trust]; for a custom CA, over [caCertificates], the certificates read from its bundle. */
        private fun trustManagerFor(trust: TlsTrust, caCertificates: List<X509Certificate>): X509TrustManager = when (trust) {
            TlsTrust.SystemRoots -> platformTrustManager(null)
            is TlsTrust.CustomCa -> platformTrustManager(keyStoreOf(caCertificates))
            is TlsTrust.Pinned -> PinningTrustManager(trustManagerFor(trust.base, caCertificates), trust)
            is TlsTrust.InsecureAcknowledged -> TrustAllTrustManager
        }

        /**
         * The platform trust manager over [keyStore], or over the system roots when null. On Android the system
         * variant honours the app's network security config, which decides about CAs the user installed (requirement 3).
         */
        private fun platformTrustManager(keyStore: KeyStore?): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(keyStore)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().singleOrNull()
                ?: throw IllegalStateException("The platform offers no single X509TrustManager")
        }

        private fun keyStoreOf(certificates: List<X509Certificate>): KeyStore {
            val store = KeyStore.getInstance(KeyStore.getDefaultType())
            store.load(null, null)
            certificates.forEachIndexed { index, certificate -> store.setCertificateEntry("ca-$index", certificate) }
            return store
        }
    }
}

/** Certificate helpers of the JVM engines. */
internal object JvmCertificates {
    /** Parses every `CERTIFICATE` block of [pem]. Throws [IllegalArgumentException] for anything unreadable. */
    fun parsePem(pem: String): List<X509Certificate> {
        val certificates = try {
            CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(pem.toByteArray()))
        } catch (e: CertificateException) {
            throw IllegalArgumentException("The CA bundle is not a readable PEM certificate bundle")
        }
        val result = certificates.filterIsInstance<X509Certificate>()
        require(result.isNotEmpty()) { "The CA bundle contains no certificate" }
        return result
    }

    /**
     * The CA pin of [certificate]: SHA-256 of its DER SubjectPublicKeyInfo, computed by `kube-kmp-crypto` from the
     * certificate's DER, the same code on every platform. Transport has no SPKI code of its own.
     */
    fun caSpkiPin(certificate: X509Certificate): Sha256Fingerprint =
        Sha256Fingerprint.parse(Spki.pinSha256Hex(certificate.encoded, PlatformCrypto.sha256))

    /** The SHA-256 of [der], lowercase hex: for a certificate's DER, the fingerprint openssl prints, without colons. */
    fun sha256Hex(der: ByteArray): String = Sha256Fingerprint.fromBytes(PlatformCrypto.sha256.digest(der)).hex
}

/** Carries the pin decision out of the TLS handshake; the client unwraps [failure] from the cause chain. */
internal class CaPinMismatchException(val failure: KubeException.Transport) : CertificateException("CA pin mismatch", failure)

/**
 * Normal verification by [delegate], then the CA pin (requirement 6). It runs inside every handshake of the
 * engine, so REST calls, WebSocket upgrades and reconnects are all covered, and a token is never written to a
 * connection whose CA does not match.
 *
 * The pin is compared against the CA certificates of the chain that verification accepted: the chain is
 * rebuilt from the leaf by following issuer names and signatures through the presented certificates and the
 * delegate's trust anchors. A pinned CA certificate merely appended to the presented chain is therefore not on
 * the path and does not match.
 */
internal class PinningTrustManager(
    private val delegate: X509TrustManager,
    private val trust: TlsTrust.Pinned,
) : X509ExtendedTrustManager() {
    private val anchorsBySubject: Map<X500Principal, List<X509Certificate>> by lazy {
        delegate.acceptedIssuers.groupBy { it.subjectX500Principal }
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        delegate.checkServerTrusted(chain, authType)
        checkPin(chain)
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkServerTrusted(chain, authType, socket)
        } else {
            delegate.checkServerTrusted(chain, authType)
        }
        checkPin(chain)
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
        if (delegate is X509ExtendedTrustManager) {
            delegate.checkServerTrusted(chain, authType, engine)
        } else {
            delegate.checkServerTrusted(chain, authType)
        }
        checkPin(chain)
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("Client certificates are not accepted")

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?): Unit =
        throw CertificateException("Client certificates are not accepted")

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?): Unit =
        throw CertificateException("Client certificates are not accepted")

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers

    private fun checkPin(chain: Array<X509Certificate>) {
        val presented = try {
            CaChain.verifiedCas(chain.toList(), anchorsBySubject).map(JvmCertificates::caSpkiPin)
        } catch (e: CertificateFormatException) {
            throw CertificateException("A CA certificate of the chain cannot be pinned: ${e.reason}")
        }
        CaPinning.check(trust, presented)?.let { throw CaPinMismatchException(it) }
    }
}

/** Rebuilds the CA part of a verified chain. Pure apart from signature checks, so it is tested directly. */
internal object CaChain {
    private const val MAX_DEPTH = 10

    /**
     * The CA certificates on the path from the leaf `presented[0]` to a trust anchor, closest to the leaf first.
     * A self-signed leaf is its own CA and is returned alone. So is a leaf that is itself a trust anchor, with the CAs
     * above it where they are known: verification needs none of them, and often none is there to pin.
     */
    fun verifiedCas(presented: List<X509Certificate>, anchorsBySubject: Map<X500Principal, List<X509Certificate>>): List<X509Certificate> {
        val leaf = presented.firstOrNull() ?: return emptyList()
        if (isSelfSigned(leaf)) return listOf(leaf)
        val intermediates = presented.drop(1).groupBy { it.subjectX500Principal }
        val result = ArrayList<X509Certificate>()
        if (anchorsBySubject[leaf.subjectX500Principal].orEmpty().any { it.encoded.contentEquals(leaf.encoded) }) result += leaf
        var current = leaf
        repeat(MAX_DEPTH) {
            val issuerName = current.issuerX500Principal
            val candidates = anchorsBySubject[issuerName].orEmpty() + intermediates[issuerName].orEmpty()
            val issuer = candidates.firstOrNull { it !in result && signs(it, current) } ?: return result
            result += issuer
            if (isSelfSigned(issuer)) return result
            current = issuer
        }
        return result
    }

    private fun isSelfSigned(certificate: X509Certificate): Boolean =
        certificate.subjectX500Principal == certificate.issuerX500Principal && signs(certificate, certificate)

    private fun signs(issuer: X509Certificate, subject: X509Certificate): Boolean = try {
        subject.verify(issuer.publicKey)
        true
    } catch (e: GeneralSecurityException) {
        false
    }
}

/**
 * Accepts every server certificate. Reachable only through [TlsTrust.InsecureAcknowledged], whose constructor
 * needs the `InsecureTlsApi` opt-in (requirement 1).
 */
internal object TrustAllTrustManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("Client certificates are not accepted")

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        // Deliberately empty: the user acknowledged an unverified connection for this one cluster.
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Refuses every server certificate. The plain-http engine uses it so an https request through it fails closed. */
internal object RefuseAllTrustManager : X509TrustManager {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("This engine does not speak TLS")

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String): Unit =
        throw CertificateException("This engine does not speak TLS")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/**
 * Sends [serverName] as SNI instead of the URL host. Creating the TLS socket with [serverName] as its peer
 * host makes both JSSE and Conscrypt use it for SNI; the SNI parameter is set explicitly as well. Hostname
 * verification against [serverName] is the job of the hostname verifier of [JvmTlsSetup].
 *
 * A name the platform refuses fails as an [IOException]: OkHttp reports only those to its caller, and rethrows anything else
 * on its own thread, which ends an Android app. `TlsConfig` refuses such names already.
 */
internal class ServerNameSocketFactory(
    private val delegate: SSLSocketFactory,
    private val serverName: String,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

    override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
        withServerName(delegate.createSocket(socket, serverName, port, autoClose))

    override fun createSocket(): Socket = withServerName(delegate.createSocket())

    override fun createSocket(host: String?, port: Int): Socket = withServerName(delegate.createSocket(host, port))

    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        withServerName(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(host: InetAddress?, port: Int): Socket = withServerName(delegate.createSocket(host, port))

    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        withServerName(delegate.createSocket(address, port, localAddress, localPort))

    private fun withServerName(socket: Socket): Socket {
        if (socket is SSLSocket) {
            val parameters = socket.sslParameters
            parameters.serverNames = try {
                listOf(SNIHostName(serverName))
            } catch (e: IllegalArgumentException) {
                socket.close()
                throw IOException("The platform refuses the server name for SNI", e)
            }
            socket.sslParameters = parameters
        }
        return socket
    }
}
