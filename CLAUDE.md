# Blinkut Flash Sale: engineering guide

Conventions for anyone (or any AI assistant) changing this repository. The brief is in `docs/brief.md`, the
architecture in `docs/architecture.md`, and the reasons behind it in `docs/adr/` and `docs/DECISIONS.md`.

## Workflow
- Nothing is committed directly to `main`: every merge to `main` deploys to the live VM.
- One branch per task (`feat/`, `fix/`, `docs/`, `chore/`, `test/`), Conventional Commits, a PR with what, why,
  how it was tested, and risks.
- Merge only after `ci / test` is green and the PR has been reviewed and approved. Never force-push `main`.
- After a merge, watch the `deploy` job. A failed deploy is fixed before anything new starts.
- Record each decision in `docs/DECISIONS.md` and each observed performance issue in `docs/OPTIMIZATIONS.md`,
  in the same PR as the change.

## Engineering rules
- **Design before code:** anything non-trivial gets an ADR first. Don't contradict an accepted ADR; propose a new one.
- **Every state change is guarded and idempotent** (ADR 0002, 0003): conditional updates, unique constraints,
  dedupe tables.
- **Tests as specification:** unit tests for logic, Testcontainers for anything touching Postgres or Redpanda.
  The inventory concurrency test (N threads, K units → exactly K succeed) must always pass.
- **Flyway migrations are append-only:** never edit one that has run, not even a comment (the checksum changes).
- **Structured JSON logs** with `correlation_id` on every line and event; no secrets or tokens in logs.
- **Validate input at every HTTP boundary.** Object-level authorization: query by id **and** owner, 404 otherwise.
- **Never commit secrets.** They live in AWS SSM Parameter Store and GitHub Actions only.
- **Keep the public API contract exactly** as in `docs/brief.md` and `docs/api/openapi.yaml`.

## Commands
- Infrastructure only: `docker compose up -d`
- Full stack: `docker compose --profile apps up -d --build` (needs `.env`, copy from `.env.example`)
- Build: `./mvnw -B -DskipTests package` · all tests (needs Docker): `./mvnw -B verify` · one module:
  `./mvnw -B -pl inventory-service verify`
- Ports: gateway 8080, catalog 8081, inventory 8082, checkout 8083, payment-mock 8084, notification 8085

## Layout
One Spring Boot app per folder; the root `pom.xml` only aggregates. Migrations are in
`<service>/src/main/resources/db/migration`, one schema per service. Deployment files are in `deploy/`, and
operations are in `docs/runbook.md`.
