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
 * - [KubeException.Api.isApplySchemaError]: the configuration does not fit the schema of the kind.
 * - [KubeException.Api.isConflict] without field managers: the configuration carries a stale
 *   `metadata.resourceVersion`.
 * - 400: the configuration lacks `apiVersion` or `kind`, or its name differs from the target's.
 */
public suspend fun KubeClient.serverSideApply(target: ObjectRef, configuration: KubeObject, options: ApplyOptions): KubeObject = patch(
    target,
    Patch.Apply.of(configuration, options.fieldManager, options.force),
    PatchOptions(WriteOptions(dryRun = options.dryRun, fieldValidation = options.fieldValidation)),
)
