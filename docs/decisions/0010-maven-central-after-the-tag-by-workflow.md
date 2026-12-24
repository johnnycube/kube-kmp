# 0010: The upload to Maven Central comes after the tag, from a workflow, and the maintainer publishes

Date: 22 December 2026 (after 0.5.0). Status: accepted. Follows [0009](0009-maven-central-by-plugin.md), which left the
workflow open.

## Question

kube-kmp goes to Maven Central with 1.0, not earlier: decided on 7 December 2026, because a version there can never be
changed, and the API still could. The publication can be made and checked on any commit
([0009](0009-maven-central-by-plugin.md)), but the upload needs an account, a signing key, a backup of it and settings on
GitHub, and what is published can never be taken back. Does the release of 1.0.0 wait for all of that, and who uploads: the
maintainer by hand, or a workflow?

## Decision

The release is the signed tag and its notes. The upload is a step of its own after it, from a workflow, never by hand from a
machine. `.github/workflows/release.yml` runs on a signed release tag:

- The gates are two settings on GitHub: a ruleset lets only the maintainer create, move or delete tags `v*`, and the job runs in
  the environment `release`, which takes only tags `v*`, waits for the maintainer's approval and holds the secrets (the user
  token of the portal and the signing key). No other job sees them, and in the job only the step that uploads, and the one that compares the key's fingerprint.
- It checks the tag's signature against `.github/allowed_signers`, its version and its notes, that it is on `main`, and that the
  baselines of earlier releases are what their tags have; it builds and checks as CI does, rehearses the publication with a
  throwaway key, and only then uploads. Two more checks came with the review before 1.0: the live suite passes on every supported
  minor for the tagged commit before the job starts (`compatibility.yml`), and the fingerprint of the release key is the one
  in `SECURITY.md`, because an upload signed with another key cannot be taken back once it is published. The signature check is one of consistency, no gate: the file comes from the tag it
  checks.
- The deployment is not published by itself (`automaticRelease = false`): the maintainer looks at it in the portal and presses
  Publish, the one step that cannot be undone. A second job drafts the GitHub release with the notes; it sees no secret.
- The files are signed with a GnuPG key for kube-kmp alone, not with that of talos-kmp. Its fingerprint is in `SECURITY.md`.

## What follows

- The promise of 1.x starts with the tag v1.0.0, not with the upload.
- The artifacts are built from the tag, however late the upload comes. The tag cannot move, so CI rehearses the publication on
  every commit, and the commit is green before it is tagged.
- What the tag says of Maven Central has to be true before the upload and after it. The date the version reached Central is
  written on `main`, never in the tag.
- The coordinates in the README are the published ones. With an included build Gradle puts the checkout in their place, so an
  app keeps its dependency line when the artifacts are there.
- The signing key is in a GitHub secret as well as in its backup. A lost key is replaced by a new one, with a note in
  `SECURITY.md`; one that somebody else has is revoked.
- The repository settings the workflow needs (the ruleset, the environment and its four secrets)
  are made by the maintainer before the first upload, as "The upload to Maven Central" in `CONTRIBUTING.md` lists them.
