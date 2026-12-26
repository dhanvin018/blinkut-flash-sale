# Blinkut Flash Sale: project instructions

AccioJob Round 2 hackathon submission (Software Engineer, Backend). Brief: `docs/brief.md`. **Deadline: Sun 2026-12-27 23:59 IST.** AI tools are allowed; Dhanvin must be able to defend every decision in the walkthrough (consistency model, hardest race, broker choice, what breaks first at 10x).

These rules apply to **every session**: the PC terminal, VS Code, and cloud sessions from the Claude app on the phone (claude.ai/code). They are not optional, and Dhanvin's explicit instruction in the current session is the only thing that overrides them.

## 1. Session protocol

### 1a. Start of every session (before reading code or answering)
1. `git fetch --prune && git checkout main && git pull --ff-only`. Work may have been merged from another device.
2. Read `docs/STATUS.md` (done / in progress / next / open PRs / learning notes) and the ADRs in `docs/adr/` that the task touches.
3. Check open work: `gh pr list` and the latest CI run on `main` (`gh run list --limit 3`). A red `main` is fixed before anything new starts.
4. Tell Dhanvin in 2–3 lines: where things stand, what you're about to do, which branch you'll use. Then wait for a go if the task is unclear.

### 1b. Cloud session: before the first edit (in addition to 1a)
Cloud sessions run on a fresh copy of the repo with no access to Dhanvin's PC, AWS or secrets.
1. Confirm you are on a **new branch** created from an up-to-date `main` (section 2), never on `main`.
2. Check the toolchain: `java -version` (needs 21) and `./mvnw -B -q -DskipTests package`. If Maven can't download dependencies, stop and tell Dhanvin (environment network setting); don't work around it.
3. Check whether Docker works (`docker info`). If not, integration tests can't run here; say so up front and plan to rely on CI.
4. Restate the task and which files you'll touch. If it touches inventory reservation or saga transition logic, confirm Dhanvin is writing or dictating it (section 3).
5. No AWS, no secrets: never ask for, paste or store AWS keys, tokens or the webhook secret. Deployment only happens through CI after a merge to `main`.

### 1c. End of every session
1. Everything committed and pushed on its branch; PR opened or updated (section 2). Nothing left only on the local disk.
2. `docs/STATUS.md` updated **in the same PR**: done / in progress / next, open PRs, and one session-log line (`YYYY-MM-DD (pc|cloud): what happened`).
3. **Optimization backlog:** any performance or capacity issue observed in the session (slow test, latency, CPU, queueing) goes into `docs/OPTIMIZATIONS.md` with its evidence, even if it isn't fixed now.
4. **Decision log:** every choice made in the session (design, trade-off, tool, process) gets a row in `docs/DECISIONS.md` in the same PR: what, why, what was rejected, who decided, where it lives.
5. **Learning notes** in STATUS.md: concepts covered, mistakes made, what to practise. The PC session moves them into Dhanvin's growth log (`~/.claude/growth/progress.md`).
6. **End-of-day concepts page (daily practice):** at the end of each working day, write a Notion page "Blinkut Round 2: concepts, <date>" covering every concept explored that day (the problem, the idea, the trade-off, how it showed up in this project, likely interview questions, Dhanvin's mistakes and fixes). Link it from STATUS.md. If the session can't reach Notion, write the content under "Learning notes" and the next PC session publishes it.
7. **Notion study guide in sync (section 1d):** every merged change that touches design, behaviour, decisions, requirements or status updates the study guide in the same session.

### 1d. Keep the Notion study guide in sync with the repo
The study guide is how Dhanvin learns the system end to end (on his phone, while travelling) and the source for his quizzes. It must never describe a system that no longer exists.

Hub: [Blinkut Flash Sale: architecture study guide](https://app.notion.com/p/43f80e893b1981b7a475d7d82082fba1). Pages:

| Page | Notion id | Update it when the repo changes... |
|---|---|---|
| Hub (built / not built table, reading order) | `43f80e893b1981b7a475d7d82082fba1` | a feature becomes built or live; a page is added |
| 0. Words to know first | `43f80e893b1981689147cd303c584d4c` | a new term appears anywhere in the guide |
| 1. Problem and shape of the system | `43f80e893b198144b2edfd3eb84ad3b0` | services, data placement, trust, deployment |
| 2. Inventory: zero oversell | `43f80e893b198191af89cbed1d799392` | reserve, release, confirm, stock schema |
| 3. Reservation expiry | `43f80e893b1981d284bae711c14d48cb` | TTL, sweeper, lazy expiry |
| 4. Checkout API and webhook | `43f80e893b198125a510f0cb90d1c168` | checkout, idempotency, webhook, gateway routes |
| 5. Payment provider | `43f80e893b1981e6a416db22fe8337eb` | payment-mock, timers |
| 6. Events: outbox, relay, broker, consumers | `43f80e893b1981738f5fe6c8a6c824ff` | events, topics, relay, consumers, catalog read model, replay |
| 7. Checkout saga | `43f80e893b1981e798c0d5aca7926fd8` | saga states, jobs, timers |
| 8. One order, end to end | `43f80e893b1981e6a138d44640ca02f6` | anything on the reserve → CONFIRMED path |
| 9. Races and failure timelines | `43f80e893b19812a9cf7d46c6a990d62` | a new race, failure mode or recovery path |
| 10. Decision log | `43f80e893b19817f9a6be1bb3ca8b447` | every new row in `docs/DECISIONS.md` |
| 11. Gaps, optimizations, 10x | `43f80e893b19810e9bfadd7a2c72e276` | `docs/OPTIMIZATIONS.md` changes; an item gets built |
| 12. Self-test | `43f80e893b1981828ae8f6f04bf0a1ac` | a new concept worth a question (add a toggle Q + answer) |
| 13. Requirements → decisions map | `43f80e893b1981a5bb99fe09053bf069` | a requirement gets new decisions, new proof, or a new status |
| 14. Decisions (database) | `44080e893b1981139c7ec28f4606bfd8` | every new row in `docs/DECISIONS.md` (one database row each) |
| 15. Optimizations (database) | `44080e893b198199b298c332a4350e28` | an item in `docs/OPTIMIZATIONS.md` is added or changes status |

Rules:
1. **When:** after the PR merges (the guide describes `main`, i.e. what is live), in the same session. Put "Notion study guide updated: <pages>" in the session-log line of STATUS.md.
2. **Small edits, not rewrites:** fetch the page first, change only the affected sections (`update_content` / `insert_content`), keep the existing structure. A new feature with no home gets a new numbered page under the hub, added to the hub's reading order and to the table above (in a PR).
3. **Requirements map (page 13) is always checked:** for each change, name the functional (F1-F12) and non-functional (N1-N11) requirements it serves, add the decision numbers and the proof (test name or measurement), and update the status (planned → built → live). A new requirement gets a new card.
4. **Style (Dhanvin's request, 2026-12-24):**
   - define every new term before using it: one plain line + an everyday picture, and add it to page 0;
   - short sentences, one idea each, everyday words;
   - concrete setups and numbered timelines for anything concurrent (T1, T2, ...);
   - each requirement card in the same shape: **the need → how we meet it (decision #s) → how we know it works → status**;
   - honest status: never mark something built before it is merged and live.
5. **Cloud sessions without Notion access:** add a "Notion updates pending" list to STATUS.md (page + what to change); the next PC session applies it and clears the list.
6. Notion pages stay private drafts; never share or publish them without Dhanvin's request.

## 2. Git workflow: branch → PR → verify → merge

**Nothing is committed directly to `main`.** `main` is what's deployed: every merge to `main` deploys to the live VM.

1. **Branch per task** from up-to-date `main`: `feat/<task>`, `fix/<task>`, `docs/<task>`, `chore/<task>`, `test/<task>`. One task per branch.
2. **Small commits** with Conventional Commit messages (`feat:`, `fix:`, `docs:`, `chore:`, `test:`, `refactor:`). Push often.
3. **Open a PR** early (draft is fine) with: what, why, how it was tested (which commands ran where), risks, and the ADR it implements. Aim for under ~300 changed lines so it can be reviewed on a phone.
4. **Verification, all required before merge:**
   - CI is green on the PR (`ci / test` at minimum). Never merge on red or pending.
   - Tests for the change exist where they matter: concurrency/saga/idempotency logic needs a test that would fail without the change.
   - Behaviour that can be checked locally was checked (e.g. `./mvnw -B verify`, `docker compose up`), and the PR says so.
   - Dhanvin has reviewed the PR and **explicitly approved the merge** ("merge PR #n"). Claude never merges on its own judgement.
5. **Merge** with squash or a merge commit (no force-push to `main`, ever). Delete the branch after merging.
6. **After merge:** watch the `deploy` job. If it fails, the next task is fixing it (on a `fix/` branch), and the PR that broke it is noted in STATUS.md.
7. Hotfix exception: none. A production fix still goes through a branch and a green CI run; it can just be a very small PR.

Branch protection on `main` can't be enforced by GitHub while the repo is private on a free plan; once public (Sat 12-26), turn on a ruleset: require a PR, require the `ci / test` check, block force-pushes. Until then this section is the enforcement.

## 3. How we work (pair mode)
- **Dhanvin writes:** the inventory reservation logic (reserve/confirm/release, TTL sweeper, Flyway schema for stock/reservation; ADR 0002) and the checkout saga transitions (ADR 0003). Claude may give structure, interfaces, hints, tests and reviews for these, but must not write their implementation unless Dhanvin says `build mode` for that piece. From the phone he may dictate; type what he dictates and point out bugs.
- **Claude writes:** scaffolding, boilerplate, infra, docker-compose, CI/CD, deployment, k6 scripts, observability, dashboards, docs drafts.
- Explain AWS and DevOps steps before running them (help level HIGH, see the AWS section). Name the pattern or principle behind each design choice in one line.
- Challenge flawed designs directly; no flattery. Review Dhanvin's code like an interviewer: ask "what if two requests arrive at the same millisecond?"

## 4. Engineering rules
- **Design before code:** anything non-trivial gets an ADR in `docs/adr/` (context → decision → alternatives → consequences) before implementation. Don't contradict an accepted ADR; propose a new one.
- **Tests as specification:** unit tests for logic; Testcontainers integration tests for anything touching Postgres, Redpanda or Redis; the inventory concurrency test (N threads, K units → exactly K succeed) must always pass.
- **Every state change is guarded and idempotent** (ADR 0002, 0003): conditional updates, unique constraints, dedupe tables. A PR that adds an unguarded state change is rejected.
- **Structured JSON logs** with `correlation_id` on every line and every event; no secrets or tokens in logs.
- **Flyway migrations are append-only:** never edit a migration that has run on the VM; add a new version.
- **Input validation** at every HTTP boundary; object-level authorization (query by id **and** owner, 404 otherwise).

## 5. Hard rules
- **Never commit secrets.** The repo becomes public before submission and the whole history becomes visible. Secrets live in SSM Parameter Store (`/blinkut/env`, `/blinkut/ghcr-token`) and GitHub Actions variables/secrets only. The webhook secret is an env var (`PAYMENT_WEBHOOK_SECRET`), never a literal in code or tests.
- **Keep the test-hook contract exactly** as in `docs/brief.md`: `POST /api/eval/setup`, `POST /api/cart/reserve` (409 sold out, 429 + Retry-After when shedding), `POST /api/checkout` with `Idempotency-Key`, `POST /api/payments/webhook` (`X-Signature: t=...,v1=...`), `GET /api/orders/:id`, `GET /api/stores/:storeId/products`.
- Ask before anything destructive or irreversible: force-push, deleting branches with unmerged work, deleting data or AWS resources, changing repo visibility, dropping the deployed database, changing IAM.
- Repo stays **private until Sat 2026-12-26 night**, then made public (Dhanvin's call, done by him or on his explicit request).

## 6. Stack and commands
- Java 21, Spring Boot 4.2, Maven multi-module, virtual threads; Postgres 16 (inventory on its own instance; catalog/checkout/notification share one, schema + role each; ADR 0001), Redpanda, Redis; Docker; GitHub Actions → GHCR → one AWS EC2 VM in ap-south-1 via docker compose; Caddy for HTTPS.
- Infra only (pg-main :5432 for catalog/checkout/notification, pg-inventory :5433, Redpanda, Redis): `docker compose up -d`
- Full stack in Docker: `docker compose --profile apps up -d --build` (needs `.env`, copy from `.env.example`)
- Redpanda Console (debug): `docker compose --profile tools up -d` → http://localhost:8090
- Build: `./mvnw -B -DskipTests package` · Test all (Testcontainers, needs Docker): `./mvnw -B verify` · One module: `./mvnw -B -pl inventory-service verify`
- One service: `./mvnw -pl inventory-service spring-boot:run` (uses infra on localhost)
- Ports: gateway 8080, catalog 8081, inventory 8082, checkout 8083, payment-mock 8084, notification 8085
- Layout: one Spring Boot 4.2 app per folder, each inherits spring-boot-starter-parent; root `pom.xml` only aggregates. Migrations in `<service>/src/main/resources/db/migration` (Flyway, one schema per service; roles/schemas created by `infra/postgres/init-main.sh` and `init-inventory.sh`).
- CI: `.github/workflows/ci.yml` runs `verify` on every PR and push; on `main` it also pushes images to GHCR and **deploys** via SSM (no SSH). Live: https://13-234-57-88.sslip.io (health: `/actuator/health`). A red `deploy` job prints the VM-side output; read it before retrying.
- Deploy files: `deploy/docker-compose.prod.yml` (Caddy is the only published service), `deploy/Caddyfile`, `deploy/remote-deploy.sh`.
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
