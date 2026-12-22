# Testing

- Unit tests: `mvn test` — requires Linux + Java 25 + Maven 3.9+ (maven-enforcer
  `requireOS=linux`). Run in WSL or inside the built image, not on Windows directly.
- The image ships a full JDK + Maven so PR build-validation agents can run
  `mvn compile` / `mvn test` inside it.
- The Docker build skips tests: `mvn package -DskipTests -o` (offline, after a cached
  online `dependency:go-offline` layer).
- `systemtest/` holds sample apps (each with its own Dockerfile) used by E2E flows;
  they are not part of the image build.
- No eval harness found in-repo as of 2026-12-21; see `docs/context/eval-map.md`.
