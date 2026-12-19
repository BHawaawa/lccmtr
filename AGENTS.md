# Development workflow

This repository is a Minecraft 1.20.1 Fabric project. Java and Gradle packaging must use `./dev.ps1` from the repository root so the Windows Java 17 and proxy setup is applied.

In every conversation, whenever a development task changes mod code, bundled resources, or build inputs, run `./dev.ps1 build` after the final change and before reporting completion. Skip this only if a packaging command already produced the installable mod JAR from those exact final changes. If any inputs change after packaging, build again. Tests and `runClient` do not substitute for packaging. Packaging commands automatically build with the next patch version and persist the version only after a successful Gradle run. This is the standalone LCCMTR mod (Fabric ID `lccmtr`). Use a verified MTR 4.0.5 JAR in `build/mtr-reference/verified.jar` or `-PmtrJar=<path>`. Run `node --test dispatch-web/server.test.mjs` for dispatch changes. The current version is stored in `gradle.properties` as `mod_version=x.y.z`.

Examples:

- `./dev.ps1 build` builds the newest version and updates `mod_version` after success.
- `./dev.ps1 releaseZip` builds the newest version and creates the distribution archive.
- `./dev.ps1 runClient` launches the development client without consuming a version.

After packaging, verify the installable JAR (not the sources JAR) under `build/libs` and report its exact version and file path. If packaging fails, report the blocker and never present an older JAR as the latest build.
