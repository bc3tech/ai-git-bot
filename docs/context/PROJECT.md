# PROJECT — ai-git-bot

Spring Boot bot (Java 25, Maven) that runs AI-driven PR review and issue workflows
against Gitea, GitHub, GitLab, Azure DevOps, and Bitbucket. This workspace is the
`bc3tech/ai-git-bot` fork; upstream is `tmseidel/ai-git-bot`.

Confidence: verified — facts below were checked against the repo on 2026-12-21.
Scope note: lean bootstrap scoped to the Docker-build fix task; full inventory and
eval-map deferred (see `memory-maintenance.md`).

## What this is

- Java 25 / Spring Boot application; the packaged jar runs the bot.
- Flyway manages the schema. Migrations live in
  `src/main/resources/db/migration/h2` (dev/test) and `.../postgresql` (prod).
  Version schemes coexist: legacy `V<n>__*.sql` and dated
  `V<yyyy>_<mm>_<dd>_<seq>__*.sql`. Two files sharing one version break startup.
- The Docker image doubles as the runtime for PR build-validation agents, so it
  ships a JDK, Maven, Node, .NET SDKs, Python, Go, Rust, Playwright, Cypress, k6.

## Run / build / test

- Image build (local, podman): `podman build --platform linux/amd64 -t ai-git-bot:local .`
  - Host is Windows ARM64 (RTX Spark); the podman machine is aarch64.
  - `linux/amd64` runtime stages need qemu binfmt handlers registered in the machine
    first (see `architecture/docker-image.md`).
  - The Maven build stage is pinned to `--platform=$BUILDPLATFORM`, so it never runs
    under emulation.
- App build: `mvn package -DskipTests` — requires Linux, Java 25+, Maven 3.9+
  (maven-enforcer `requireOS=linux`; build inside the image or WSL, not on Windows).
- Tests: `mvn test` (see `operations/testing.md`).
- Docs: `doc/DEPLOYMENT.md`, `doc/LOCAL_DEVELOPMENT.md`, `doc/SBOM.md`.

## Subsystem index (lean)

| Area | First files | Doc |
|---|---|---|
| Docker image + build pipeline | `Dockerfile`, `docker/install-execute-code-sandbox.sh`, `.github/workflows/image-build.yml`, `.github/workflows/docker-publish.yml` | `architecture/docker-image.md` |
| DB migrations | `src/main/resources/db/migration/{h2,postgresql}` | landmine note in `architecture/docker-image.md` |
| PR workflows / review grounding | `src/main/java/org/remus/giteabot/prworkflow/`, `.../review/` | not mapped yet; see `docs/plans/2026-10-08-001-feat-grounded-re-reviews-plan.md` |
| Provider API clients | `src/main/java/org/remus/giteabot/repository/` | not mapped yet |

## Active work

- (none — last completed: Docker-build fix 2026-12-22, see `todo-done.md`)

## Not mapped (deliberate, lean bootstrap)

- Full source inventory, eval-map depth, component table: deferred. Reason: bounded
  bug-fix task. Request a full `kb-map-bootstrap` if deep indexing is wanted.
