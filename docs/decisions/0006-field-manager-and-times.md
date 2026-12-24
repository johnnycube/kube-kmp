# 0006: The field manager, the apply options and times as text

Date: 21 December 2026 (after 0.5.0). Status: accepted. Answers the API questions that server-side apply left open.

## The field manager in four places

`WriteOptions.fieldManager`, `ApplyOptions.fieldManager`, `Patch.Apply.fieldManager` and `KubeClientConfig.defaultFieldManager`.

Decision: all four stay, each with one job.

- An apply names its manager where the apply is made (`ApplyOptions`, or `Patch.Apply` for the patch itself), and it is
  required there: the manager of an apply comes to own fields, and a later apply under the same name removes what it left out.
  Neither `WriteOptions.fieldManager` nor the client's default stands in for it. A `PatchOptions` that names another manager
  than its `Patch.Apply` fails before the request, as it did.
- A create, update or other patch takes `WriteOptions.fieldManager`; when that is null, the client's `defaultFieldManager`;
  when that is null too, the server's fallback (the `User-Agent` up to its first `/`). A default that the server would refuse
  fails the write before its request.

Why not fewer: dropping the default makes every caller repeat the name; letting the default name an apply makes ownership of
fields depend on a setting far from the call. The KDoc of `WriteOptions.fieldManager` and `defaultFieldManager` says this.

## A flat `ApplyOptions`

The other writes nest a `WriteOptions` (`CreateOptions(write = ...)`); `ApplyOptions` has `fieldManager`, `force`, `dryRun` and
`fieldValidation` side by side.

Decision: it stays flat. Nested, it would hold a second, optional field manager beside its required one, the question above in
one class. The cost is that a new setting of `WriteOptions` has to come to `ApplyOptions` too; `ApplyOptionsTest` fails until it
has.

## Times as text

`FieldManagerConflict.time`, like `ManagedFieldsEntry.time`, `Condition.lastTransitionTime` and `KubeObject.creationTimestamp`
and `deletionTimestamp`, is the RFC 3339 text of the server; `LogOptions.sinceTime` and `LogLine.timestamp` are `Instant`.

Decision: what is read from an object or a status stays text, as the server sent it; `Instant` is for what the library sends or
parses itself as protocol. A cluster serves any CRD and any writer, and a time that does not parse must not be lost or fail a
read. An `Instant` beside the text can come later in a minor release (a new property is no break, decision 0004); turning the
text into an `Instant` after 1.0 would be one. Kotlin before 2.3 also asks callers to opt in to `kotlin.time.Instant`.

## Not the library's

Whether the app saves an edit by apply or by update with its resource version is the app's choice. The library offers both and
says what each does to the fields of others (`docs/integration/transport-and-client.md`, "Saving an edit").
