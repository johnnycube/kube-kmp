package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectRef

/**
 * Server-side apply of [configuration] to [target]: `PATCH` with `application/apply-patch+yaml`, the field
 * manager and `force` of [options]. Shorthand for [KubeClient.patch] with [Patch.Apply.of], which describes the
 * rules. Returns the object after the apply; with [ApplyOptions.dryRun], the object the apply would produce.
 *
 * [target] names the object, or one of its subresources (`status`, `scale`); the name in [configuration] must be
 * the same. The object is created when it does not exist, except through a subresource.
 *
 * The flow of an editor: apply with `dryRun = true`, compare the result with the live object, then apply for real.
 * Both calls report the same errors:
 * - [KubeException.Api.isFieldManagerConflict]: other managers own fields the configuration changes;
 *   `fieldManagerConflicts` lists them. Repeating the call with `force = true` takes them over.
 * - [KubeException.Api.isInvalid]: validation refused the result; `causes` lists the fields.
 * - [isApplySchemaError]: the configuration does not fit the schema of the kind.
 * - [KubeException.Api.isConflict] without field managers: the configuration carries a stale
 *   `metadata.resourceVersion`.
 * - 400: the configuration lacks `apiVersion` or `kind`, or its name differs from the target's.
 */
public suspend fun KubeClient.serverSideApply(target: ObjectRef, configuration: KubeObject, options: ApplyOptions): KubeObject = patch(
    target,
    Patch.Apply.of(configuration, options.fieldManager, options.force),
    PatchOptions(WriteOptions(dryRun = options.dryRun, fieldValidation = options.fieldValidation)),
)

/**
 * True when the server could not read a server-side apply configuration against the schema of its kind: it sets
 * a field the kind does not have, or gives a field a value of the wrong type. The message names the field, for
 * example `.spec.bogus: field not declared in schema` or `.spec.replicas: expected numeric (int or float), got
 * string`.
 *
 * It is the caller's configuration that is wrong, but the API server reports it as a 500 without reason or causes,
 * so [KubeException.Api.isRetryable] is true for it by its code and must be asked after this. Only the wording
 * tells it apart: the message starts with `failed to create typed patch object`, as it has since server-side
 * apply exists. `fieldValidation` does not change it: an apply refuses unknown fields even with `Ignore`.
 */
public val KubeException.Api.isApplySchemaError: Boolean
    get() = code in SCHEMA_ERROR_CODES && status.message?.startsWith(TYPED_PATCH_FAILED) == true

// 500 is what servers up to 1.37 answer; 400 and 422 are what such an error should be, should a server change.
private val SCHEMA_ERROR_CODES = setOf(400, 422, 500)
private const val TYPED_PATCH_FAILED = "failed to create typed patch object"
