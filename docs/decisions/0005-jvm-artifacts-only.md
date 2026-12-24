# 0005: 1.0 publishes the JVM artifacts only

Date: 21 December 2026 (after 0.5.0). Status: accepted.

## Question

Every module compiles for iOS (`iosArm64`, `iosSimulatorArm64`), but the common tests have never run on an iOS simulator and the
Darwin HTTP engine has never been run against a server. Should 1.0 publish iOS artifacts?

## Decision

No. The iOS targets stay in the build, so that the common code keeps compiling for them, and their klib dumps stay in `api/`. A
publication leaves them out, and nothing about iOS is promised in 1.x. Nothing at all is published before 1.0.

## What follows

- iOS can come later beside the JVM artifacts without a change for anybody, once its tests run and the Darwin engine is tested.
- The promise of 1.x covers the JVM artifacts, which Android uses.
- The publication leaves the iOS targets out, and `checkPublication` checks that nothing it publishes names iOS
  ([0009](0009-maven-central-by-plugin.md)).
- The JVM entry points are top-level functions, so their classes have names of their own (`KubeEngines_jvmKt`,
  `LocalPortForward_jvmKt`) that compiled callers hold. A separate Android target later has to keep these names.
- Same as for talos-kmp, the sibling library: its decision 0004.
