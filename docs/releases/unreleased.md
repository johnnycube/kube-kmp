<!--
  The notes of the next release, as changes land on main. At the release this file becomes v<version>.md and a new
  unreleased.md starts.
-->

# kube-kmp, unreleased (0.4.0)

What an editor needs to save an edit and to tell the user what will happen: the server's warnings, who owns which
field, and tests that hold the bytes of an update and an apply to what was given. Every change is an addition; code
that builds against 0.3.1 builds against this release unchanged.

## Migrating from 0.3.1

Nothing to change. `kube-kmp-core` now depends on `kotlinx-coroutines-core` (for `collectWarnings`); kube-kmp-client
depended on it already, so a consumer of the client gets nothing new on its classpath. A consumer of kube-kmp-core
alone gets it as a new transitive dependency.

## Added

- **Warnings of the server.** `collectWarnings { ... }` (kube-kmp-core) runs a block and returns its value with every
  `Warning` header the answers to the client's calls in it carried: reads, writes, dry runs, watches, errors and each
  attempt of a retried call, from what `fieldValidation=Warn`, a deprecated API version, an admission webhook or a
  ValidatingAdmissionPolicy with the `Warn` action say. `KubeWarning(code, agent, text)`;
  `WarningsCollected(value, warnings, truncated)`. An error answer carries its own warnings too:
  `KubeException.Api.warnings`. `KubeWriter` and `OutgoingWrite` do not change.
  - The header text is untrusted. The parser reads RFC 7234 warn-values, never throws, drops a malformed value with
    the rest of its header value (as client-go does), keeps at most `KubeLimits.MAX_WARNINGS` (64) warnings of at most
    `KubeLimits.MAX_WARNING_TEXT_CHARS` (1,024) characters, and says so in `truncated`. No `toString` and no exception
    message holds the text.
  - `FakeKubeClient.warnings(on = verb, texts = ...)` makes the fake answer a verb with warnings, through the same
    parser and limits.
- **Who owns which field.** `ManagedFields` (kube-kmp-core) reads `metadata.managedFields`:
  - `ManagedFields.of(obj)`: the entries (`ManagedFieldsEntry`: manager, operation, apiVersion, time, subresource,
    fieldsType, and the fields as a `FieldSet`);
  - `ManagedFields.owners(obj, path)`: who owns the field at a path of fields and list positions (`PathStep`), and how
    (`Owner.Coverage`: the field itself, a member above it with nothing recorded below it, or parts of it). A position
    is mapped to the item the sets name by key (`k:`), value (`v:`) or position (`i:`), read from the object. Without
    the schema an atomic value and a map set empty (`resources: {}`) look the same; `owners` drops the enclosing
    entry when another entry owns parts below it;
  - `ManagedFields.listKeys(entries, path, obj)`: the key fields of a list as the sets show them, null when unknown;
  - `FieldSet.members()` and `FieldSet.format(path)`, which writes paths in the notation of apply conflicts (the same
    text as the server's for fields and scalar keys).

  It never throws. A set of another `fieldsType`, a malformed one, one deeper than 64 levels, with an element over
  8 Ki characters, or past 100,000 nodes per object is not read and is flagged (`fieldsUnreadable`), and so is every
  entry of an object the JSON limits cut.
- **`FakeKubeClient.update` checks the uid.** An update whose `metadata.uid` names another object than the stored one
  is a 409 Conflict, `Precondition failed: UID in precondition`, as on a server. Before, the fake checked only the
  resource version. A test that updated with a made-up uid now fails as it would against a cluster.

## Documented

- "Saving an edit" in the integration guide describes one split of update and apply for an editor (update with the
  read resource version and uid for an edit, server-side apply with the dry run's resource version for a manifest),
  as an example; the library keeps both open.
- `Patch.Apply`: the constructor sends its text byte for byte; `Patch.Apply.of` sends a tree as JSON without
  `managedFields`. When to use which.

## Tests

- `EditWireTest`: the body, query and media type of an update and an apply (dry run and real,
  `fieldValidation=Strict`, with and without `force`) as they arrive at a local server, over OkHttp HTTP/1.1, HTTP/2
  and CIO, equal to what the caller gave and to the `OutgoingWrite` the check was shown.
- `FakeEditTest`: the fake's resource version and uid preconditions, a dry-run update that stores nothing, a stale
  dry-run apply, the exact bytes.
- `WarningsTest`, `KtorWarningsTest`, `WarningsWireTest`, `FakeWarningsTest`; `ManagedFieldsTest`, with random input
  for both parsers, sets in the shapes k3s 1.37 writes for `kubectl create` and `kubectl set resources`, and objects
  cut by the JSON limits.
- Live, in `LiveApplyTest` (gated by `KUBEKMP_IT_KUBECONFIG`; run on k3s v1.37.3): the preconditions of an edit saved
  with update; Strict and Warn field validation with the warning collected; a ValidatingAdmissionPolicy with the
  `Warn` action on a dry-run create, a dry-run update and a dry-run apply, and a `Deny` policy's 422 carrying the other
  policy's warning on `KubeException.Api.warnings`; the managedFields reader against objects the client and `kubectl`
  (`create`, `set resources`, `scale`, `create configmap`) made.
