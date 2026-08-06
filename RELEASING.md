# Releasing

This project publishes two artifacts per tagged release: the Minecraft mod's distributable jar (as a GitHub Release asset) and the vault service's Docker image (to GHCR). Both are produced automatically by `.github/workflows/release.yml` when a matching git tag is pushed — there is no manual build/upload step.

## Version scheme

Tags follow semver: `vMAJOR.MINOR.PATCH`, optionally with a pre-release suffix.

| Kind | Tag format | Example |
| --- | --- | --- |
| Full release | `vMAJOR.MINOR.PATCH` | `v1.0.0` |
| Alpha | `vMAJOR.MINOR.PATCH-alpha` | `v0.2.0-alpha` |
| Beta | `vMAJOR.MINOR.PATCH-beta` | `v0.2.0-beta` |
| Release candidate | `vMAJOR.MINOR.PATCH-rc.N` | `v0.2.0-rc.1` |

Release candidates are numbered (`-rc.1`, `-rc.2`, ...) since a version can go through more than one candidate before it ships. Alpha and beta are not numbered.

## Cutting a release

1. **Bump `mod_version` in [`adapters/minecraft/gradle.properties`](adapters/minecraft/gradle.properties)** to the version you're releasing, *without* the `v` prefix and *without* the pre-release suffix — `gradle.properties` only ever holds the bare `MAJOR.MINOR.PATCH`. For example, if you're tagging `v0.2.0-beta`, set `mod_version=0.2.0` (the same value you'd use for `v0.2.0-alpha`, `v0.2.0-rc.1`, or the eventual `v0.2.0`).
2. **Commit that bump** on `main`.
3. **Tag the commit and push the tag**, e.g.:
   ```
   git tag v0.2.0-beta
   git push origin v0.2.0-beta
   ```
   Pushing the tag is what triggers the release workflow — nothing happens on the commit itself, only on `v*` tag pushes.

The workflow's first job checks that `mod_version` matches the version encoded in the tag (suffix stripped) and fails fast if they've drifted — the most common mistake here is tagging without bumping `gradle.properties` first, so double-check step 1 before pushing the tag.

## What gets published

For any tag matching `v*`:

- A **GitHub Release** for the tag, with the mod's distributable jar (`mmo-cpg-minecraft-<version>.jar`, not the `-sources.jar`) attached. Releases for pre-release tags (`-alpha`/`-beta`/`-rc.N`) are marked as a GitHub "prerelease"; plain `vMAJOR.MINOR.PATCH` tags are published as full releases.
- A **Docker image** for the vault service, pushed to `ghcr.io/nate-griff/mmo-cpg-vault`, tagged with the exact version string from the tag (leading `v` stripped) — e.g. `ghcr.io/nate-griff/mmo-cpg-vault:0.2.0-beta`.

Only a full release (no pre-release suffix) additionally moves the `ghcr.io/nate-griff/mmo-cpg-vault:latest` tag. Alpha, beta, and rc tags publish their version-tagged image but never touch `latest`.
