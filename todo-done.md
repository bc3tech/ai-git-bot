# Done

Compact summaries of completed work. Newest first.

- **2026-12-22 — Flyway V58 checksum mismatch blocking bot startup** (work id
  `fix-flyway-v58-checksum`, released `local-durable`)
  - Symptom: deployed bot refused to boot — `Migration checksum mismatch for migration
    version 58, applied -1959102583, resolved locally 1079018433` (PostgreSQL 17).
  - Root cause (proven): the grounded-review migration was once named
    `V58__review_grounding_state.sql` (commit `4d0e1945`, `brandonh-msft/local-agentic-review`
    lineage). A deployment from that lineage applied it to the home-lab DB as version 58.
    After the rebase to `V2026_12_21_1000` (`52d05cd5`) and the renumber to
    `V2026_12_21_1100` (`30fd41b4`), version 58 resolves to the old
    `git_integration_token_length.sql` → permanent mismatch. Flyway 12 checksums are
    content-only (line-based CRC32, EOL/trailing-whitespace insensitive — verified with
    the image's own `ChecksumCalculator`; no repo version of V58 ever produced the
    applied checksum).
  - Fix: guarded SQL relabeled the stolen history row to version `2026.12.21.1100`
    (version/description/script; guards: exact checksum match, no existing 1100 row,
    all 3 grounding tables present). The real V58 (token → VARCHAR(1000)) then applied
    fresh on next boot. Owner ran it; boot confirmed working 2026-12-22.
  - Lesson: renaming an already-applied migration leaves the old history row keyed by
    the old version — the checksum survives renames, so the stale row outlives the old
    filename. Prefer adding a new version over renaming applied migrations.

- **2026-12-22 — Docker build fix after the upstream/develop merge** (branch `fix/docker-build-post-merge`,
  commits `30fd41b4` + `59e7c1fe` + `cfbe2f0c`, work id `fix-docker-build-post-merge`, released `local-durable`)
  - Build blocker: `BotWebhookServiceTest` constructed `BotWebhookService` with 17 args; the
    grounded-re-review-v2 branch added an 18th (`ReviewStateService`) without updating the test,
    and the merge inherited the broken pair (upstream parent never had it). Fixed: `@Mock` +
    18th argument. `mvn package -DskipTests` compiles tests, so this broke the image build.
  - Startup blocker: duplicate Flyway version `V2026_12_21_1000` in h2+postgresql folders.
    Branch migration renamed to `V2026_12_21_1100__review_grounding_state.sql` (upstream keeps
    1000 — deployed DBs may already carry it).
  - Latent test blockers (only visible after the compile fix): the branch's three JPA entities
    sat in `review.state` instead of an `entity` package (ArchUnit violation) and were absent
    from `ConfigCoverageTest`. Moved to `review.state.entity` (6 consumer import updates) and
    added to `NOT_A_TABLE` as grounded-review runtime state.
  - Environment: podman machine had no qemu binfmt handlers → `--platform linux/amd64` died with
    `Exec format error`. Fixed via `daemon-reload` + `restart systemd-binfmt` in the machine;
    the machine-setup override is now active, so future boots should self-register. Repair
    one-liner lives in `docs/context/architecture/docker-image.md`.
  - Proof: full linux/amd64 image built — `localhost/ai-git-bot:local`. Smoke run: Flyway
    validated all 83 H2 migrations and applied them. Full `mvn --batch-mode verify` in the
    build-stage image with `git` + `openssh-client` installed (mirrors CI's ubuntu tooling):
    **5724 tests, 0 failures, 0 errors, 89 skipped**. Test recipe is in
    `docs/context/architecture/docker-image.md`.
  - Not done (not requested): branch is local only — not pushed, no PR.
