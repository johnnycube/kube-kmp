# 0009: A Gradle plugin makes the publication for Maven Central

Date: 22 December 2026 (after 0.5.0). Status: accepted.

## Question

kube-kmp goes to Maven Central with 1.0. The Central Portal wants signed artifacts with sources, documentation and a full POM.
Should our own build code make them, as it makes the SBOM, or a plugin?

## Decision

The Gradle plugin `com.vanniktech.maven.publish`, the usual way to publish a Kotlin Multiplatform library to the Central Portal,
makes the publications, as it does for talos-kmp, the sibling library. Our own code around it
(`publication/publication.gradle.kts`) sets what goes in and checks the result:

- Only a build with `-Pkubekmp.publication` has the plugin on its classpath and applies it. Without it a build has no task
  that publishes, and an app that includes kube-kmp as a build of its own never resolves the plugin, which its sums would
  not cover.
- With it the modules have no iOS target ([0005](0005-jvm-artifacts-only.md)); `checkPublication` fails if anything names
  iOS.
- Every module has the others as constraints, so a build gets all of them at one version. No BOM.
- Each jar has `LICENSE` and `NOTICE`; each JVM artifact has its CycloneDX SBOM beside it, the one `writeSbom` writes.
- `checkPublication` checks the files, the POMs, the Gradle metadata, the SBOMs and the jars, after it has found faults
  planted in a copy. `publication/consumer`, a build outside this one, takes the artifacts by their coordinates, with Gradle's
  metadata and with the POMs alone, and runs a small program with them.
- CI makes the whole publication on every commit, signed with a key it makes for the run, and uploads nothing.
- When an upload comes, the deployment waits, validated, in the portal until the maintainer presses Publish
  (`automaticRelease = false`): that step cannot be undone.

## What follows

- A plugin by another author runs in the build of a publication. That is an exception to
  [0003](0003-tools-without-plugins.md): it is pinned in the version catalog, its sums are in `gradle/verification-metadata.xml`,
  and only a build with the property resolves it.
- The coordinates are `io.github.johnnycube:kube-kmp-<module>` (Gradle) and `kube-kmp-<module>-jvm` (Maven), as for talos-kmp.
- The workflow that uploads a release, with its gates, is decided in [0010](0010-maven-central-after-the-tag-by-workflow.md).
