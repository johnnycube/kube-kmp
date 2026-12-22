package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.auth.http.LoggedInIdentity
import io.github.johnnycube.kubekmp.auth.http.LoginResult
import io.github.johnnycube.kubekmp.auth.oidc.AuthorizationRequest
import io.github.johnnycube.kubekmp.auth.oidc.CallbackResult
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenClaims
import io.github.johnnycube.kubekmp.auth.oidc.IdTokenProblem
import io.github.johnnycube.kubekmp.auth.oidc.OidcIdentity
import io.github.johnnycube.kubekmp.auth.oidc.PendingAuthorization
import io.github.johnnycube.kubekmp.auth.oidc.PkceChallenge
import io.github.johnnycube.kubekmp.auth.oidc.ProviderMetadata
import io.github.johnnycube.kubekmp.auth.oidc.TokenExpiry
import io.github.johnnycube.kubekmp.auth.oidc.TokenResponse
import io.github.johnnycube.kubekmp.auth.oidc.TokenSet
import io.github.johnnycube.kubekmp.client.ApiResourceInfo
import io.github.johnnycube.kubekmp.client.ApplyOptions
import io.github.johnnycube.kubekmp.client.DiscoveryFetch
import io.github.johnnycube.kubekmp.client.DiscoveryFetcher
import io.github.johnnycube.kubekmp.client.DiscoveryIndex
import io.github.johnnycube.kubekmp.client.ExecResult
import io.github.johnnycube.kubekmp.client.FieldValidation
import io.github.johnnycube.kubekmp.client.KubeEngines
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LocalPortForwardState
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.Preconditions
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.ResourceVersionMatch
import io.github.johnnycube.kubekmp.client.ServerVersion
import io.github.johnnycube.kubekmp.client.ServiceProxyGet
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.informer.InformerPage
import io.github.johnnycube.kubekmp.config.AuthKind
import io.github.johnnycube.kubekmp.config.AzureEnvironment
import io.github.johnnycube.kubekmp.config.CloudLogin
import io.github.johnnycube.kubekmp.config.ClusterEntry
import io.github.johnnycube.kubekmp.config.ContextEntry
import io.github.johnnycube.kubekmp.config.ContextReport
import io.github.johnnycube.kubekmp.config.CredentialPlan
import io.github.johnnycube.kubekmp.config.Kubeconfig
import io.github.johnnycube.kubekmp.config.KubeconfigException
import io.github.johnnycube.kubekmp.config.KubeconfigProblem
import io.github.johnnycube.kubekmp.config.TlsMode
import io.github.johnnycube.kubekmp.config.UserEntry
import io.github.johnnycube.kubekmp.core.Condition
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.GroupVersionKind
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.KubeWarning
import io.github.johnnycube.kubekmp.core.ManagedFields
import io.github.johnnycube.kubekmp.core.ManagedFieldsEntry
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.Owner
import io.github.johnnycube.kubekmp.core.OwnerReference
import io.github.johnnycube.kubekmp.core.PathComponent
import io.github.johnnycube.kubekmp.core.PathStep
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.StatusCause
import io.github.johnnycube.kubekmp.core.StatusDetails
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.crypto.SecureRandomBytes
import io.github.johnnycube.kubekmp.crypto.Sha256
import io.github.johnnycube.kubekmp.stream.ChannelCodec
import io.github.johnnycube.kubekmp.stream.ChannelProtocol
import io.github.johnnycube.kubekmp.stream.ExecExit
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.stream.TerminalSize
import io.github.johnnycube.kubekmp.testing.FakeCall
import io.github.johnnycube.kubekmp.testing.FakeExecErrors
import io.github.johnnycube.kubekmp.testing.FakeLogErrors
import io.github.johnnycube.kubekmp.testing.FakePortForwardErrors
import io.github.johnnycube.kubekmp.testing.FakeWriteErrors
import io.github.johnnycube.kubekmp.testing.Verb
import io.github.johnnycube.kubekmp.transport.EngineKey
import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.SensitiveHeaders
import io.github.johnnycube.kubekmp.transport.ServerEndpoint
import io.github.johnnycube.kubekmp.transport.Timeouts
import io.github.johnnycube.kubekmp.transport.TlsTrust
import io.github.johnnycube.kubekmp.transport.TransportLimits
import io.github.johnnycube.kubekmp.writes.ConnectionTrust
import io.github.johnnycube.kubekmp.writes.KubeWriteApi
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.TrustKind
import io.github.johnnycube.kubekmp.writes.WriteKind
import io.github.johnnycube.kubekmp.yaml.YamlDecodeException
import io.github.johnnycube.kubekmp.yaml.YamlLimits
import io.github.johnnycube.kubekmp.yaml.YamlPosition
import io.ktor.client.engine.HttpClientEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Calls by position, with values that differ: two neighbouring parameters of one type that change places still compile,
 * for a caller with named arguments without any change, and hand a caller without names the wrong value. One call for
 * every public constructor and function with such neighbours; PublicApiTest finds one that is missing here.
 *
 * As PublicApi*.kt, from 1.0 on this file is only added to.
 */
class PositionalCallsTest {
    @Test
    fun coreNames() {
        val gv = GroupVersion("group", "version")
        assertEquals(listOf("group", "version"), listOf(gv.group, gv.version))
        val gvk = GroupVersionKind("group", "version", "Kind")
        assertEquals(listOf("group", "version", "Kind"), listOf(gvk.group, gvk.version, gvk.kind))
        val gvr = GroupVersionResource("group", "version", "resources")
        assertEquals(listOf("group", "version", "resources"), listOf(gvr.group, gvr.version, gvr.resource))
        val key = ObjectKey("namespace", "name")
        assertEquals(listOf("namespace", "name"), listOf(key.namespace, key.name))
        val resource = ResourceRef(gvr, true)
        val ref = ObjectRef(resource, "namespace", "name", "status")
        assertEquals(listOf("namespace", "name", "status"), listOf(ref.namespace, ref.name, ref.subresource))
        val obj = resource.obj("name", "namespace")
        assertEquals(listOf("namespace", "name"), listOf(obj.namespace, obj.name))
        val origin = ServerOrigin.of("https", "host.example", 6443, FINGERPRINT)
        assertEquals(listOf("https", "host.example", FINGERPRINT), listOf(origin.scheme, origin.host, origin.caSpkiSha256))
        val invalid = InvalidPathException(PathComponent.NAME, "reason", "value")
        assertEquals("reason", invalid.reason)
        val limits = JsonLimits(7, 70)
        assertEquals(listOf(7, 70), listOf(limits.maxDepth, limits.maxElements))
    }

    @Test
    fun coreStatus() {
        val cause = StatusCause("reason", "message", "field")
        assertEquals(listOf("reason", "message", "field"), listOf(cause.reason, cause.message, cause.field))
        val details = StatusDetails("name", "group", "kind", "uid", listOf(cause), 5)
        assertEquals(listOf("name", "group", "kind", "uid"), listOf(details.name, details.group, details.kind, details.uid))
        val status = KubeStatus(409, "status", "reason", "message", details, "continue")
        assertEquals(
            listOf("status", "reason", "message", "continue"),
            listOf(status.status, status.reason, status.message, status.continueToken),
        )
        val warning = KubeWarning(299, "agent", "text")
        assertEquals(listOf("agent", "text"), listOf(warning.agent, warning.text))
        val conflict = FieldManagerConflict("field", "manager", "subresource", "apiVersion", "time", "message")
        assertEquals(
            listOf("field", "manager", "subresource", "apiVersion", "time", "message"),
            listOf(conflict.field, conflict.manager, conflict.subresource, conflict.apiVersion, conflict.time, conflict.message),
        )
        val condition = Condition("type", "status", "reason", "message", "time", 3)
        assertEquals(
            listOf("type", "status", "reason", "message", "time"),
            listOf(condition.type, condition.status, condition.reason, condition.message, condition.lastTransitionTime),
        )
        val owner = OwnerReference("apiVersion", "kind", "name", "uid", true)
        assertEquals(listOf("apiVersion", "kind", "name", "uid"), listOf(owner.apiVersion, owner.kind, owner.name, owner.uid))
        val entry = ManagedFieldsEntry("manager", "operation", "apiVersion", "time", "subresource", "fieldsType", null, false)
        assertEquals(
            listOf("manager", "operation", "apiVersion", "time", "subresource", "fieldsType"),
            listOf(entry.manager, entry.operation, entry.apiVersion, entry.time, entry.subresource, entry.fieldsType),
        )
        val column = TableColumn("name", "type", "format", "description", 1)
        assertEquals(
            listOf("name", "type", "format", "description"),
            listOf(column.name, column.type, column.format, column.description),
        )
        val table = KubeTable(listOf(column), emptyList(), "resourceVersion", "continue", 2, false)
        assertEquals(listOf("resourceVersion", "continue"), listOf(table.resourceVersion, table.continueToken))
    }

    @Test
    fun yamlAndTransport() {
        val position = YamlPosition(3, 9)
        assertEquals(listOf(3, 9), listOf(position.line, position.column))
        val error = YamlDecodeException(YamlDecodeException.Kind.Syntax, 3, 9, "reason")
        assertEquals(listOf(3, 9), listOf(error.line, error.column))
        val yaml = YamlLimits(1, 2, 3, 4, 5, 6)
        assertEquals(
            listOf(1, 2, 3, 4, 5, 6),
            listOf(yaml.maxInputChars, yaml.maxDepth, yaml.maxNodes, yaml.maxAliasExpandedNodes, yaml.maxDocuments, yaml.maxKeyChars),
        )
        val limits = TransportLimits(1_000_000, 2_000, 3_000, JsonLimits(), 4_000, 5_000)
        assertEquals(
            listOf(2_000, 3_000, 4_000, 5_000),
            listOf(limits.maxWatchLineBytes, limits.maxWebSocketFrameBytes, limits.maxLogLineBytes, limits.maxStreamBacklogBytes),
        )
        val key = EngineKey(TlsTrust.SystemRoots, "serverName", "clientIdentity", Timeouts(), limits)
        assertEquals(listOf("serverName", "clientIdentity"), listOf(key.serverName, key.clientIdentityId))
        val endpoint = ServerEndpoint.of("https", "host.example", 6443, "/base", false)
        assertEquals(listOf("host.example", "/base"), listOf(endpoint.host, endpoint.basePath))
        assertEquals("x-other: value", "x-other: " + SensitiveHeaders.redact("x-other", "value"))
    }

    @Test
    fun streams() {
        val size = TerminalSize(80, 24)
        assertEquals(listOf(80, 24), listOf(size.columns, size.rows))
        val forward = PortForwardOptions(8080, 4096)
        assertEquals(listOf(8080, 4096), listOf(forward.port, forward.maxBufferedBytes))
        val exec = ExecOptions(listOf("sh"), "container", true, false, true, false, null, ChannelProtocol.OFFERED)
        assertEquals(listOf(true, false, true, false), listOf(exec.stdin, exec.tty, exec.stdout, exec.stderr))
        val resize = ChannelCodec(ChannelProtocol.V5).encodeResize(80, 24).decodeToString()
        assertEquals(true, resize.contains("\"Width\":80") && resize.contains("\"Height\":24"))
    }

    @Test
    fun clientOptions() {
        val list = ListOptions("labels", "fields", 10, "continue", null, null, 30, 1_000)
        assertEquals(
            listOf("labels", "fields", "continue", null),
            listOf(list.labelSelector, list.fieldSelector, list.continueToken, list.resourceVersion),
        )
        assertEquals(listOf(10, 30), listOf(list.limit, list.timeoutSeconds))
        val watch = WatchOptions("labels", "fields", "resourceVersion", ResourceVersionMatch.NOT_OLDER_THAN, false, true, 60)
        assertEquals(listOf("labels", "fields", "resourceVersion"), listOf(watch.labelSelector, watch.fieldSelector, watch.resourceVersion))
        assertEquals(listOf(false, true), listOf(watch.sendInitialEvents, watch.allowWatchBookmarks))
        val initial = WatchOptions.initialEvents("labels", "fields")
        assertEquals(listOf("labels", "fields"), listOf(initial.labelSelector, initial.fieldSelector))
        val preconditions = Preconditions("uid", "resourceVersion")
        assertEquals(listOf("uid", "resourceVersion"), listOf(preconditions.uid, preconditions.resourceVersion))
        val apply = ApplyOptions("manager", true, false, FieldValidation.STRICT)
        assertEquals(listOf(true, false), listOf(apply.force, apply.dryRun))
        val patch = Patch.Apply("{}", "manager", true)
        assertEquals(listOf("{}", "manager"), listOf(patch.body, patch.fieldManager))
        val logs = LogOptions("container", true, false, 10, 20, null, true, 30)
        assertEquals(listOf(true, false), listOf(logs.follow, logs.previous))
        assertEquals(listOf<Long?>(10, 20, 30), listOf(logs.tailLines, logs.sinceSeconds, logs.limitBytes))
        val version = ServerVersion("1", "37", "v1.37.0", "linux/amd64")
        assertEquals(
            listOf("1", "37", "v1.37.0", "linux/amd64"),
            listOf(version.major, version.minor, version.gitVersion, version.platform),
        )
        val kubeList = KubeList(emptyList(), "resourceVersion", "continue", 4)
        assertEquals(listOf("resourceVersion", "continue"), listOf(kubeList.resourceVersion, kubeList.continueToken))
        val page = InformerPage<KubeObject>(emptyList(), "resourceVersion", "continue", emptyList())
        assertEquals(listOf("resourceVersion", "continue"), listOf(page.resourceVersion, page.continueToken))
        val state = LocalPortForwardState(1, 2, 3, null)
        assertEquals(listOf<Long>(2, 3), listOf(state.acceptedConnections, state.failedConnections))
        val raw = RawGet.of(listOf("version"), listOf("a" to "b"), "text/plain", 100)
        assertEquals(listOf("text/plain"), listOf(raw.accept))
        val proxy = ServiceProxyGet.of("namespace", "service", "/path", emptyList(), "port", "https", "text/plain", 100, 5.seconds)
        assertEquals(
            listOf("namespace", "service", "port", "https", "text/plain"),
            listOf(proxy.namespace, proxy.service, proxy.port, proxy.scheme, proxy.accept),
        )
    }

    @Test
    fun configEntries() {
        val cluster = ClusterEntry("name", "https://server.example", "caData", "caFile", false, "serverName", true)
        assertEquals(
            listOf("name", "https://server.example", "caData", "caFile", "serverName"),
            listOf(cluster.name, cluster.server, cluster.certificateAuthorityData, cluster.certificateAuthorityFile, cluster.tlsServerName),
        )
        val context = ContextEntry("name", "cluster", "user", "namespace")
        assertEquals(listOf("name", "cluster", "user", "namespace"), listOf(context.name, context.cluster, context.user, context.namespace))
        val token = Secret("token")
        val key = Secret("key")
        val password = Secret("password")
        val user = UserEntry("name", token, "tokenFile", "certData", "certFile", key, "keyFile", "username", password, null, null, false)
        assertEquals(
            listOf("name", "tokenFile", "certData", "certFile", "keyFile", "username"),
            listOf(user.name, user.tokenFile, user.clientCertificateData, user.clientCertificateFile, user.clientKeyFile, user.username),
        )
        assertEquals(listOf(token, key, password), listOf(user.token, user.clientKeyData, user.password))
        val config = Kubeconfig(emptyList(), emptyList(), emptyList(), "current", listOf("skipped"))
        assertEquals(listOf("current"), listOf(config.currentContext))
        val refused = KubeconfigException(KubeconfigProblem.MALFORMED, "location", "detail")
        assertEquals(listOf("location", "detail"), listOf(refused.location, refused.detail))
        val oidc = CredentialPlan.Oidc("https://issuer.example", "clientId", token, listOf("scope"))
        assertEquals(listOf("https://issuer.example", "clientId"), listOf(oidc.issuerUrl, oidc.clientId))
        val session = CredentialPlan.ImportedOidcSession(oidc, token, key)
        assertEquals(listOf(token, key), listOf(session.idToken, session.refreshToken))
        val exec = CredentialPlan.UnsupportedExec("command", listOf("arg"), listOf("ENV"))
        assertEquals(listOf(listOf("arg"), listOf("ENV")), listOf(exec.args, exec.envNames))
        val eks = CloudLogin.Eks("cluster", "region", "role", "profile", listOf("dropped"))
        assertEquals(listOf("cluster", "region", "role", "profile"), listOf(eks.clusterName, eks.region, eks.roleArn, eks.profile))
        val aks = CloudLogin.Aks("server", "client", "tenant", AzureEnvironment.PUBLIC, listOf("dropped"))
        assertEquals(listOf("server", "client", "tenant"), listOf(aks.serverId, aks.clientId, aks.tenantId))
        val report = ContextReport(
            "context", "cluster", "user", "namespace", true, null, TlsMode.SYSTEM_ROOTS, "serverName", AuthKind.ANONYMOUS,
            CredentialPlan.Anonymous, "issuer.example", emptyList(),
        )
        assertEquals(
            listOf("context", "cluster", "user", "namespace", "serverName", "issuer.example"),
            listOf(report.contextName, report.clusterName, report.userName, report.namespace, report.tlsServerName, report.issuerHost),
        )
    }

    @Test
    fun oidc() {
        val identity = OidcIdentity("https://issuer.example", "clientId", setOf("scope"), SESSION)
        assertEquals(
            listOf("https://issuer.example", "clientId", SESSION),
            listOf(identity.issuer, identity.clientId, identity.importedSessionId),
        )
        val error = CallbackResult.ProviderError("error", "description")
        assertEquals(listOf("error", "description"), listOf(error.error, error.description))
        val code = Secret("code")
        val verifier = Secret("verifier")
        val success = CallbackResult.Success(code, verifier, "http://localhost:8000")
        assertEquals(listOf(code, verifier), listOf(success.code, success.codeVerifier))
        assertEquals(false, ProviderMetadata.issuerMatches("https://issuer.example", "https://other.example"))
        assertEquals(1_300, TokenExpiry.expiresAt(null, 300, 1_000))
        val id = Secret("id")
        val refresh = Secret("refresh")
        val access = Secret("access")
        val response = TokenResponse(id, refresh, access, 300)
        assertEquals(listOf(id, refresh, access), listOf(response.idToken, response.refreshToken, response.accessToken))
        val tokens = TokenSet(id, refresh, 2_000, 1_000, access, false)
        assertEquals(listOf(id, refresh, access), listOf(tokens.idToken, tokens.refreshToken, tokens.accessToken))
        assertEquals(listOf<Long>(2_000, 1_000), listOf(tokens.expiresAtEpochSeconds, tokens.obtainedAtEpochSeconds))
        val loggedIn = LoggedInIdentity(identity, "issuer", "subject", "email", "username")
        assertEquals(
            listOf("issuer", "subject", "email", "username"),
            listOf(loggedIn.issuer, loggedIn.subject, loggedIn.email, loggedIn.preferredUsername),
        )
        val loginError = LoginResult.ProviderError("error", "description")
        assertEquals(listOf("error", "description"), listOf(loginError.error, loginError.description))
    }

    @Test
    fun fakes() {
        val call = FakeCall(Verb.PATCH, "/path", null, "body", "contentType")
        assertEquals(listOf("/path", "body", "contentType"), listOf(call.path, call.body, call.contentType))
        val forbidden = FakeExecErrors.forbidden("pod", "namespace", "user").status.message.orEmpty()
        assertEquals(true, "\"user\"" in forbidden && "\"pod\"" in forbidden && "\"namespace\"" in forbidden)
        val errors: List<KubeException.Api> = listOf(
            FakeExecErrors.unknownContainer("pod", "container"),
            FakeLogErrors.containerNotStarted("pod", "container", "reason"),
            FakeLogErrors.noPreviousContainer("pod", "container"),
            FakeLogErrors.unknownContainer("pod", "container"),
            FakePortForwardErrors.forbidden("pod", "namespace", "user"),
            FakePortForwardErrors.podEnded("pod", "namespace"),
            FakeWriteErrors.invalid("Kind", "name", emptyList(), "group"),
            FakeWriteErrors.modified("resources", "name", "group"),
        )
        errors.forEach { assertEquals(true, it.status.message.orEmpty().contains("pod") || it.status.message.orEmpty().contains("name")) }
    }

    @Test
    fun valuesOfTheClientAndTheWrites() {
        val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), true)
        val info = ApiResourceInfo(pods, "Pod", setOf("get"), "pod", listOf("po"), listOf("all"), emptyList(), true)
        assertEquals(listOf("Pod", "pod"), listOf(info.kind, info.singularName))
        assertEquals(listOf(listOf("po"), listOf("all")), listOf(info.shortNames, info.categories))
        val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), true)
        val index = DiscoveryIndex(listOf(ApiResourceInfo(deployments, "Deployment", setOf("get"))))
        assertEquals(listOf("Deployment"), index.versionsOf("apps", "deployments").map { it.kind })
        val result = ExecResult(ExecExit(0, KubeStatus(200)), ByteArray(1), ByteArray(2), false)
        assertEquals(listOf(1, 2), listOf(result.stdout.size, result.stderr.size))
        val trust = ConnectionTrust(TrustKind.SYSTEM_ROOTS)
        val write = OutgoingWrite(
            WriteKind.PATCH, "PATCH", "https://server.example", "serverName", trust, "group", "version", "resources", "status",
            "namespace", "name", emptyList(), "contentType", ByteArray(0), 2, emptyList(),
        )
        assertEquals(
            listOf("PATCH", "https://server.example", "serverName", "group", "version", "resources", "status", "namespace", "name"),
            listOf(
                write.method, write.server, write.tlsServerName, write.group, write.version, write.resource, write.subresource,
                write.namespace, write.name,
            ),
        )
        assertEquals("contentType", write.contentType)
    }

    private companion object {
        val FINGERPRINT = "ab".repeat(32)
        const val SESSION = "imported-session-1"
    }

    @Suppress("unused", "UNUSED_VARIABLE")
    @OptIn(KubeWriteApi::class)
    private suspend fun compiledOnly(
        entries: List<ManagedFieldsEntry>,
        path: List<PathStep>,
        obj: KubeObject,
        fetcher: DiscoveryFetcher,
        pool: EnginePool<HttpClientEngine>,
        trust: ConnectionTrust,
        claims: IdTokenClaims,
        identity: OidcIdentity,
        pkce: PkceChallenge,
        random: SecureRandomBytes,
        sha256: Sha256,
    ) {
        val listKeys: List<String>? = ManagedFields.listKeys(entries, path, obj)
        val owners: List<Owner> = ManagedFields.owners(entries, path, obj)
        val fetched: DiscoveryFetch = fetcher.fetch("/api", "application/json", "etag")
        val engines = KubeEngines(pool, pool)
        val write = OutgoingWrite(
            WriteKind.CREATE, "POST", "https://server.example", "serverName", trust, "group", "version", "resources", "status",
            "namespace", "name", emptyList(), "contentType", ByteArray(0), 1,
        )
        val problem: IdTokenProblem? = claims.validate("https://issuer.example", "clientId", Secret("nonce"), 1_000, 60)
        val pending = PendingAuthorization.create(identity, "http://localhost:8000", random, sha256, 1_000, 600)
        val url: String = AuthorizationRequest.buildUrl(
            "https://issuer.example/auth",
            identity,
            "http://localhost:8000",
            Secret("state"),
            Secret("nonce"),
            pkce,
            emptyMap(),
        )
    }
}
