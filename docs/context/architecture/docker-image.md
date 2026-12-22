# Docker image & build pipeline

## Source of truth

- `Dockerfile` (repo root) — multi-stage: `build` (Maven, pinned `--platform=$BUILDPLATFORM`),
  `app-sbom` (from scratch; exports `application.cdx.json`), then the default runtime stage.
- Runtime base: `eclipse-temurin:25-jdk-noble` (Ubuntu 24.04, glibc) for the target
  platform. Alpine is not an option: PR E2E runners need glibc-linked browser binaries.
- Sandbox provisioning: `docker/install-execute-code-sandbox.sh` (copied to `/usr/local/src`).
- CI: `.github/workflows/image-build.yml` (build + SBOM export via
  `.github/scripts/image-sbom.sh`), `.github/workflows/docker-publish.yml`
  (publishes `tmseidel/ai-git-bot`).
- Local naming convention: `ai-git-bot:local` (`doc/DEPLOYMENT.md`).

## Build commands

```bash
# native (host arch)
podman build -t ai-git-bot:local .

# cross-arch delivery image (linux/amd64 on this ARM64 host)
podman build --platform linux/amd64 -t ai-git-bot:local .
```

The Maven `build` stage always runs on `$BUILDPLATFORM` (the jar is arch-independent),
so dependency resolution and compilation never run under emulation. The runtime stage
runs per target platform.

## Sharp edges

- **Cross-arch on this host**: the podman machine (aarch64 WSL, Fedora 44 container
  image) had no qemu binfmt handlers registered as of 2026-12-21; a
  `--platform linux/amd64` build then fails at the first emulated `RUN` with
  `Exec format error`. Cause: `systemd-binfmt` skipped at boot because
  `ConditionPathIsMountPoint=/proc/sys/fs/binfmt_misc` was unmet, and the
  machine-setup ansible override (which clears that condition and mounts
  binfmt_misc in `ExecStartPre`) had never been `daemon-reload`ed.
  Repair: `podman machine ssh 'sudo systemctl daemon-reload && sudo systemctl restart systemd-binfmt'`.
  With the override active, handlers should re-register on every machine boot;
  rerun the repair command if an amd64 build ever hits `Exec format error` again.
- **Flyway version collisions**: migration versions must be unique per folder. The
  2026-12-21 merge of `grounded-re-review-v2` into `upstream/develop` produced two
  `V2026_12_21_1000__*.sql` files in both `h2` and `postgresql`
  (`ai_integration_structured_output` from upstream, `review_grounding_state` from
  the branch). Flyway refuses to start on duplicate versions. Fixed 2026-12-22:
  the branch file is now `V2026_12_21_1100__review_grounding_state.sql` in both
  folders; upstream keeps version 1000 (deployed DBs may already carry it).
- **Enforcer dependency whitelist**: `pom.xml` bans all direct dependencies except
  an explicit include list; a new dependency without a whitelist entry fails the build.
- **SBOM stage ordering**: `app-sbom` must stay before the runtime stage; CI exports
  it with `--target app-sbom`.
- **Test runs inside the container**: the `build` stage is Alpine and ships **no
  `git` and no `ssh-keygen`**; many tests shell out to both (workspace operations,
  SSH key generation). CI runs on ubuntu-latest where they exist, so a container
  test run must install them first, or ~120 tests fail with
  `Cannot run program "git"` and the ssh-keygen-guarded tests stay skipped:

  ```bash
  podman build --target build -t ai-git-bot:testrun .
  podman run --rm ai-git-bot:testrun sh -c \
    "apk add --no-cache git openssh-client && mvn --batch-mode verify"
  ```

  Verified 2026-12-22 with this recipe: 5724 tests, 0 failures, 0 errors, 89 skipped.

## Troubleshooting: Flyway checksum mismatch after a migration rename

Flyway identifies applied migrations by **version**, and its checksum covers file
**content only** (line-based CRC32, insensitive to line endings and trailing
whitespace). Renaming an already-applied migration file therefore leaves the old
history row pointing at a version that now resolves to a different file →
`Migration checksum mismatch` and a failed boot. Real case 2026-12-22:
`V58__review_grounding_state.sql` (applied to a deployed DB) was later renamed to
`V2026_12_21_1100__review_grounding_state.sql`; version 58 then resolved to
`V58__git_integration_token_length.sql` and startup died.

- **Diagnose**: compare the history row's `checksum` against candidate files using
  the app's own calculator — `org.flywaydb.core.internal.resolver.ChecksumCalculator`
  (in `flyway-core`, inside the image). The file whose checksum matches reveals what
  was actually applied.
- **Repair**: relabel the stale row to the migration's current version/description/
  script (`UPDATE flyway_schema_history SET ...`), guarded by the exact checksum and
  by the presence of the objects the migration creates. Never overwrite a checksum
  with a different file's value. Restart: Flyway re-applies versions genuinely missing
  from the history.
- **Prevent**: don't rename migrations that may have been applied anywhere; add a new
  version instead.

