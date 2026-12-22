# Architecture Decision Records

This directory holds **Architecture Decision Records (ADRs)** — short documents capturing a significant architectural decision, its context, and its consequences. They explain *why* the codebase is the way it is, so a decision isn't silently undone later.

Format is lightweight **MADR / Nygard**: Context → Decision → Consequences → Alternatives. Most records here are *retroactive*, documenting decisions already embedded in the code.

## Conventions

- One decision per file, named `NNNN-kebab-title.md` with a zero-padded sequence number.
- **Status** lifecycle: `Proposed` → `Accepted` → `Superseded by NNNN` / `Deprecated`. Don't edit a decision after it's accepted; write a new ADR that supersedes it.
- Keep it short and concrete. Link related ADRs and relevant code paths.

## Index

| # | Decision | Status |
|---|---|---|
| [0001](0001-prefer-room-for-persistence.md) | Prefer Room for persistence; raw SQLite only for justified exceptions | Proposed |
| [0002](0002-on-device-builds-via-gradle-tooling-api.md) | On-device builds run real Gradle out-of-process via the Tooling API | Proposed |
| [0003](0003-vendored-forked-desktop-toolchain.md) | Vendor & fork the desktop toolchain via composite-build substitution | Proposed |
| [0004](0004-embedded-termux-runtime.md) | Embed Termux as the shell & toolchain runtime | Proposed |
| [0005](0005-per-abi-product-flavors.md) | Ship per-ABI product flavors (v7/v8), not a universal APK | Proposed |
| [0006](0006-koin-dependency-injection.md) | Use Koin for dependency injection, not Hilt/Dagger | Proposed |
| [0007](0007-strictmode-whitelist-engine.md) | Enforce StrictMode via a custom whitelist engine | Proposed |
| [0008](0008-retain-androidide-namespace.md) | Retain the `com.itsaky.androidide` namespace after rebrand | Superseded by 0017 |
| [0009](0009-jetpack-compose-for-new-ui.md) | Build new UI in Jetpack Compose, not XML Views | Proposed |
| [0010](0010-navigation-resolves-via-analysis-api.md) | Kotlin navigation resolves via the Analysis API, not the symbol index | Proposed |
| [0011](0011-command-analysis-priority.md) | User-invoked commands get their own analysis priority | Proposed |
| [0012](0012-volatile-build-metadata-out-of-abis.md) | Keep volatile build metadata out of module ABIs | Proposed |
| [0013](0013-refactoring-ui-lives-in-the-owning-lsp-module.md) | Refactoring UI lives in the owning LSP module | Proposed |
| [0014](0014-refactorings-decline-rather-than-rewrite.md) | Interactive refactorings decline rather than rewrite unselected code | Proposed |
| [0015](0015-one-pinned-ktfile-per-analysis.md) | One pinned live KtFile per analysis, enforced by the type system | Proposed |
| [0016](0016-quick-build-compiles-outside-gradle.md) | Quick Build's per-save path compiles incrementally outside Gradle | Proposed |
| [0017](0017-rename-to-appdevforall-codeonthego-namespace.md) | Rename the application id / namespace to `org.appdevforall.codeonthego` | Proposed |
| [0018](0018-android-studio-plugins-are-ported-not-run.md) | Android Studio plugins are ported to the CoGo plugin API, not run | Proposed |
| [0019](0019-vscode-extensions-are-ported-not-hosted.md) | VS Code extensions are ported to the CoGo plugin API; the `vscode` API is not hosted | Proposed |
| [0020](0020-kotlin-compiler-sits-behind-two-interfaces.md) | The Kotlin compiler sits behind two interfaces, in a module of its own | Proposed |
