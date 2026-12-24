package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.KubeWriter
import io.github.johnnycube.kubekmp.writes.SendCheck

/**
 * The writes of this client: create, update, patch, delete, delete collection, exec and port-forward, each of which
 * asks [check] right before every attempt leaves (see `SendCheck` and `KubeWriter` in kube-kmp-writes). Needs
 * kube-kmp-writes on the caller's compile classpath and an opt-in to [KubeWriteApi].
 *
 * One session for reads and writes, no second login. The writer is this client, not a new connection:
 * - it sends to this client's server, with this client's TLS settings (trust, CA pins, server name, client
 *   certificate), over this client's engine and connection pool;
 * - it takes its credentials from this client's credential source, with this client's timeouts and limits. A write is
 *   sent once: after an answer, a 401 or a 429 too, it is not sent again; only an attempt whose connect failed is
 *   followed by another (see "Sent once" at `KubeWriter`);
 * - it takes nothing but [check]: no server, credential, TLS setting, engine or other parameter, and it needs no
 *   further authentication step. Whatever session the client has for reads, the writes use, and nothing else;
 * - it has no lifecycle of its own: once this client is closed, every write fails with [KubeClientClosedException]
 *   (`maybeSent` false) as the client's calls do, before [check] is asked; a write the close cuts short fails with it,
 *   `maybeSent` true once a request of it was handed to the engine. Asking for a writer costs nothing, any number of
 *   times.
 * - it hands out the same trust it sends with: every `OutgoingWrite.trust` is this client's TLS trust, described
 *   from its configuration.
 *
 * Without [check], every attempt is allowed ([SendCheck.Always]). A refusal, or a check that throws, ends the call with
 * [KubeException.NotSent].
 *
 * @throws IllegalArgumentException for a client that is neither a [KtorKubeClient] (every client of [KubeClients]
 *   is one) nor a [KubeWriterProvider]: such a client cannot write. A wrapper (`KubeClient by client`) is one of them;
 *   take the writer from the client it wraps.
 */
@KubeWriteApi
public fun KubeClient.writer(check: SendCheck = SendCheck.Always): KubeWriter = when (this) {
    is KtorKubeClient -> newWriter(check)
    is KubeWriterProvider -> writer(check)
    else -> throw IllegalArgumentException("${this::class.simpleName} cannot write: it is no KubeWriterProvider")
}

/**
 * A [KubeClient] of its own, the fake of kube-kmp-testing for example, that writes: [KubeClient.writer] hands out
 * what [writer] returns. The writer must be a view of that client as described there, and must ask the check before
 * every attempt. A client that does not implement this cannot write.
 */
@InternalKubeKmpApi
public interface KubeWriterProvider {
    /** The writer of this client, asking [check] before every attempt. */
    @KubeWriteApi
    public fun writer(check: SendCheck): KubeWriter
}
