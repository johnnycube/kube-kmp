@file:Suppress("unused", "UNUSED_VARIABLE", "UNUSED_PARAMETER")

package io.github.johnnycube.kubekmp.consumer

import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DeleteCollectionResult
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.FieldValidation
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.Preconditions
import io.github.johnnycube.kubekmp.client.PropagationPolicy
import io.github.johnnycube.kubekmp.client.ResourceVersionMatch
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.Condition
import io.github.johnnycube.kubekmp.core.FieldManagerConflict
import io.github.johnnycube.kubekmp.core.FieldSet
import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.GroupVersionKind
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.InvalidUrlException
import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeFenceRefusedException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.KubeWarning
import io.github.johnnycube.kubekmp.core.ManagedFields
import io.github.johnnycube.kubekmp.core.ManagedFieldsEntry
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.Owner
import io.github.johnnycube.kubekmp.core.OwnerReference
import io.github.johnnycube.kubekmp.core.PathComponent
import io.github.johnnycube.kubekmp.core.PathStep
import io.github.johnnycube.kubekmp.core.ResourcePaths
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.Scope
import io.github.johnnycube.kubekmp.core.Secret
import io.github.johnnycube.kubekmp.core.ServerOrigin
import io.github.johnnycube.kubekmp.core.Sha256Fingerprint
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.StatusCause
import io.github.johnnycube.kubekmp.core.StatusCauseReasons
import io.github.johnnycube.kubekmp.core.StatusDetails
import io.github.johnnycube.kubekmp.core.StatusReasons
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchDecoder
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.core.UnauthenticatedReason
import io.github.johnnycube.kubekmp.core.UrlProblem
import io.github.johnnycube.kubekmp.core.WarningsCollected
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvents
import io.github.johnnycube.kubekmp.core.WatchFrame
import io.github.johnnycube.kubekmp.core.WebUrl
import io.github.johnnycube.kubekmp.core.collectWarnings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Every public declaration of kube-kmp-core, used as a consumer uses it: with named arguments and explicit types. The files
// PublicApi*.kt are compiled, never run. The ABI dumps hold compiled code to the API; these files hold source code to it,
// which also breaks when a parameter gets another name or loses its default, a type becomes nullable or an opt-in is asked
// for.
//
// From 1.0 on these files are only added to. A change that needs a line of them changed or removed is a break and needs a
// new major version. PublicApiTest finds a declaration of the dumps that none of them uses, so a new one has to be added.
// The order of parameters is PositionalCallsTest's, which runs.

/** A `const` of the library can be one of the consumer's, or stand in an annotation. */
private const val PAGE: Int = KubeLimits.DEFAULT_PAGE_LIMIT

private class CoreApi {
    fun groupsAndVersions() {
        val gv = GroupVersion(group = "apps", version = "v1")
        val parsed: GroupVersion = GroupVersion.parse(apiVersion = "apps/v1")
        val maybe: GroupVersion? = GroupVersion.parseOrNull(apiVersion = "apps/v1")
        val texts: List<Any> = listOf(gv.group, gv.version, gv.isCore, gv.apiVersion)
        val gvk = GroupVersionKind(group = "apps", version = "v1", kind = "Deployment")
        val kindParts: List<Any> = listOf(gvk.group, gvk.version, gvk.kind, gvk.groupVersion)
        val gvr = GroupVersionResource(group = "apps", version = "v1", resource = "deployments")
        val resourceParts: List<Any> = listOf(gvr.group, gvr.version, gvr.resource, gvr.groupVersion)
    }

    fun references(obj: KubeObject) {
        val gvr = GroupVersionResource(group = "", version = "v1", resource = "pods")
        val ref = ResourceRef(resource = gvr, namespaced = true)
        val parts: List<Any> = listOf(ref.resource, ref.namespaced)
        val inNamespace: CollectionRef = ref.inNamespace(namespace = "shop")
        val all: CollectionRef = ref.allNamespaces()
        val cluster: CollectionRef = ref.clusterWide()
        val named: ObjectRef = ref.obj(name = "api-1", namespace = "shop")
        val unnamespaced: ObjectRef = ref.obj(name = "node-1")
        val of: ObjectRef = ref.of(obj = obj)
        val collection = CollectionRef(resource = ref, scope = Scope.Namespace(name = "shop"))
        val collectionParts: List<Any?> = listOf(collection.resource, collection.scope, collection.namespace)
        val item: ObjectRef = collection.obj(name = "api-1")
        val scopes: List<Scope> = listOf(Scope.Cluster, Scope.AllNamespaces, Scope.Namespace(name = "shop"))
        val namespaceName: String = Scope.Namespace(name = "shop").name
        val full = ObjectRef(resource = ref, namespace = "shop", name = "api-1", subresource = "log")
        val short = ObjectRef(resource = ref, namespace = null, name = "api-1")
        val objectParts: List<Any?> = listOf(full.resource, full.namespace, full.name, full.subresource, full.collection, full.key)
        val sub: ObjectRef = full.subresource(subresource = "status")
        val key = ObjectKey(namespace = "shop", name = "api-1")
        val keyParts: List<String?> = listOf(key.namespace, key.name)
    }

    fun paths(collection: CollectionRef, item: ObjectRef) {
        val root: String = ResourcePaths.groupVersionRoot(groupVersion = GroupVersion(group = "", version = "v1"))
        val list: String = ResourcePaths.collection(ref = collection)
        val one: String = ResourcePaths.item(ref = item)
        val raw: String = ResourcePaths.raw(segments = listOf("api", "v1"))
        val segment: String = ResourcePaths.requireSegment(value = "pods", component = PathComponent.RESOURCE)
        val valid: Boolean = ResourcePaths.isValidSegment(value = "pods")
        val namespace: String = ResourcePaths.requireNamespace(value = "shop")
        val validNamespace: Boolean = ResourcePaths.isValidNamespace(value = "shop")
        val components: List<PathComponent> = listOf(
            PathComponent.GROUP,
            PathComponent.NAME,
            PathComponent.NAMESPACE,
            PathComponent.RESOURCE,
            PathComponent.SEGMENT,
            PathComponent.SUBRESOURCE,
            PathComponent.VERSION,
        )
        val invalid = InvalidPathException(component = PathComponent.NAME, reason = "empty", value = "")
        val invalidParts: List<Any> = listOf(invalid.component, invalid.reason)
    }

    fun objects(raw: JsonObject, other: KubeObject) {
        val obj = KubeObject(raw = raw, truncated = false)
        val plain = KubeObject(raw = raw)
        val parsed: KubeObject = KubeObject.parse(text = "{}", limits = JsonLimits(maxDepth = 64, maxElements = 1000))
        val byDefault: KubeObject = KubeObject.parse(text = "{}")
        val annotation: String = KubeObject.LAST_APPLIED_ANNOTATION
        val tree: JsonObject = obj.raw
        val truncated: Boolean = obj.truncated
        val identity: List<String?> = listOf(obj.apiVersion, obj.kind, obj.name, obj.namespace, obj.uid, obj.resourceVersion)
        val parts: List<JsonObject?> = listOf(obj.metadata, obj.spec, obj.status)
        val numbers: List<Long?> = listOf(obj.generation, obj.observedGeneration)
        val times: List<String?> = listOf(obj.creationTimestamp, obj.deletionTimestamp)
        val terminating: Boolean = obj.isTerminating
        val labels: Map<String, String> = obj.labels
        val annotations: Map<String, String> = obj.annotations
        val finalizers: List<String> = obj.finalizers
        val owners: List<OwnerReference> = obj.ownerReferences
        val controller: OwnerReference? = obj.controller
        val conditions: List<Condition> = obj.conditions
        val ready: Condition? = obj.condition(type = "Ready")
        val gvk: GroupVersionKind? = obj.groupVersionKind
        val key: ObjectKey? = obj.key
        val same: Boolean = obj.isSameVersionAs(other = other)
        val element: JsonElement? = obj.element("spec", "replicas")
        val text: String? = obj.string("status", "phase")
        val long: Long? = obj.long("spec", "replicas")
        val flag: Boolean? = obj.boolean("spec", "paused")
        val objectAt: JsonObject? = obj.objectAt("spec")
        val arrayAt: JsonArray? = obj.arrayAt("spec", "containers")
        val map: Map<String, String> = obj.stringMap("spec", "nodeSelector")
        val list: List<String> = obj.stringList("spec", "args")
        val slim: KubeObject = obj.slimmed()
    }

    fun ownersAndConditions() {
        val owner = OwnerReference(apiVersion = "apps/v1", kind = "ReplicaSet", name = "web-1", uid = "u", controller = true)
        val ownerParts: List<Any> = listOf(owner.apiVersion, owner.kind, owner.name, owner.uid, owner.controller)
        val condition = Condition(
            type = "Ready",
            status = "True",
            reason = "Ok",
            message = "ready",
            lastTransitionTime = "2026-12-22T00:00:00Z",
            observedGeneration = 2,
        )
        val short = Condition(type = "Ready", status = "True")
        val parts: List<Any?> = listOf(
            condition.type,
            condition.status,
            condition.reason,
            condition.message,
            condition.lastTransitionTime,
            condition.observedGeneration,
        )
    }

    fun status(json: JsonObject) {
        val cause = StatusCause(reason = StatusCauseReasons.FIELD_VALUE_INVALID, message = "bad", field = "spec.replicas")
        val noCause = StatusCause()
        val causeParts: List<String?> = listOf(cause.reason, cause.message, cause.field)
        val causeReasons: List<String> = listOf(
            StatusCauseReasons.FIELD_MANAGER_CONFLICT, StatusCauseReasons.FIELD_VALUE_INVALID,
            StatusCauseReasons.FIELD_VALUE_REQUIRED, StatusCauseReasons.FIELD_VALUE_DUPLICATE,
            StatusCauseReasons.FIELD_VALUE_NOT_FOUND, StatusCauseReasons.FIELD_VALUE_NOT_SUPPORTED,
            StatusCauseReasons.FIELD_VALUE_FORBIDDEN, StatusCauseReasons.FIELD_VALUE_TOO_LONG,
            StatusCauseReasons.FIELD_VALUE_TOO_MANY, StatusCauseReasons.FIELD_VALUE_TYPE_INVALID,
        )
        val causeObject: Any = StatusCauseReasons
        val conflict = FieldManagerConflict(
            field = ".spec.replicas",
            manager = "kubectl",
            subresource = null,
            apiVersion = "apps/v1",
            time = "2026-12-22T00:00:00Z",
            message = "conflict",
        )
        val noConflict = FieldManagerConflict()
        val conflictParts: List<String?> = listOf(
            conflict.field,
            conflict.manager,
            conflict.subresource,
            conflict.apiVersion,
            conflict.time,
            conflict.message,
        )
        val details = StatusDetails(
            name = "web",
            group = "apps",
            kind = "deployments",
            uid = "u",
            causes = listOf(cause),
            retryAfterSeconds = 1,
        )
        val noDetails = StatusDetails()
        val detailParts: List<Any?> = listOf(
            details.name,
            details.group,
            details.kind,
            details.uid,
            details.causes,
            details.retryAfterSeconds,
        )
        val reasons: List<String> = listOf(
            StatusReasons.UNAUTHORIZED, StatusReasons.FORBIDDEN, StatusReasons.NOT_FOUND, StatusReasons.ALREADY_EXISTS,
            StatusReasons.CONFLICT, StatusReasons.GONE, StatusReasons.EXPIRED, StatusReasons.INVALID, StatusReasons.BAD_REQUEST,
            StatusReasons.TOO_MANY_REQUESTS, StatusReasons.SERVER_TIMEOUT, StatusReasons.TIMEOUT,
        )
        val reasonObject: Any = StatusReasons
        val status = KubeStatus(
            code = 409,
            status = "Failure",
            reason = StatusReasons.CONFLICT,
            message = "conflict",
            details = details,
            continueToken = null,
        )
        val short = KubeStatus(code = 200)
        val statusParts: List<Any?> = listOf(
            status.code,
            status.status,
            status.reason,
            status.message,
            status.details,
            status.continueToken,
            status.isSuccess,
        )
        val fromJson: KubeStatus = KubeStatus.fromJson(json = json, fallbackCode = 500)
        val fromJsonByDefault: KubeStatus = KubeStatus.fromJson(json = json)
        val isStatus: Boolean = KubeStatus.isStatus(json = json)
    }

    fun failures(status: KubeStatus, fingerprint: Sha256Fingerprint, warning: KubeWarning) {
        val api = KubeException.Api(status = status, retryAfterHeaderSeconds = 5)
        val apiShort = KubeException.Api(status = status)
        val withWarnings = KubeException.Api(status = status, retryAfterHeaderSeconds = null, warnings = listOf(warning))
        val apiParts: List<Any?> = listOf(
            api.status,
            api.warnings,
            api.code,
            api.details,
            api.retryAfterSeconds,
            api.causes,
            api.fieldManagerConflicts,
        )
        val apiFlags: List<Boolean> = listOf(
            api.isUnauthorized, api.isCredentialRejection, api.isForbidden, api.isNotFound, api.isFieldManagerConflict,
            api.isConflict, api.isStaleConflict, api.isAlreadyExists, api.isGone, api.isInvalid, api.isBadRequest,
            api.isTooManyRequests, api.isServerTimeout, api.isApplySchemaError, api.isRetryable,
        )
        val cause = IllegalStateException("cause")
        val unauthenticated = KubeException.Unauthenticated(
            reason = UnauthenticatedReason.REJECTED,
            detail = "expired",
            cause = cause,
        )
        val unauthenticatedShort = KubeException.Unauthenticated(reason = UnauthenticatedReason.LOGIN_REQUIRED)
        val renewed = KubeException.Unauthenticated(
            reason = UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
            detail = null,
            cause = null,
            credentialsRenewed = true,
        )
        val unauthenticatedParts: List<Any?> = listOf(unauthenticated.reason, unauthenticated.detail, renewed.credentialsRenewed)
        val transport = KubeException.Transport(failure = TransportFailure.Tls, message = "tls", cause = cause)
        val transportShort = KubeException.Transport(failure = TransportFailure.Unreachable)
        val failure: TransportFailure = transport.failure
        val decode = KubeException.Decode(message = "bad json")
        val notSent = KubeException.NotSent(reason = NotSentReason.CHECK_FAILED, attempt = 1, cause = cause)
        val notSentShort = KubeException.NotSent(reason = NotSentReason.REFUSED, attempt = 2)
        val notSentParts: List<Any> = listOf(notSent.reason, notSent.attempt)
        val kinds: String = when (val e: KubeException = api) {
            is KubeException.Api -> "api"
            is KubeException.Unauthenticated -> "unauthenticated"
            is KubeException.Transport -> "transport"
            is KubeException.Decode -> "decode"
            is KubeException.NotSent -> "not sent"
        }
        val failures: List<TransportFailure> = listOf(
            TransportFailure.Tls,
            TransportFailure.CaChanged(pinnedSpkiSha256 = setOf(fingerprint), presentedSpkiSha256 = listOf(fingerprint)),
            TransportFailure.Timeout(phase = TimeoutPhase.CONNECT),
            TransportFailure.Unreachable,
            TransportFailure.ConnectionLost,
            TransportFailure.ResponseTooLarge(limit = SizeLimit.BODY, limitBytes = KubeLimits.MAX_BODY_BYTES),
            TransportFailure.RedirectRefused,
            TransportFailure.InsecureTransportRefused,
            TransportFailure.Protocol(detail = "bad frame"),
        )
        val caChanged = TransportFailure.CaChanged(pinnedSpkiSha256 = setOf(fingerprint), presentedSpkiSha256 = emptyList())
        val caParts: List<Any> = listOf(caChanged.pinnedSpkiSha256, caChanged.presentedSpkiSha256)
        val phase: TimeoutPhase = TransportFailure.Timeout(phase = TimeoutPhase.READ).phase
        val tooLarge = TransportFailure.ResponseTooLarge(limit = SizeLimit.WATCH_LINE, limitBytes = 1)
        val tooLargeParts: List<Any> = listOf(tooLarge.limit, tooLarge.limitBytes)
        val detail: String = TransportFailure.Protocol(detail = "x").detail
        val phases: List<TimeoutPhase> = listOf(TimeoutPhase.CONNECT, TimeoutPhase.READ, TimeoutPhase.REQUEST, TimeoutPhase.WATCH_IDLE)
        val limits: List<SizeLimit> = listOf(SizeLimit.BODY, SizeLimit.STREAM_BACKLOG, SizeLimit.WATCH_LINE, SizeLimit.WEBSOCKET_FRAME)
        val reasons: List<Any> = listOf(
            NotSentReason.CHECK_FAILED,
            NotSentReason.REFUSED,
            UnauthenticatedReason.CREDENTIALS_UNAVAILABLE,
            UnauthenticatedReason.LOGIN_REQUIRED,
            UnauthenticatedReason.REJECTED,
        )
        val fence: IllegalStateException = KubeFenceRefusedException()
        val closed = KubeClientClosedException(maybeSent = true)
        val maybeSent: Boolean = closed.maybeSent
    }

    fun fingerprintsAndSecrets(bytes: ByteArray) {
        val parsed: Sha256Fingerprint = Sha256Fingerprint.parse(text = "00".repeat(32))
        val maybe: Sha256Fingerprint? = Sha256Fingerprint.parseOrNull(text = "zz")
        val fromBytes: Sha256Fingerprint = Sha256Fingerprint.fromBytes(bytes = bytes)
        val hex: String = parsed.hex
        val secret = Secret(value = "token")
        val revealed: String = secret.reveal()
        val empty: Boolean = secret.isEmpty
    }

    fun origins() {
        val origin: ServerOrigin = ServerOrigin.of(scheme = "https", host = "192.0.2.1", port = 6443, caSpkiSha256 = null)
        val short: ServerOrigin = ServerOrigin.of(scheme = "https", host = "192.0.2.1", port = 6443)
        val port: Int = ServerOrigin.defaultPort(scheme = "https")
        val parts: List<Any?> = listOf(origin.scheme, origin.host, origin.port, origin.caSpkiSha256, origin.isHttps, origin.endpoint)
        val same: Boolean = origin.sameEndpoint(other = short)
        val pinned: ServerOrigin = origin.withCaSpkiSha256(fingerprint = "ab")
        val url: WebUrl = WebUrl.parse(text = "https://example.org/a?b#c")
        val maybe: WebUrl? = WebUrl.parseOrNull(text = "nope")
        val urlParts: List<Any?> = listOf(
            url.scheme, url.host, url.port, url.path, url.query, url.fragment, url.hasUserInfo, url.origin, url.isHttps,
        )
        val problems: List<UrlProblem> = listOf(
            UrlProblem.DOT_SEGMENT,
            UrlProblem.EMPTY,
            UrlProblem.ILLEGAL_CHARACTER,
            UrlProblem.INVALID_HOST,
            UrlProblem.INVALID_PORT,
            UrlProblem.MISSING_SCHEME,
            UrlProblem.TOO_LONG,
            UrlProblem.UNSUPPORTED_SCHEME,
        )
        val invalid = InvalidUrlException(problem = UrlProblem.EMPTY)
        val problem: UrlProblem = invalid.problem
    }

    fun limits() {
        val longs: List<Long> = listOf(KubeLimits.MAX_BODY_BYTES)
        val ints: List<Int> = listOf(
            KubeLimits.MAX_WATCH_LINE_BYTES, KubeLimits.MAX_LOG_LINE_BYTES, KubeLimits.MAX_WEBSOCKET_FRAME_BYTES,
            KubeLimits.MAX_STREAM_BACKLOG_BYTES, KubeLimits.MAX_JSON_DEPTH, KubeLimits.MAX_JSON_ELEMENTS, PAGE,
            KubeLimits.MAX_WARNINGS, KubeLimits.MAX_WARNING_TEXT_CHARS,
        )
        val limitsObject: Any = KubeLimits
        val json = JsonLimits(maxDepth = 64, maxElements = 1000)
        val short = JsonLimits(maxDepth = 64)
        val parts: List<Int> = listOf(json.maxDepth, json.maxElements)
        val placeholder: String = JsonLimits.PLACEHOLDER_KEY
    }

    fun managedFields(obj: KubeObject, entry: ManagedFieldsEntry, set: FieldSet) {
        val names: List<String> = listOf(ManagedFields.APPLY, ManagedFields.UPDATE, ManagedFields.FIELDS_V1)
        val bounds: List<Int> = listOf(ManagedFields.MAX_DEPTH, ManagedFields.MAX_NODES, ManagedFields.MAX_ELEMENT_CHARS)
        val entries: List<ManagedFieldsEntry> = ManagedFields.of(obj = obj)
        val path: List<PathStep> = listOf(PathStep.Field(name = "spec"), PathStep.Index(index = 0))
        val owners: List<Owner> = ManagedFields.owners(entries = entries, path = path, obj = obj)
        val ownersOf: List<Owner> = ManagedFields.owners(obj = obj, path = path)
        val keys: List<String>? = ManagedFields.listKeys(entries = entries, path = path, obj = obj)
        val built = ManagedFieldsEntry(
            manager = "kubectl",
            operation = ManagedFields.APPLY,
            apiVersion = "apps/v1",
            time = null,
            subresource = null,
            fieldsType = ManagedFields.FIELDS_V1,
            fields = set,
            fieldsUnreadable = false,
        )
        val entryParts: List<Any?> = listOf(
            entry.manager, entry.operation, entry.apiVersion, entry.time, entry.subresource, entry.fieldsType, entry.fields,
            entry.fieldsUnreadable, entry.isApply,
        )
        val fieldName: String = PathStep.Field(name = "spec").name
        val index: Int = PathStep.Index(index = 1).index
        val owner = Owner(entry = entry, coverage = Owner.Coverage.FIELD)
        val ownerParts: List<Any> = listOf(owner.entry, owner.coverage)
        val coverages: List<Owner.Coverage> = listOf(Owner.Coverage.ENCLOSING, Owner.Coverage.FIELD, Owner.Coverage.PART)
        val setParts: List<Any> = listOf(set.isMember, set.children, set.size, set.isEmpty)
        val members: List<List<FieldSet.Element>> = set.members()
        val coverage: Owner.Coverage? = set.coverage(path = path, obj = obj)
        val setKeys: List<String>? = set.listKeys(path = path, obj = obj)
        val empty: FieldSet = FieldSet.EMPTY
        val elements: List<FieldSet.Element> = listOf(
            FieldSet.Element.Field(name = "spec"),
            FieldSet.Element.Key(fields = JsonObject(emptyMap())),
            FieldSet.Element.Value(value = JsonPrimitive("a")),
            FieldSet.Element.Index(index = 0),
        )
        val formatted: String = FieldSet.format(path = elements)
        val elementParts: List<Any> = listOf(
            FieldSet.Element.Field(name = "a").name,
            FieldSet.Element.Key(fields = JsonObject(emptyMap())).fields,
            FieldSet.Element.Value(value = JsonPrimitive(1)).value,
            FieldSet.Element.Index(index = 1).index,
        )
    }

    fun tables(json: JsonObject, obj: KubeObject, event: WatchEvent<TableRow>) {
        val column = TableColumn(name = "Name", type = "string", format = "name", description = "the name", priority = 0)
        val shortColumn = TableColumn(name = "Age", type = "date")
        val columnParts: List<Any?> = listOf(column.name, column.type, column.format, column.description, column.priority)
        val row = TableRow(cells = listOf(JsonPrimitive("web")), obj = obj)
        val rowParts: List<Any?> = listOf(row.cells, row.obj, row.key)
        val table = KubeTable(
            columns = listOf(column),
            rows = listOf(row),
            resourceVersion = "1",
            continueToken = null,
            remainingItemCount = null,
            serverRendered = true,
        )
        val shortTable = KubeTable(columns = listOf(column), rows = listOf(row))
        val tableParts: List<Any?> = listOf(
            table.columns,
            table.rows,
            table.resourceVersion,
            table.continueToken,
            table.remainingItemCount,
            table.serverRendered,
        )
        val synthesized: List<TableColumn> = KubeTable.SYNTHESIZED_COLUMNS
        val isTable: Boolean = KubeTable.isTable(json = json)
        val fromJson: KubeTable = KubeTable.fromJson(json = json, truncated = false)
        val fromJsonByDefault: KubeTable = KubeTable.fromJson(json = json)
        val fromTableOrList: KubeTable = KubeTable.fromTableOrList(json = json, truncated = false)
        val fromTableOrListByDefault: KubeTable = KubeTable.fromTableOrList(json = json)
        val synthesizedRow: TableRow = KubeTable.synthesizeRow(obj = obj)
        val watchEvent = TableWatchEvent(columns = listOf(column), event = event, serverRendered = false)
        val shortWatchEvent = TableWatchEvent(columns = listOf(column), event = event)
        val watchParts: List<Any> = listOf(watchEvent.columns, watchEvent.event, watchEvent.serverRendered)
        val decoder = TableWatchDecoder(slim = true, limits = JsonLimits(), initialColumns = emptyList())
        val shortDecoder = TableWatchDecoder()
        val decoded: List<TableWatchEvent> = decoder.decode(line = "{}")
        val columns: List<TableColumn> = decoder.columns
    }

    fun watches(obj: KubeObject, status: KubeStatus) {
        val events: List<WatchEvent<KubeObject>> = listOf(
            WatchEvent.Added(obj = obj),
            WatchEvent.Modified(obj = obj),
            WatchEvent.Deleted(obj = obj),
            WatchEvent.Bookmark(resourceVersion = "1", initialEventsEnd = true),
            WatchEvent.Bookmark(resourceVersion = "2"),
        )
        val objects: List<Any> = listOf(
            WatchEvent.Added(obj = obj).obj,
            WatchEvent.Modified(obj = obj).obj,
            WatchEvent.Deleted(obj = obj).obj,
        )
        val bookmark = WatchEvent.Bookmark(resourceVersion = "1")
        val bookmarkParts: List<Any> = listOf(bookmark.resourceVersion, bookmark.initialEventsEnd)
        val frames: List<WatchFrame<KubeObject>> = listOf(
            WatchFrame.Event(event = WatchEvent.Added(obj = obj)),
            WatchFrame.Error(status = status),
            WatchFrame.Skipped(type = "UNKNOWN"),
        )
        val frameParts: List<Any?> = listOf(
            WatchFrame.Event(event = bookmark).event,
            WatchFrame.Error(status = status).status,
            WatchFrame.Skipped(type = null).type,
        )
        val annotation: String = WatchEvents.INITIAL_EVENTS_END_ANNOTATION
        val frame: WatchFrame<KubeObject> = WatchEvents.parseLine(line = "{}", limits = JsonLimits())
        val frameByDefault: WatchFrame<KubeObject> = WatchEvents.parseLine(line = "{}")
        val event: WatchEvent<KubeObject>? = WatchEvents.eventOrThrow(frame = frame)
    }

    suspend fun warnings() {
        val warning = KubeWarning(code = 299, agent = "-", text = "deprecated")
        val parts: List<Any> = listOf(warning.code, warning.agent, warning.text)
        val collected: WarningsCollected<Int> = collectWarnings { 1 }
        val built = WarningsCollected(value = 1, warnings = listOf(warning), truncated = false)
        val collectedParts: List<Any> = listOf(collected.value, collected.warnings, collected.truncated)
    }

    fun writeOptions(obj: KubeObject, status: KubeStatus) {
        val write = WriteOptions(dryRun = true, fieldManager = "app", fieldValidation = FieldValidation.STRICT)
        val shortWrite = WriteOptions(dryRun = true)
        val writeParts: List<Any?> = listOf(write.dryRun, write.fieldManager, write.fieldValidation)
        val validations: List<String> = listOf(FieldValidation.IGNORE, FieldValidation.STRICT, FieldValidation.WARN).map { it.value }
        val create = CreateOptions(write = write)
        val createShort = CreateOptions()
        val update = UpdateOptions(write = write)
        val updateShort = UpdateOptions()
        val patch = PatchOptions(write = write)
        val patchShort = PatchOptions()
        val writes: List<WriteOptions> = listOf(create.write, update.write, patch.write)
        val preconditions = Preconditions(uid = "u", resourceVersion = "1")
        val noPreconditions = Preconditions()
        val preconditionParts: List<String?> = listOf(preconditions.uid, preconditions.resourceVersion)
        val delete = DeleteOptions(
            gracePeriodSeconds = 0,
            propagationPolicy = PropagationPolicy.FOREGROUND,
            preconditions = preconditions,
            dryRun = false,
        )
        val deleteShort = DeleteOptions(gracePeriodSeconds = 0)
        val deleteParts: List<Any?> = listOf(delete.gracePeriodSeconds, delete.propagationPolicy, delete.preconditions, delete.dryRun)
        val policies: List<String> = listOf(PropagationPolicy.BACKGROUND, PropagationPolicy.FOREGROUND, PropagationPolicy.ORPHAN)
            .map { it.value }
        val list = ListOptions(
            labelSelector = "app=web",
            fieldSelector = "status.phase=Running",
            limit = PAGE,
            continueToken = null,
            resourceVersion = "0",
            resourceVersionMatch = ResourceVersionMatch.NOT_OLDER_THAN,
            timeoutSeconds = 10,
            maxBodyBytes = 1024,
        )
        val shortList = ListOptions(labelSelector = "app=web")
        val listParts: List<Any?> = listOf(
            list.labelSelector,
            list.fieldSelector,
            list.limit,
            list.continueToken,
            list.resourceVersion,
            list.resourceVersionMatch,
            list.timeoutSeconds,
            list.maxBodyBytes,
        )
        val next: ListOptions = list.nextPage(token = "t")
        val matches: List<String> = listOf(ResourceVersionMatch.EXACT, ResourceVersionMatch.NOT_OLDER_THAN).map { it.value }
    }

    fun patchesAndResults(obj: KubeObject, status: KubeStatus) {
        val patches: List<Patch> = listOf(
            Patch.Json(body = "[]"),
            Patch.Merge(body = "{}"),
            Patch.StrategicMerge(body = "{}"),
            Patch.Apply(body = "{}", fieldManager = "app", force = true),
            Patch.Apply(body = "{}", fieldManager = "app"),
        )
        val patch: Patch = patches.first()
        val anyParts: List<String> = listOf(patch.body, patch.contentType)
        val json = Patch.Json(body = "[]")
        val merge = Patch.Merge(body = "{}")
        val strategic = Patch.StrategicMerge(body = "{}")
        val apply = Patch.Apply(body = "{}", fieldManager = "app")
        val parts: List<Any> = listOf(
            json.body, json.contentType, merge.body, merge.contentType, strategic.body, strategic.contentType, apply.body,
            apply.contentType, apply.fieldManager, apply.force,
        )
        val of: Patch.Apply = Patch.Apply.of(configuration = obj, fieldManager = "app", force = false)
        val ofByDefault: Patch.Apply = Patch.Apply.of(configuration = obj, fieldManager = "app")
        val deleted = DeleteResult.Deleted(status = status)
        val stillThere = DeleteResult.Object(obj = obj)
        val resultParts: List<Any> = listOf(deleted.status, stillThere.obj, stillThere.stillExists)
        val objects = DeleteCollectionResult.Objects(items = listOf(obj), resourceVersion = "1")
        val objectsShort = DeleteCollectionResult.Objects(items = listOf(obj))
        val unlisted = DeleteCollectionResult.Unlisted(status = status)
        val unlistedShort = DeleteCollectionResult.Unlisted()
        val collectionParts: List<Any?> = listOf(objects.items, objects.resourceVersion, unlisted.status)
    }
}

// A companion that holds only constants is never named by a call: these name it.
private val coreCompanions: List<Any> = listOf(JsonLimits.Companion, KubeException.Api.Companion)
