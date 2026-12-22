# Decisions

Why some things are as they are. A record is short: what the question was, what was decided, and what follows from it. A decision
that changes gets a new record, and the old one says which. The rules that follow stand in
[CONTRIBUTING.md](../../CONTRIBUTING.md), what is planned in the [roadmap](../ROADMAP.md).

Decisions older than the records, such as the writes in an artifact of their own (0.3.0) and the four newest Kubernetes minors
(7 December 2026), are in the release notes in [docs/releases/](../releases/) and in the roadmap.

| | Decision | Since |
| --- | --- | --- |
| [0001](0001-review-decisions.md) | Decisions after the first architecture and security reviews | 0.1.0 |
| [0002](0002-yaml-and-crypto.md) | snakeyaml-engine-kmp for YAML, the platform for crypto | 0.1.0 |
| [0003](0003-tools-without-plugins.md) | Checks run from pinned artifacts, not from Gradle plugins | after 0.5.0 |
| [0004](0004-api-that-can-grow.md) | An API that can grow: no public data classes | after 0.5.0 |
| [0005](0005-jvm-artifacts-only.md) | 1.0 publishes the JVM artifacts only | after 0.5.0 |
| [0006](0006-field-manager-and-times.md) | The field manager, the apply options and times as text | after 0.5.0 |
| [0007](0007-service-proxy-read.md) | A typed GET through the Service proxy, and no proxy in `RawGet` | after 0.5.0 |
| [0008](0008-api-before-the-freeze.md) | Four API questions before the freeze: who implements `KubeClient` and its handles, and three limits | after 0.5.0 |
| [0009](0009-maven-central-by-plugin.md) | A Gradle plugin makes the publication for Maven Central | after 0.5.0 |
| [0010](0010-maven-central-after-the-tag-by-workflow.md) | The upload to Maven Central comes after the tag, from a workflow, and the maintainer publishes | after 0.5.0 |
