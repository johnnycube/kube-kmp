package io.github.johnnycube.kubekmp.transport

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update

/**
 * How an engine of kube-kmp's factories verifies the servers it connects to, as its factory recorded it when it built
 * the engine, from the TLS objects the engine really uses. A client reads it from its engine ([of]) for the trust of a
 * write (`OutgoingWrite.trust`) instead of working it out from the connection it was given with the engine, so a client
 * paired with an engine built for other TLS settings reports the engine's. [of] is null for an engine none of kube-kmp's
 * factories built: its TLS setup is its builder's, and kube-kmp does not know it.
 *
 * A snapshot of what the factory built, not a live view. A Ktor engine's configuration is public and mutable
 * (`engine.config`), and Ktor builds its OkHttp clients from it lazily, at the first request of each timeout setting:
 * code that changes it after the factory returned (`OkHttpConfig.preconfigured`, `config { }` with another socket
 * factory, trust manager or hostname verifier, `webSocketFactory`) makes the engine verify something else, and drops
 * the fence of [SendGates] with the interceptor, while this record still names what the factory built. kube-kmp does
 * not detect it: `config { }` is kept in an internal field of Ktor, so no check of the engine could see every change.
 * Never reconfigure an engine of kube-kmp's factories; build another one.
 */
@InternalKubeKmpApi
public class EngineTrust internal constructor(
    /**
     * The trust the engine's certificate verification was built from; null for the engine of plain http clusters
     * ([PlainHttpEngineFactory] on the JVM), which accepts no server certificate at all.
     */
    public val trust: TlsTrust?,
    /** The name the engine verifies a server certificate against instead of the URL host, as configured; or null. */
    public val serverName: String?,
    caCertificatesSha256: List<String>,
) {
    /**
     * For a custom CA bundle, pinned or not, the SHA-256 of the DER of each certificate the engine took as a trust
     * anchor, in the bundle's order, lowercase hex; empty for any other trust. Read-only, also through a cast to a
     * mutable list or the `java.util.List` methods.
     */
    public val caCertificatesSha256: List<String> = ReadOnlyList(caCertificatesSha256)

    // Read-only on every platform: kotlin.collections.AbstractList has no mutators and the array behind it is private,
    // as in ConnectionTrust. The record is shared by every client of the engine, so none may change it for the others.
    private class ReadOnlyList(items: List<String>) : AbstractList<String>() {
        private val items: Array<String> = items.toTypedArray()

        override val size: Int get() = items.size

        override fun get(index: Int): String = items[index]
    }

    @InternalKubeKmpApi
    public companion object {
        /** What [engine] verifies servers with, or null when no factory of kube-kmp built it. */
        public fun of(engine: Any): EngineTrust? = EngineTrusts.find(engine)
    }
}

/**
 * The engines the factories built, each with its [EngineTrust], held weakly: an engine an `EnginePool` evicted and
 * closed is forgotten once it is collected. A handful of engines per process, so a list is enough.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object EngineTrusts {
    private val records = AtomicReference(emptyList<Pair<() -> Any?, EngineTrust>>())

    /** Records [trust] for [engine]; a factory calls it once, before it returns the engine. */
    fun record(engine: Any, trust: EngineTrust) {
        records.update { list -> list.filter { it.first() != null } + (weakly(engine) to trust) }
    }

    fun find(engine: Any): EngineTrust? = records.load().firstOrNull { it.first() === engine }?.second
}

/** A weak reference to [engine]: the function returns it, or null once it was collected. */
internal expect fun weakly(engine: Any): () -> Any?
