# Repository Guidelines

## Project Structure & Module Organization

This repository builds the Trine Android assistant on top of the Mika codebase. Keep shared agent, model, prompt, knowledge, and tool code in `core/src/main/kotlin/`; keep Android UI, services, device control, and app-specific runtime code in `app/src/main/java/`. Tests live beside their modules under `core/src/test/`, `app/src/test/`, and `app/src/androidTest/`. Supporting components live in `companions/` (CLI, relay, Feishu), `eval/tasks/` (evaluation scenarios), `plugins/` (bundled plugins), and `docs/` (user and developer documentation).

## Build, Test, and Development Commands

- `./gradlew :core:test :app:testDebugUnitTest` runs JVM core and Android unit tests.
- `./gradlew :app:assembleDebug -PdevInstall` builds a side-by-side development APK with the Trine display name.
- `./gradlew :app:assemblePerf` builds optimized universal and arm64 APKs.
- `./gradlew :core:cliTest -PmikaPython=python3` runs Python CLI and contract tests (Python 3.10+).
- `./gradlew :core:relayTest` builds and tests the Go relay integration.
- `python3 -m unittest discover -s tools/i18n -v && python3 tools/i18n/translations.py check` validates translation tooling and resources.
- Run `./gradlew updateReadme` after changing generated provider or knowledge inventories.

## Coding Style & Naming Conventions

Follow the existing Kotlin formatting, four-space indentation, Java 17 conventions, and package namespaces. Keep classes and composables in PascalCase, functions/properties in camelCase, and constants in UPPER_SNAKE_CASE. Place new code in the narrowest existing module; do not duplicate the agent loop or create a parallel relay. Preserve the stable Android `applicationId` and update-signing identity. User-visible Android text belongs in `app/src/main/res/values*`; prompts and knowledge belong in `core/src/main/resources/`.

## Testing Guidelines

Name JVM/Android test classes with a `Test` suffix and use the configured JUnit, coroutine test, and MockWebServer utilities. Add focused regression tests beside the affected module. Update golden snapshots only with `-PupdateSnapshots` after reviewing intentional prompt or loop changes. Before opening a pull request, run the same core, app, CLI, and relay checks exercised by `.github/workflows/ci.yml`; no numeric coverage threshold is configured.

## Commit & Pull Request Guidelines

Write concise, imperative commit subjects, such as `Fix Trine device heartbeat timeout`; use `[skip ci]` only for non-behavioral chore commits. Pull requests should explain the user-visible behavior, list verification commands, link related issues, and include screenshots or recordings for UI changes. Keep generated files and unrelated formatting out of the diff.

## Security & Configuration Tips

Never commit `local.properties`, signing keys, API keys, tokens, device credentials, or account vault data. Use environment variables or GitHub Actions secrets such as `ANDROID_DEBUG_KEYSTORE_BASE64`. Do not change package identity or update-signing behavior without an explicit migration plan.
