package io.github.johnnycube.kubekmp.transport

import javax.net.ssl.X509KeyManager

/**
 * A client certificate on the JVM and on Android, as the engine factories of this platform expect it.
 *
 * The consumer implements it over its key store, typically an `AndroidKeyStore` entry whose private key never
 * leaves secure hardware: the key manager signs the TLS handshake through the keystore, and the library never
 * sees key bytes. [keyManager] is called once per engine, when [OkHttpEngineFactory] builds the TLS context.
 *
 * The key manager should offer exactly one alias, the identity's certificate chain. It is used only for the
 * cluster the identity belongs to, because engines are created per identity ([EngineSpec.key] counts
 * [ClientIdentity.id]).
 */
public interface JvmClientIdentity : ClientIdentity {
    /** The key manager that presents the certificate chain and signs with the private key. */
    public fun keyManager(): X509KeyManager
}
