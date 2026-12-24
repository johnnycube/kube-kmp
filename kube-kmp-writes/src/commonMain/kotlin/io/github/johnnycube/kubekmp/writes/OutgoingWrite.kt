package io.github.johnnycube.kubekmp.writes

import io.github.johnnycube.kubekmp.core.KubeException

/**
 * Which call of a [KubeWriter] an [OutgoingWrite] belongs to.
 *
 * A new kind of write gets a new constant in a minor release, so a `when` over it needs an `else`. In a [SendCheck] that
 * `else` answers false: a check does not let through a write it does not know.
 */
public enum class WriteKind {
    /** [KubeWriter.create]: `POST` to a collection. */
    CREATE,

    /** [KubeWriter.update]: `PUT` of an object or subresource. */
    UPDATE,

    /** [KubeWriter.patch]: `PATCH` of an object or subresource, server-side apply included. */
    PATCH,

    /** [KubeWriter.delete]: `DELETE` of one object. */
    DELETE,

    /** [KubeWriter.deleteCollection]: `DELETE` of a collection. */
    DELETE_COLLECTION,

    /** [KubeWriter.exec]: the `GET` of the `exec` subresource that is upgraded to a WebSocket. */
    EXEC,

    /** [KubeWriter.portForward]: the `GET` of the `portforward` subresource that is upgraded to a WebSocket. */
    PORT_FORWARD,
}

/**
 * Exactly what is about to leave, at wire level: one attempt of one write, as the client built it, right before the
 * engine gets it. [SendCheck.allows] compares it with what the caller means to send.
 *
 * Every field comes from the client, none from the caller of the write. In particular [server], [tlsServerName] and
 * [trust] are those of the connection of the client the writer belongs to, the connection the attempt goes out on, so
 * a caller can bind a write to the server and the CA it confirmed: a write goes only to the server of the client it
 * was asked of, verified as that client verifies it.
 * The writer has no other connection to report: it is the client's.
 *
 * A description, not the request: the client builds the request first and describes it here, and never builds it
 * from this instance. Built by the client once per attempt; the constructor is public so that a check can be tested
 * with values of its own, and it refuses a combination no write of a [KubeWriter] makes: a [method] other than the
 * [kind]'s, an object call without [name] or to a subresource that leads into a pod or a node, a create or a delete
 * collection with a [name] or a [subresource], an exec or a port-forward that is not the `exec` or `portforward` of a
 * pod. [query], [body] and [earlierFailures] are read-only copies, so neither the check nor anyone else can change the
 * instance after it was built. Equality is identity; compare the fields. `toString` names the kind, the method, the
 * server, the path and the size of the body, never the query (an exec command may carry a secret) or the body (a
 * Secret's data).
 */
public class OutgoingWrite(
    /** Which call this attempt belongs to. */
    public val kind: WriteKind,
    /** The HTTP method of this attempt: `GET` for the upgrade of an exec or a port-forward. */
    public val method: String,
    /**
     * The base URL this attempt goes to, as the client's `ServerEndpoint` writes it: scheme, lowercase host, the port
     * only when it is not the scheme's default, and the base path without a trailing slash, for example
     * `https://api.example:6443` or `https://rancher.example/k8s/clusters/c-1`. Compare it as an address, not as text:
     * `ServerEndpoint.parse(write.server, allowInsecureHttp = true) == confirmed`, where `confirmed` is the
     * `ServerEndpoint` the user confirmed. The opt-in to `http` there only lets the text be read; it sends nothing.
     */
    public val server: String,
    /**
     * The TLS server name the client's connection is configured with (`TlsConfig.serverName`, a kubeconfig's
     * `tls-server-name`), lowercased; null when none is configured, and always null when the connection verifies no
     * certificate. It is the configured override, not the name the engine sends: none is sent for an IP host. On an
     * engine of kube-kmp's factories it is the name that engine was built with, as [trust] is that engine's.
     */
    public val tlsServerName: String?,
    /**
     * The TLS trust this attempt goes out with, from the TLS setup the client's engine was built with: system roots,
     * the certificates of a custom CA bundle by SHA-256 (with the CA pins of a pinned trust), no verification, or
     * plain http; [TrustKind.UNKNOWN] when the engine was not built by kube-kmp. See [ConnectionTrust] for exactly
     * what is hashed.
     */
    public val trust: ConnectionTrust,
    /** The API group, `""` for the core group. */
    public val group: String,
    /** The API version, for example `v1`. */
    public val version: String,
    /** The resource, plural, for example `deployments`. */
    public val resource: String,
    /** The subresource, for example `scale`, `status`, `exec` or `portforward`, or null. */
    public val subresource: String?,
    /** The namespace, or null for a cluster-scoped resource. */
    public val namespace: String?,
    /** The object's name, or null for a create or a delete collection. */
    public val name: String?,
    query: List<Pair<String, String>>,
    /** The `Content-Type` of the body, or null without a body. */
    public val contentType: String?,
    body: ByteArray?,
    /**
     * The attempt, from 1. Above 1 every attempt before it failed without leaving: the client tries a write again only
     * after a failure to connect, never after an answer of the server ([earlierFailures] says which).
     */
    public val attempt: Int,
    earlierFailures: List<KubeException>,
) {
    /**
     * The same, for an attempt the description of whose earlier failures is not given: [earlierFailures] is empty. Kept
     * for checks tested with values of their own; the client always says what failed before.
     */
    public constructor(
        kind: WriteKind,
        method: String,
        server: String,
        tlsServerName: String?,
        trust: ConnectionTrust,
        group: String,
        version: String,
        resource: String,
        subresource: String?,
        namespace: String?,
        name: String?,
        query: List<Pair<String, String>>,
        contentType: String?,
        body: ByteArray?,
        attempt: Int,
    ) : this(
        kind,
        method,
        server,
        tlsServerName,
        trust,
        group,
        version,
        resource,
        subresource,
        namespace,
        name,
        query,
        contentType,
        body,
        attempt,
        emptyList(),
    )

    /**
     * The query parameters as they are sent, in their order, before URL encoding: `dryRun`, `fieldManager`,
     * `fieldValidation`, `force`; `command`, `container`, `stdin`, `stdout`, `stderr`, `tty` of an exec; `ports` of a
     * port-forward. Read-only on every platform, also through a cast to a mutable list.
     */
    public val query: List<Pair<String, String>> = ReadOnly(query)

    /**
     * Why the attempts before this one failed, in order, one per earlier attempt as the client builds it: what a check
     * needs to refuse or allow a further attempt knowing the reason. Each failed before anything of it left (a
     * `KubeException.Transport` with `Unreachable`, or a `Timeout` of the connect): kube-kmp never sends a write again
     * after the server answered it, nor after a failure it cannot prove came before the request left. Empty for the
     * first attempt. Read-only, as [query].
     */
    public val earlierFailures: List<KubeException> = ReadOnly(earlierFailures)

    private val bodyBytes: ByteArray? = body?.copyOf()

    init {
        require(method.isNotEmpty()) { "method must not be empty" }
        require(server.isNotEmpty()) { "server must not be empty" }
        require(version.isNotEmpty()) { "version must not be empty" }
        require(resource.isNotEmpty()) { "resource must not be empty" }
        require(attempt >= 1) { "attempt counts from 1" }
        require(earlierFailures.size < attempt) { "at most one earlier failure per earlier attempt" }
        require(method == kind.method) { "a $kind is sent with ${kind.method}, not $method" }
        when (kind) {
            WriteKind.CREATE, WriteKind.DELETE_COLLECTION ->
                require(name == null && subresource == null) { "a $kind goes to a collection: no name, no subresource" }
            WriteKind.UPDATE, WriteKind.PATCH, WriteKind.DELETE -> {
                require(name != null) { "a $kind needs the object's name" }
                require(subresource !in INTO_WORKLOADS) { "a $kind does not reach $subresource" }
            }
            WriteKind.EXEC, WriteKind.PORT_FORWARD -> {
                val expected = if (kind == WriteKind.EXEC) "exec" else "portforward"
                require(group.isEmpty() && version == "v1" && resource == "pods" && subresource == expected) {
                    "a $kind is the $expected subresource of a core v1 pod"
                }
                require(namespace != null && name != null) { "a $kind needs the pod's namespace and name" }
            }
        }
    }

    /**
     * The exact bytes of the body, as a copy, or null when the attempt has none. Within 1.x the same call gives the same
     * bytes: for a create and an update the JSON of the object as it was given.
     */
    public fun body(): ByteArray? = bodyBytes?.copyOf()

    override fun toString(): String {
        val path = buildString {
            append(if (group.isEmpty()) "/api/$version" else "/apis/$group/$version")
            namespace?.let { append("/namespaces/").append(it) }
            append('/').append(resource)
            name?.let { append('/').append(it) }
            subresource?.let { append('/').append(it) }
        }
        return "OutgoingWrite($kind $method $server$path, ${trust.kind}, attempt $attempt, ${bodyBytes?.size ?: 0} body bytes)"
    }

    // A list nobody can change: kotlin.collections.AbstractList is read-only on every platform (on the JVM its
    // mutators and its iterators' remove throw), and the copy behind it is private. toList() handed out itself would
    // be a java.util.ArrayList on the JVM, which a cast to MutableList changes.
    private class ReadOnly<T>(items: List<T>) : AbstractList<T>() {
        private val items: List<T> = items.toList()

        override val size: Int get() = items.size

        override fun get(index: Int): T = items[index]
    }
}

/** The subresources that lead into a pod or a node. An object write never goes there (the client refuses it first). */
private val INTO_WORKLOADS = setOf("exec", "attach", "portforward", "proxy")

/** The HTTP method every attempt of this kind is sent with. */
private val WriteKind.method: String
    get() = when (this) {
        WriteKind.CREATE -> "POST"
        WriteKind.UPDATE -> "PUT"
        WriteKind.PATCH -> "PATCH"
        WriteKind.DELETE, WriteKind.DELETE_COLLECTION -> "DELETE"
        WriteKind.EXEC, WriteKind.PORT_FORWARD -> "GET"
    }
