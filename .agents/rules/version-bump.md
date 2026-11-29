---
trigger: always_on
description: "Enforces semantic version bumps whenever adding a new feature or fixing a bug."
---

# Automatic Version Bumping

Whenever you implement a **new feature** or a **bug fix**, you MUST increment the project's version number before completing the task.

## Version Increment Rules (SemVer)
- **Bug Fix (`PATCH`: `0.0.X`)**: Increment the patch version for backwards-compatible bug fixes, hotfixes, or error corrections.
- **New Feature (`MINOR`: `0.X.0`)**: Increment the minor version for backwards-compatible new functionality or enhancements. Reset `PATCH` to `0`.
- **Breaking Change (`MAJOR`: `X.0.0`)**: Increment the major version only if explicitly instructed or when introducing breaking API/schema changes. Reset `MINOR` and `PATCH` to `0`.
- **No Bump**: Do not bump the version for pure refactors, documentation-only edits, formatting changes, or test additions unless requested.

## Execution Checklist
1. **Locate the version source of truth**: Check standard manifest files in the workspace (e.g., `package.json`, `pyproject.toml`, `Cargo.toml`, `pubspec.yaml`, `version.txt`, or project-specific constants).
2. **Sync lockfiles / secondary files**: If the ecosystem requires updating a lockfile or secondary metadata file (e.g., `package-lock.json`, `Cargo.lock`, `CHANGELOG.md`), update it cleanly or run the project's standard version script (such as `npm version patch --no-git-tag-version`).
3. **Bump once per task**: If a single prompt includes both a feature and a bug fix, apply a single `MINOR` bump rather than bumping twice.
4. **Report the change**: Explicitly state the version transition (e.g., `1.2.0 → 1.2.1`) in your final summary.