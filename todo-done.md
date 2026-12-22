# Done

Compact summaries of completed work. Newest first.

- **2026-12-22 — Docker build fix after the upstream/develop merge** (branch `fix/docker-build-post-merge`,
  commit `30fd41b4`, work id `fix-docker-build-post-merge`, released `local-durable`)
  - Build blocker: `BotWebhookServiceTest` constructed `BotWebhookService` with 17 args; the
    grounded-re-review-v2 branch added an 18th (`ReviewStateService`) without updating the test,
    and the merge inherited the broken pair (upstream parent never had it). Fixed: `@Mock` +
    18th argument. `mvn package -DskipTests` compiles tests, so this broke the image build.
  - Startup blocker: duplicate Flyway version `V2026_12_21_1000` in h2+postgresql folders.
    Branch migration renamed to `V2026_12_21_1100__review_grounding_state.sql` (upstream keeps
    1000 — deployed DBs may already carry it).
  - Environment: podman machine had no qemu binfmt handlers → `--platform linux/amd64` died with
    `Exec format error`. Fixed via `daemon-reload` + `restart systemd-binfmt` in the machine;
    the machine-setup override is now active, so future boots should self-register. Repair one-liner
    lives in `docs/context/architecture/docker-image.md`.
  - Proof: full linux/amd64 image built — `localhost/ai-git-bot:local`, image id
    `53544467b9dbcb7219b3a03401d9339c383ac1309f7386d1736b3258f57bf5e3` (5.42 GB). Smoke run:
    Flyway validated all 83 H2 migrations and started applying them (duplicate-version error gone).
  - Not done (not requested): branch is local only — not pushed, no PR. Full `mvn test` suite not
    run (image build skips test execution; only compilation was the blocker).
