package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.crypto.CertificateFormatException
import io.github.johnnycube.kubekmp.crypto.PlatformCrypto
import io.github.johnnycube.kubekmp.crypto.Spki
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.darwin.Darwin
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UnsafeNumber
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.CoreFoundation.CFArrayAppendValue
import platform.CoreFoundation.CFArrayCreateMutable
import platform.CoreFoundation.CFArrayRef
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringCreateWithCString
import platform.CoreFoundation.kCFStringEncodingUTF8
import platform.CoreFoundation.kCFTypeArrayCallBacks
import platform.Foundation.NSURLAuthenticationMethodClientCertificate
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLCredentialPersistence
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.credentialForTrust
import platform.Foundation.credentialWithIdentity
import platform.Foundation.serverTrust
import platform.Security.SecCertificateCopyData
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecCertificateRef
import platform.Security.SecIdentityRef
import platform.Security.SecPolicyCreateSSL
import platform.Security.SecTrustEvaluateWithError
import platform.Security.SecTrustGetCertificateAtIndex
import platform.Security.SecTrustGetCertificateCount
import platform.Security.SecTrustRef
import platform.Security.SecTrustSetAnchorCertificates
import platform.Security.SecTrustSetAnchorCertificatesOnly
import platform.Security.SecTrustSetPolicies

/**
 * A client certificate on iOS: a keychain identity (certificate plus private key, typically non-exportable).
 * The consumer looks it up in the keychain; the library hands it to `NSURLSession` in the client certificate
 * challenge of its own engine only.
 */
@OptIn(ExperimentalForeignApi::class)
public interface DarwinClientIdentity : ClientIdentity {
    /** The keychain identity. */
    public val identity: SecIdentityRef

    /** Intermediate certificates to send with the leaf, closest to the leaf first. Usually empty. */
    public val intermediates: List<SecCertificateRef> get() = emptyList()
}

/**
 * Ktor engines over `NSURLSession` for iOS, one per [EngineSpec], with a challenge handler that applies
 * [TlsConfig] to every server trust challenge of the engine's session.
 *
 * What it does, per requirement of [EngineFactory]:
 * 1. The server trust is evaluated with `SecTrustEvaluateWithError`; only [TlsTrust.InsecureAcknowledged]
 *    accepts it without evaluation.
 * 2. [TlsTrust.CustomCa]: the bundle's certificates become the only anchors of the trust object
 *    (`SecTrustSetAnchorCertificatesOnly`), for this engine only.
 * 4. [TlsConfig.serverName]: the SSL policy checks the certificate against that name. NSURLSession offers no
 *    way to set SNI, so SNI still carries the URL host. Verification is never switched off.
 * 5. IP hosts: the system SSL policy checks IP SANs.
 * 6. [TlsTrust.Pinned]: after evaluation, the CA certificates of the evaluated chain are pinned with
 *    `Spki.pinSha256Hex` of `kube-kmp-crypto`; a mismatch throws `TransportFailure.CaChanged` from the handler,
 *    which Ktor rethrows as the failure of the request. The handler runs for every new connection; TLS session
 *    resumption by the system can skip it, but only for a session this engine already verified.
 * 7. [TlsConfig.clientIdentity] must be a [DarwinClientIdentity], presented only in this engine's session.
 * 9. Redirects: Ktor's session delegate never follows them.
 *
 * Each engine is recorded with its [EngineTrust] (its trust, server name and the SHA-256 of the DER of each anchor of a
 * custom CA bundle, the certificates the trust object is given), which a client reports as the trust of its writes.
 *
 * Honesty note: this code compiles for iOS but has not run on a device or simulator yet (no macOS build host).
 * The JVM engine is the tested reference; the behaviour here must be confirmed by a simulator test before it
 * is relied upon. The plain-http opt-in has no iOS engine: App Transport Security blocks cleartext unless the
 * app's Info.plist allows it.
 */
@OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)
public class DarwinEngineFactory : EngineFactory<HttpClientEngine> {
    override fun create(spec: EngineSpec): HttpClientEngine {
        val tls = spec.tls
        val identity = when (val id = tls.clientIdentity) {
            null -> null
            is DarwinClientIdentity -> id
            else -> throw IllegalArgumentException("Client identity ${id.id} does not implement DarwinClientIdentity")
        }
        val anchorsDer = customAnchorsDer(tls.trust)
        val anchors = anchorsDer?.let { anchorArray(it) }
        val engine = Darwin.create {
            configureSession {
                timeoutIntervalForRequest = spec.timeouts.read.inWholeMilliseconds / MILLIS_PER_SECOND
                HTTPCookieStorage = null
                HTTPShouldSetCookies = false
                URLCache = null
            }
            handleChallenge { _, _, challenge, completionHandler ->
                when (challenge.protectionSpace.authenticationMethod) {
                    NSURLAuthenticationMethodServerTrust -> {
                        val trust = challenge.protectionSpace.serverTrust
                            ?: throw KubeException.Transport(TransportFailure.Tls(), "No server trust in the challenge")
                        if (tls.trust !is TlsTrust.InsecureAcknowledged) verify(trust, tls, anchors)
                        completionHandler(NSURLSessionAuthChallengeUseCredential.convert(), NSURLCredential.credentialForTrust(trust))
                    }
                    NSURLAuthenticationMethodClientCertificate -> if (identity != null) {
                        val credential = NSURLCredential.credentialWithIdentity(
                            identity.identity,
                            identity.intermediates.takeIf { it.isNotEmpty() },
                            NSURLCredentialPersistence.NSURLCredentialPersistenceNone,
                        )
                        completionHandler(NSURLSessionAuthChallengeUseCredential.convert(), credential)
                    } else {
                        completionHandler(NSURLSessionAuthChallengePerformDefaultHandling.convert(), null)
                    }
                    else -> completionHandler(NSURLSessionAuthChallengePerformDefaultHandling.convert(), null)
                }
            }
        }
        // The anchors exactly as SecTrust gets them, each by the SHA-256 of its DER.
        val anchorsSha256 = anchorsDer.orEmpty().map { Sha256Fingerprint.fromBytes(PlatformCrypto.sha256.digest(it)).hex }
        EngineTrusts.record(engine, EngineTrust(tls.trust, tls.serverName, anchorsSha256))
        return engine
    }

    private fun verify(trust: SecTrustRef, tls: TlsConfig, anchors: CFArrayRef?) {
        tls.serverName?.let { name ->
            val cfName = CFStringCreateWithCString(null, name, kCFStringEncodingUTF8)
            val policy = SecPolicyCreateSSL(true, cfName)
            SecTrustSetPolicies(trust, policy)
            policy?.let { CFRelease(it) }
            cfName?.let { CFRelease(it) }
        }
        if (anchors != null) {
            SecTrustSetAnchorCertificates(trust, anchors)
            SecTrustSetAnchorCertificatesOnly(trust, true)
        }
        if (!SecTrustEvaluateWithError(trust, null)) {
            throw KubeException.Transport(TransportFailure.Tls(), "The server certificate was not accepted")
        }
        val pinned = tls.trust as? TlsTrust.Pinned ?: return
        CaPinning.check(pinned, caPins(trust))?.let { throw it }
    }

    /** Pins of the CA certificates of the evaluated chain, leaf excluded unless it is the only certificate. */
    private fun caPins(trust: SecTrustRef): List<Sha256Fingerprint> {
        val count = SecTrustGetCertificateCount(trust).toInt()
        val first = if (count == 1) 0 else 1
        return (first until count).mapNotNull { index ->
            val certificate = SecTrustGetCertificateAtIndex(trust, index.convert()) ?: return@mapNotNull null
            val der = derOf(certificate) ?: return@mapNotNull null
            try {
                Sha256Fingerprint.parse(Spki.pinSha256Hex(der, PlatformCrypto.sha256))
            } catch (e: CertificateFormatException) {
                null
            }
        }
    }

    private fun derOf(certificate: SecCertificateRef): ByteArray? {
        val data = SecCertificateCopyData(certificate) ?: return null
        return try {
            val length = CFDataGetLength(data).toInt()
            CFDataGetBytePtr(data)?.readBytes(length)
        } finally {
            CFRelease(data)
        }
    }

    /** The DER of each certificate of a custom CA bundle, in order, or null for any other trust. */
    private fun customAnchorsDer(trust: TlsTrust): List<ByteArray>? {
        val pem = when (trust) {
            is TlsTrust.CustomCa -> trust.pemBundle
            is TlsTrust.Pinned -> (trust.base as? TlsTrust.CustomCa)?.pemBundle
            else -> null
        } ?: return null
        return Spki.certificatesFromPem(pem)
    }

    /** The anchors [anchorsDer] as a CF array kept for the engine's lifetime. */
    private fun anchorArray(anchorsDer: List<ByteArray>): CFArrayRef? {
        val certificates = anchorsDer.map { der ->
            val data = der.usePinned { pinned -> CFDataCreate(null, pinned.addressOf(0).reinterpret(), der.size.convert()) }
            val certificate = SecCertificateCreateWithData(null, data)
            data?.let { CFRelease(it) }
            certificate ?: throw IllegalArgumentException("The CA bundle contains a certificate the platform cannot read")
        }
        require(certificates.isNotEmpty()) { "The CA bundle contains no certificate" }
        val array = CFArrayCreateMutable(null, certificates.size.convert(), kCFTypeArrayCallBacks.ptr)
        certificates.forEach { CFArrayAppendValue(array, it) }
        return array
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1000.0
    }
}
