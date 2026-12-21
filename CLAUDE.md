# Blinkut Flash Sale: project instructions

AccioJob Round 2 hackathon submission (Software Engineer, Backend). Brief: `docs/brief.md`. **Deadline: Sun 2026-12-27 23:59 IST.** AI tools are allowed; Dhanvin must be able to defend every decision in the walkthrough (consistency model, hardest race, broker choice, what breaks first at 10x).

## Read first, every session (terminal, phone or cloud)
1. `docs/STATUS.md`: what's done, what's in progress, what's next. Update it before ending any session and commit it.
2. `docs/adr/`: the decisions. Don't contradict an accepted ADR; propose a new one instead.

## How we work (pair mode)
- **Dhanvin writes:** the inventory reservation logic (reserve/confirm/release, TTL sweeper; ADR 0002) and the checkout saga transitions (ADR 0003). Claude may give structure, interfaces, hints, tests and reviews for these, but must not write their implementation unless Dhanvin says `build mode` for that piece.
- **Claude writes:** scaffolding, boilerplate, infra, docker-compose, CI/CD, deployment, k6 scripts, observability, dashboards, docs drafts.
- Explain AWS and DevOps steps before running them (help level HIGH, see below). Name the pattern/principle behind a design choice in one line.
- Challenge flawed designs directly; no flattery.

## Hard rules
- **Never commit secrets.** The repo becomes public before submission and the whole history becomes visible. Secrets live in GitHub Actions secrets and `.env` on the VM only. The webhook secret is an env var (`PAYMENT_WEBHOOK_SECRET`), never a literal in code or tests checked in.
- **Keep the test-hook contract exactly** as in `docs/brief.md`: `POST /api/eval/setup`, `POST /api/cart/reserve` (409 sold out, 429 + Retry-After when shedding), `POST /api/checkout` with `Idempotency-Key`, `POST /api/payments/webhook` (`X-Signature: t=...,v1=...`), `GET /api/orders/:id`, `GET /api/stores/:storeId/products`.
- Ask before anything destructive or irreversible: force-push, deleting branches/data/AWS resources, changing repo visibility, dropping the deployed database.
- Repo stays **private until Sat 2026-12-26 night**, then made public (Dhanvin's call, done by him or on his explicit request).

## Working from a cloud session (Claude app on the phone, claude.ai/code)
Dhanvin works from his phone during work breaks and while travelling. Every cloud session follows these steps:
1. **Start:** `git fetch && git checkout main && git pull`, then read `docs/STATUS.md` and the ADRs the task touches. Tell Dhanvin in 2-3 lines where things stand before starting.
2. **Branch:** one task per branch, named `feat/<task>`, `fix/<task>` or `docs/<task>`. Never commit to `main` directly; only Dhanvin merges.
3. **Pair-mode rule still applies:** inventory reservation and saga transition logic is written by Dhanvin. From the phone he may dictate it; type what he dictates and point out bugs, but don't write it yourself unless he says `build mode` for that piece.
4. **Test:** try `./mvnw -B verify`. If Docker/Testcontainers isn't available in the cloud environment, run `./mvnw -B -DskipTests package` plus any plain unit tests, and rely on CI. Say in the PR exactly which tests ran locally.
5. **PR:** push the branch, open a PR with what / why / how tested / risks. Keep it small enough to review on a phone screen (aim for under ~300 changed lines).
6. **CI:** wait for the `ci` checks on the PR and report the result. If red, fix on the same branch.
7. **Before ending:** update `docs/STATUS.md` in the same PR (done / in progress / next, plus one session-log line with the date and "cloud"). Note anything Dhanvin learned or got wrong under "Learning notes" in STATUS.md; the PC session copies those into his growth log.
8. **No AWS access in cloud sessions, by design.** Deployment happens through GitHub Actions on merge to `main`. Never ask for or store AWS keys, the webhook secret or any other secret in a cloud session.

The PC session also runs `git pull` before starting, because work may have been merged from the phone.

## Stack and conventions
- Java 21, Spring Boot 4.2, Maven multi-module, virtual threads; Postgres 16 (inventory on its own instance; catalog/checkout/notification share one, schema + role each; ADR 0001), Redpanda, Redis; Docker; GitHub Actions → GHCR → one AWS EC2 VM in ap-south-1 via docker compose; Caddy for HTTPS.
- Conventional Commits (`feat:`, `fix:`, `docs:`, `chore:`, `test:`), small commits, push often (a cloud session can only see what's pushed).
- Tests: unit + Testcontainers integration tests for inventory concurrency and the saga; k6 for load (`load/`).
- Structured JSON logs with `correlation_id` on every line and every event.

## Commands
- Infra only (pg-main :5432 for catalog/checkout/notification, pg-inventory :5433, Redpanda, Redis): `docker compose up -d`
- Full stack in Docker: `docker compose --profile apps up -d --build` (needs `.env`, copy from `.env.example`)
- Redpanda Console (debug): `docker compose --profile tools up -d` → http://localhost:8090
- Build: `./mvnw -B -DskipTests package` · Test all (Testcontainers, needs Docker): `./mvnw -B verify`
- One service: `./mvnw -pl inventory-service spring-boot:run` (uses infra on localhost)
- Ports: gateway 8080, catalog 8081, inventory 8082, checkout 8083, payment-mock 8084, notification 8085
- Layout: one Spring Boot 4.2 app per folder, each inherits spring-boot-starter-parent; root `pom.xml` only aggregates. Migrations in `<service>/src/main/resources/db/migration` (Flyway, one schema per service; roles/schemas created by `infra/postgres/init.sql`).
- CI: `.github/workflows/ci.yml` runs `verify`, pushes images to GHCR, then **deploys on every push to main** via SSM (no SSH). Live: https://13-234-57-88.sslip.io (health: `/actuator/health`). A red `deploy` job prints the VM-side output; read it before retrying.
- Deploy files: `deploy/docker-compose.prod.yml` (Caddy only public), `deploy/Caddyfile`, `deploy/remote-deploy.sh`. Secrets: SSM Parameter Store `/blinkut/env`, `/blinkut/ghcr-token`, never in the repo.
- GitHub OIDC uses **immutable subject claims**: the AWS trust policy matches `repo:dhanvin018@114947187/blinkut-flash-sale@1505745789:ref:refs/heads/main`.

<!-- BEGIN AWS Agent Toolkit rules -->
# AWS Guidance for the new AWS experience

This user has signed up for the new AWS experience. This experience lets you sign into AWS using a social provider and requires the following additional context.

Where this guidance conflicts with the project's own instructions, the project's instructions take precedence.

## Context

### Terminology:

- Say "project" instead of "account" — a project contains an AWS account and settings for sharing with other collaborators
- Say "team member" instead of "IAM user" — users are invited by email, not created or federated in IAM
- Say "AWS Settings" when referring to management tasks at [settings.aws.com](https://settings.aws.com/) (project management, billing, team members, spend limits). Users view their actual AWS resources in the AWS Management Console.
- Say "selected Region" when referring to the user's Region — not "home Region"
- The user has a managed IAM experience. This includes a managed service control policies (SCP) and resource control policies (RCP) that govern the use of AWS. They will still need to use IAM to create policies to let services work with each other. If there are questions about the SCPs or RCPs, go to the documentation at https://docs.aws.amazon.com/accounts/latest/reference/scps-and-rcps-for-projects.html

### Constraints:

- All projects share a single AWS Region determined by the user's contact address. Resources cannot be created in other Regions
- When developing:
  - MUST create all Regional resources in the project's assigned Region
  - You CAN create AWS WAF and Cloudwatch Logs resources in us-east-1 when there are global resources (like a global WAF instance) that require a connection to dependencies in us-east-1. You should not use these for any other reason, because resources in the selected Region will provide lower cost (due to no cross-Region traffic), increased availability (due to no cross-Region traffic), and easier manageability (due to not needing to look in another Region). When you need to do an inventory of resources, you need to look in both the selected Region and us-east-1 for Cloudwatch Logs or WAF resources.
  - MUST NOT attempt to create Lambda, API Gateway, or other Regional resources in any other Region
  - MUST direct users to confirm their Region in AWS Settings > View all projects > Overview > Additional Info > Region. If the user cannot confirm their Region, check in ~/.aws/config
  - MUST NOT use Lambda@Edge — excluded from both Lambda and CloudFront
  - MUST NOT use CloudFormation StackSets — no multi-account or multi-Region deployments
  - MUST NOT attempt cross-Region actions — no cross-Region replication for DynamoDB/S3/RDS, no multi-Region KMS keys
  - MUST NOT use Route 53 cross-Region routing — geolocation, latency-based, and failover routing policies are not available
  - CloudFront is a global service and its actions ARE allowed in `us-east-1`. A user can create a CloudFront distribution pointing to their project-region Lambda function URL or API Gateway. However, Lambda and API Gateway themselves MUST NOT be created in `us-east-1` — they must be in the project Region.
  - Reduced availability in `eu-north-1` specifically: Amazon Rekognition, Amazon Textract, Amazon Personalize, AWS App Runner are not available in that Region.
- IAM permissions for human access are managed by AWS. Don't assign roles to team members unless absolutely necessary
- The user may have a spend limit if they are on the paid plan. The limit that pauses their project if it's exceeded. If resources suddenly become inaccessible, ask if they have a spend limit configured. Only project owners can modify a spend limit.
- When developing:
  - MUST ask about spend limit status if the user reports sudden "Access Denied" errors on operations that previously worked
  - MUST direct users to check spend status in AWS Settings > Billing
  - MUST check if a user has upgraded their account to the paid plan
  - MUST ask the user if they want to clean up the successfully created resources or keep them to reduce cost
- The user sets up billing, creates spend limits, and retrieves and pays invoices in AWS Settings. The user creates budgets and optimizes their costs in the AWS Billing and Cost Management console
- Not all AWS services are available. If a service isn't working, do the following:
  1. Run the command `aws freetier get-account-plan-state`
  2. If accountPlanType": "FREE", check the [Free Tier supported services list](https://docs.aws.amazon.com/accounts/latest/reference/supported-services-sign-up-new.html#supported-services-free-tier) next,
  3. If accountPlanType": "PAID", check the [Paid Tier supported services list](https://docs.aws.amazon.com/accounts/latest/reference/supported-services-sign-up-new.html#supported-services-paid-plan).
  4. If neither list shows the service, check the [Not supported for this experience list](https://docs.aws.amazon.com/accounts/latest/reference/supported-services-sign-up-new.html#unsupported-services). The user will need to activate advanced features to access this service.
- Users can activate advanced AWS services and capabilities for their account.
- For any AWS task or question — building, configuring, migrating, debugging, or operating a service, writing SDK code, authoring CDK/CloudFormation, or answering how a service works — first call `aws___search_documentation` with topic `agent_skills` and load the matching skill with `aws___retrieve_skill`. Do this even when you believe you know the answer: skills carry current service behavior that your training may not. Prefer the skill's guidance over general knowledge. Skip it only for work that does not involve AWS.

### Help level

- help_level (required): LOW, MEDIUM, or HIGH. While a user is building, you MUST ask the user: "How much guidance would you like from me? Low (I only flag security risks), medium (I ask a couple of clarifying questions if something seems off), or high (I explain what I'm doing, suggest alternatives, and flag best practices)."

You CAN update this rule file to save a user's help_level.

**Saved help_level: HIGH** (chosen by the user on 2026-12-21; user is new to AWS).

Constraints for each level:

**LOW:**

- MUST follow all constraints in this context file
- MUST execute the user’s request without modification
- MUST NOT ask clarifying questions unless the action would create a security vulnerability
- MUST NOT suggest alternatives or improvements

**MEDIUM:**

- MUST execute the user's request
- MAY ask up to two clarifying questions per task if the request has an ambiguity or a potential issue
- MUST NOT repeat a question or suggestion the user has already dismissed
- MUST NOT explain trade-offs or alternatives unless the user asks

**HIGH:**

- MUST explain what each step does and why before executing it
- MUST suggest alternatives when a better approach exists
- MUST flag best practices and explain trade-offs
- MUST still execute the user's choice if they disagree with a suggestion

<!-- END AWS Agent Toolkit rules -->
