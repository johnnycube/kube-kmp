package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import kotlinx.serialization.json.JsonObject

// The patch and the answers of the deletes. They live in kube-kmp-core under the package of kube-kmp-client for the
// same reason as the write options, see WriteOptions.kt.

/**
 * The patch flavours of the API server, each with its own content type. New ones may be added; keep an `else` branch.
 *
 * `toString` of a patch names its kind and the length of its body, never the body: a patch of a Secret would
 * otherwise reach logs and crash reports.
 */
public sealed interface Patch {
    /** `Content-Type` of the request. */
    public val contentType: String

    /** The patch document. */
    public val body: String

    /** RFC 6902 operations. */
    public class Json(override val body: String) : Patch {
        override val contentType: String get() = "application/json-patch+json"

        override fun toString(): String = "Patch.Json(body=${body.length} chars)"

        override fun equals(other: Any?): Boolean = other is Json && other.body == body

        override fun hashCode(): Int = body.hashCode()
    }

    /** RFC 7386. Works on every resource, including custom resources. */
    public class Merge(override val body: String) : Patch {
        override val contentType: String get() = "application/merge-patch+json"

        override fun toString(): String = "Patch.Merge(body=${body.length} chars)"

        override fun equals(other: Any?): Boolean = other is Merge && other.body == body

        override fun hashCode(): Int = body.hashCode()
    }

    /** List-aware merge. Built-in kinds only. Custom resources reject it. */
    public class StrategicMerge(override val body: String) : Patch {
        override val contentType: String get() = "application/strategic-merge-patch+json"

        override fun toString(): String = "Patch.StrategicMerge(body=${body.length} chars)"

        override fun equals(other: Any?): Boolean = other is StrategicMerge && other.body == body

        override fun hashCode(): Int = body.hashCode()
    }

    /**
     * Server-side apply: [body] is the apply configuration, the fields this client wants to own, with the values
     * it wants them to have. The server merges it into the object, creates the object when it does not exist, and
     * records the fields under [fieldManager] in `metadata.managedFields`.
     *
     * - [fieldManager] is required: it names this client as an owner, and a later apply under the same name updates
     *   and removes exactly the fields the earlier one set. See [ApplyOptions.fieldManager] for what a name may be.
     * - A field that another manager owns with a different value fails the apply with a 409 whose
     *   [KubeException.Api.fieldManagerConflicts] name each field and owner. [force] takes those fields over instead.
     *   Setting a field to the value it already has never conflicts; the field is then owned by both.
     * - An apply removes only what the same manager applied before and now leaves out. A field of another manager
     *   that the configuration leaves out stays, and the apply succeeds: an apply cannot delete a field its manager
     *   does not own. To remove such a field, use [Json], [Merge] or an update (`KubeWriter.update`).
     * - Every owner counts, whatever it wrote with. An object made with `kubectl create`, or by an update of any
     *   client, belongs to that manager field by field, so changing one of its values is a conflict every time: for
     *   an edit of an object this manager did not create, [force] is the ordinary path, not the exception.
     * - The manager comes to own every field of the configuration, the unchanged ones too. When the whole live
     *   object is the configuration, this manager co-owns all of it afterwards, and a field that its first owner
     *   later stops applying is no longer removed, because this manager still holds it. This follows from the rules
     *   of server-side apply; send only the fields that are meant to be owned where that matters.
     * - RBAC: an apply needs the `patch` verb, and the `create` verb as well when the object does not exist yet.
     * - The target may be a subresource. `status` takes a configuration of the kind itself with only `status` set;
     *   `scale` takes an `autoscaling/v1` `Scale` (`{"apiVersion":"autoscaling/v1","kind":"Scale","metadata":{"name":..},
     *   "spec":{"replicas":..}}`). The object must exist then.
     * - The configuration needs `apiVersion`, `kind` and the `metadata.name` of the target, and must not carry
     *   `metadata.managedFields` (400). A `metadata.resourceVersion` in it makes the apply fail with a plain conflict
     *   when the object has changed since.
     *
     * The media type is `application/apply-patch+yaml`, the one every supported server reads. [body] may be YAML or
     * JSON, since JSON is YAML. [of] sends JSON: see there for why.
     *
     * Which one to build:
     *
     * - The constructor sends [body] as it is, byte for byte (UTF-8): what the `SendCheck` is shown and what the server
     *   reads are exactly this text. Use it for text the caller holds and means to send unchanged, such as the YAML a
     *   person typed or a configuration of only the changed fields that the caller serialized itself. Nothing is
     *   checked or removed: `managedFields` in it is a 400, YAML in it is read by the server's YAML rules.
     * - [of] takes a tree, drops `metadata.managedFields` and sends the tree as compact JSON.
     *   Use it for an object read from the cluster and edited as a tree.
     */
    public class Apply(
        override val body: String,
        /** Name of this client in `managedFields`. */
        public val fieldManager: String,
        /** Take over fields that other managers own instead of failing with a conflict. */
        public val force: Boolean = false,
    ) : Patch {
        init {
            requireFieldManager(fieldManager)
        }

        override val contentType: String get() = "application/apply-patch+yaml"

        override fun toString(): String = "Patch.Apply(body=${body.length} chars, fieldManager=$fieldManager, force=$force)"

        override fun equals(other: Any?): Boolean = other is Apply &&
            other.body == body &&
            other.fieldManager == fieldManager &&
            other.force == force

        override fun hashCode(): Int {
            var result = body.hashCode()
            result = 31 * result + fieldManager.hashCode()
            result = 31 * result + force.hashCode()
            return result
        }

        public companion object {
            /**
             * The apply of [configuration] as it is, sent as JSON.
             *
             * JSON, not YAML, because the tree the caller validated and diffed is then exactly what the server
             * reads: the server's YAML parser has its own rules for unquoted scalars (`no`, `0777`, `1e3`), and a
             * round trip through YAML text could change a value on the way. JSON is valid YAML, so the media type
             * stays `application/apply-patch+yaml`. A caller that holds YAML text decodes it with `KubeYaml` first.
             *
             * `metadata.managedFields` is left out, because the server refuses a configuration that carries it;
             * nothing else is changed. An object read from the cluster can therefore be edited and applied: fields
             * left as they are do not conflict, they become shared with their owner.
             */
            public fun of(configuration: KubeObject, fieldManager: String, force: Boolean = false): Apply =
                Apply(withoutManagedFields(configuration.raw).toString(), fieldManager, force)

            private fun withoutManagedFields(raw: JsonObject): JsonObject {
                val metadata = raw["metadata"] as? JsonObject ?: return raw
                if (!metadata.containsKey("managedFields")) return raw
                return JsonObject(raw + ("metadata" to JsonObject(metadata - "managedFields")))
            }
        }
    }
}

/**
 * The answer to a delete. Which of the two shapes arrives depends on the resource and on the options, not on
 * whether the object is gone. A dry run answers in the shape of the delete it stands for, and changes nothing.
 * New shapes may be added; keep an `else` branch.
 */
public sealed interface DeleteResult {
    /**
     * The server answered with a `Status`: the object is gone. The details of [status] name the object and its uid.
     *
     * An answer of 2xx without an object of JSON (204, an empty body or plain text, as some aggregated APIs and gateways
     * send) gives this too, with a status made here: its code is the HTTP status, and its `details` are null. That is no
     * proof of a delete: the answer may be the login page of a proxy in front of the cluster, and the API server may
     * never have seen the request. When `status.details` is null, read the object to know whether it is gone.
     */
    public class Deleted(public val status: KubeStatus) : DeleteResult {
        override fun equals(other: Any?): Boolean = other is Deleted && other.status == status

        override fun hashCode(): Int = status.hashCode()

        override fun toString(): String = "Deleted(status=$status)"
    }

    /**
     * The server answered with the object. That alone does not say whether it still exists. Observed on Kubernetes
     * 1.37:
     *
     * - A Service or a ServiceAccount comes back as it was, without `metadata.deletionTimestamp`, and is gone.
     * - A Pod comes back with `deletionTimestamp` and `deletionGracePeriodSeconds`. With a grace period of 0 it is
     *   gone; otherwise it is terminating until the kubelet is done. A Pod that was never bound to a node gets a
     *   grace period of 0 whatever the delete asked for.
     * - An object with finalizers comes back with `deletionTimestamp`, a grace period of 0 and its `finalizers`, and
     *   stays until they are removed. Foreground and orphan deletion work through such finalizers
     *   (`foregroundDeletion`, `orphan`), also the orphaning a Job gets when no propagation policy is given.
     * - A Namespace comes back with `deletionTimestamp`, without a grace period and without finalizers in its
     *   metadata. It has `spec.finalizers` (`kubernetes`) and `status.phase: Terminating`, and stays until its
     *   contents are gone, which takes seconds at best.
     *
     * [stillExists] reads these signs.
     */
    public class Object(public val obj: KubeObject) : DeleteResult {
        /**
         * Whether the answer shows an object that the server still held when it answered. False only when the answer
         * leaves no doubt: [obj] has no `deletionTimestamp`, which a server sets on everything it keeps, or it has
         * one together with a `deletionGracePeriodSeconds` of 0 and no finalizers, neither in its metadata nor in
         * its `spec`. True in every other case, so also when the answer does not say: a deletion timestamp without
         * a grace period, as a Namespace has, counts as still there.
         *
         * This is a reading of one answer, not knowledge about the cluster, and it is the best one the answer allows:
         * an API that is not built like the built-in ones may answer otherwise, and the object may go a moment after
         * a `true`. Use it for what to show right after the delete. The authority is the watch, or a `get` that ends
         * in a 404. After a dry run it says what the real delete would leave.
         *
         * Not the same as [KubeObject.isTerminating] of [obj], which only says that a deletion was asked for: that
         * is true for a Pod deleted with a grace period of 0, which is gone.
         *
         * Pure: it reads [obj], it does not ask the server.
         */
        public val stillExists: Boolean
            get() {
                if (obj.deletionTimestamp == null) return false
                val grace = obj.long("metadata", "deletionGracePeriodSeconds") ?: return true
                return grace > 0L || obj.finalizers.isNotEmpty() || !obj.arrayAt("spec", "finalizers").isNullOrEmpty()
            }

        override fun equals(other: Any?): Boolean = other is Object && other.obj == obj

        override fun hashCode(): Int = obj.hashCode()

        override fun toString(): String = "Object(obj=$obj)"
    }
}

/** The answer to a delete collection. New shapes may be added; keep an `else` branch. */
public sealed interface DeleteCollectionResult {
    /**
     * The server listed the objects it deleted; with dry run, the objects it would delete. An empty list means that
     * nothing matched. This is what a Kubernetes 1.37 server answers for its built-in resources, also when nothing
     * matched. Objects with finalizers are listed too and stay, terminating, as after a single delete.
     */
    public class Objects(
        /** The deleted objects, as the server listed them. Their number is what a confirmation of a bulk delete shows. */
        public val items: List<KubeObject>,
        /** The resource version of the list. */
        public val resourceVersion: String? = null,
    ) : DeleteCollectionResult {
        override fun equals(other: Any?): Boolean = other is Objects && other.items == items && other.resourceVersion == resourceVersion

        override fun hashCode(): Int {
            var result = items.hashCode()
            result = 31 * result + resourceVersion.hashCode()
            return result
        }

        override fun toString(): String = "Objects(items=$items, resourceVersion=$resourceVersion)"
    }

    /**
     * The server answered without a list: with a `Status`, kept in [status], with nothing, or with something that is
     * not a list. Which objects the delete took, or a dry run would take, is not known; list again to see what is
     * there. No built-in resource of a 1.37 server answers this way; an aggregated API may. When [status] is null the
     * answer may also be the login page of a proxy in front of the cluster, and then nothing was deleted.
     */
    public class Unlisted(public val status: KubeStatus? = null) : DeleteCollectionResult {
        override fun equals(other: Any?): Boolean = other is Unlisted && other.status == status

        override fun hashCode(): Int = status.hashCode()

        override fun toString(): String = "Unlisted(status=$status)"
    }
}
