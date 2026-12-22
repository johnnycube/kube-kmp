# 0003: Checks run from pinned artifacts, not from Gradle plugins

Date: 20 December 2026; ktlint ran so before. Status: accepted.

## Question

A Gradle plugin runs inside the build, with access to everything the build has, a release's included. Linter, licence check and
SBOM all come as plugins of different authors.

## Decision

- A tool that has a command line runs from its artifact on Maven Central in a JVM of its own, as ktlint and detekt do;
  animal-sniffer, a library, runs inside the build script. `gradle/verification-metadata.xml` has the checksums.
- What Gradle itself knows is read with a few lines of our own: the SBOM, the licences and the unused dependencies
  (`gradle/shipped-dependencies.gradle.kts`).
- Tools that need no Gradle (secret scan, workflow lint, vulnerability scan) are named in `mise.toml`, with their checksums in
  `mise.lock`.
- The plugins that remain are Kotlin and Kover, both by JetBrains. `com.vanniktech.maven.publish` makes the publication, in a
  build with `-Pkubekmp.publication` only ([0009](0009-maven-central-by-plugin.md)).

## What follows

- We keep some build code ourselves that a plugin would bring.
- fleetlint knows the plugins and not our tasks, so `.fleetlint.yaml` names those.
