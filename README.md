# PayFlow — Distributed Payment System

A **personal educational portfolio project** demonstrating durable money-transfer workflows with Java 21, Spring Boot 3.5.9, PostgreSQL 17, Kafka, Redis and a React dashboard. It is not a bank, does not move real money, and makes no regulatory/compliance or production-readiness claims. No employer accounts, credentials, private registries, shared CI workflows or corporate integrations are required.

## What it demonstrates

- Seven independently deployable backend services and database-per-service boundaries.
- Customer registration/login, account ownership checks, customer/admin roles and a gateway with Redis-backed rate limiting.
- Exact decimal USD balances, idempotent operations, immutable operation history and balanced transfer-ledger entries.
- A durable saga with compensation before credit settlement, forward recovery after credit, transactional outbox and at-least-once Kafka delivery.
- Notification retry/dead-letter handling and reconciliation records.
- A responsive React/TypeScript dashboard and real-container integration/HTTP acceptance tests.
- Local Docker Compose plus **undeployed personal GCP Terraform reference templates**.

## Architecture

```mermaid
flowchart TD
    Browser[Browser] --> UI[React + nginx :3000]
    UI --> Gateway[Gateway :8080]
    Gateway --> Redis[(Redis 7)]
    Gateway --> Auth[Auth :8081]
    Gateway --> Account[Account :8082]
    Gateway --> Transfer[Transfer :8083]
    Gateway --> Notification[Notification :8085]
    Gateway --> Reconciliation[Reconciliation :8086]
    Transfer --> Account
    Transfer --> Ledger[Ledger :8084]
    Transfer --> Outbox[(Transfer outbox)]
    Outbox --> Kafka[Kafka 3.9.1 KRaft]
    Kafka --> Notification
    Reconciliation --> Transfer
    Reconciliation --> Ledger
    Auth --> AuthDB[(Auth DB)]
    Account --> AccountDB[(Account DB)]
    Transfer --> TransferDB[(Transfer DB)]
    Ledger --> LedgerDB[(Ledger DB)]
    Notification --> NotificationDB[(Notification DB)]
    Reconciliation --> ReconciliationDB[(Reconciliation DB)]
```

| Module | Responsibility | Internal default port | Database |
| --- | --- | --- | --- |
| `gateway-service` | Public routing, JWT checks, rate limits, API documentation | 8080 | Redis only |
| `auth-service` | Registration, BCrypt passwords, local JWT issuance, admin bootstrap | 8081 | `payflow_auth` |
| `account-service` | Owned accounts, balance mutations, operation history, demo funding | 8082 | `payflow_account` |
| `transfer-service` | Request idempotency, saga state, recovery, outbox | 8083 | `payflow_transfer` |
| `ledger-service` | Immutable paired debit/credit postings | 8084 | `payflow_ledger` |
| `notification-service` | Kafka consumption, simulated delivery, retries/DLT | 8085 | `payflow_notification` |
| `reconciliation-service` | Recovery triggers and transfer/ledger consistency audits | 8086 | `payflow_reconciliation` |
| `common` | Shared security, error, domain and integration support | — | — |
| `frontend` | React dashboard served by nginx, same-origin API proxy | 8080 in container / 3000 on host | — |

Compose binds only the frontend (`127.0.0.1:3000`) and gateway (`127.0.0.1:8080`). Databases, Redis, Kafka and backend service ports are not published to the host. The six logical databases share one local PostgreSQL instance and one privileged local development user; this is intentionally **not** production database isolation.

## Run without Docker on Windows

For a local demonstration when Docker Desktop or elevation is unavailable, use the installed Java 21, Node.js 22 or newer and PostgreSQL 17 binaries. This is a deliberately reduced mode, not a replacement for the full distributed-system environment.

From **Command Prompt**:

```bat
cd /d "%USERPROFILE%\Downloads\Projects\payflow-distributed-payment-system"
start-local.cmd
```

The launcher builds the five core services, preserves your existing `.env` (or generates one if absent), creates its own PostgreSQL cluster on **127.0.0.1:55432**, starts the frontend at **http://localhost:3000**, and runs the idempotent demo seed. It does not use the existing system PostgreSQL database, Docker, cloud credentials or administrator privileges. Keep the terminal open.

Sign in as `sender@payflow.example` using `DEMO_CUSTOMER_PASSWORD` from your private `.env`. The recipient account ID is in `scripts/.demo-state.json`. Administrator access uses `ADMIN_EMAIL` and `ADMIN_PASSWORD` from `.env`.

| Available in this mode | Not running in this mode |
|---|---|
| Auth, Account, Transfer, Ledger and Reconciliation services; real PostgreSQL balances and financial history; dashboard and admin views | Redis gateway/rate limiting, Kafka broker and notification delivery |
| JWT, roles, ownership validation, locked balances, idempotency and durable saga recovery | Unified gateway Swagger; use the individual services' Swagger endpoints if needed |
| Transactional outbox persistence | Kafka publishing is explicitly paused; events remain pending, not falsely marked delivered |

Only Vite's explicitly selected `local-demo` mode routes browser APIs directly to the services. The production frontend still uses the gateway, and Kafka publication stays enabled by default outside this launcher. A visible local-demo banner identifies the limitations.

To stop safely from another Command Prompt:

```bat
cd /d "%USERPROFILE%\Downloads\Projects\payflow-distributed-payment-system"
stop-local.cmd
```

Pressing **Ctrl+C** in the launcher terminal also stops its processes. The launcher uses PID/start-time tracking and an owned-process shutdown request; it does not terminate unrelated programs. Financial data persists under gitignored `.local/postgres`. Logs are in `.local/logs`. Do not delete `.local` to stop the application, and do not regenerate `.env` against an existing cluster.

If PostgreSQL is installed elsewhere, use `start-local.cmd -PostgresBin "D:\PostgreSQL\17\bin"`. If frontend dependencies are missing, run `npm --prefix frontend ci` once before starting. Port conflicts fail explicitly rather than terminating another application. This convenience runner is for a single-user, loopback-only demonstration, not an internet-facing deployment.

## Run the full stack with Docker on Windows

### Prerequisites

- Docker Desktop running Linux containers, Docker Compose v2 supporting `--wait`; allocate approximately 10–12 GB memory and adequate build disk space.
- Node.js 22 for the seed and acceptance-test scripts.
- Java 21 only if running Gradle on the host. The checked-in **Gradle 8.14.3 wrapper** downloads Gradle; Docker builds need no host JDK.
- Internet access for public Maven, npm and Docker image downloads. No cloud account is needed.

From PowerShell in the project directory:

```powershell
# Confirm this is your LOCAL Docker Desktop Linux engine, not a remote/employer context.
docker context inspect desktop-linux --format "{{.Endpoints.docker.Host}}"

# Run once. Refuses to overwrite an existing .env.
powershell -NoProfile -ExecutionPolicy Bypass -File .\scripts\New-LocalEnvironment.ps1

# First build can take several minutes; limit concurrent JVM/image builds.
$env:COMPOSE_PARALLEL_LIMIT = '2'
docker --context desktop-linux compose up --build --detach --wait --wait-timeout 600
docker --context desktop-linux compose ps

# Registers synthetic users, creates accounts, then funds them as administrator.
node .\scripts\seed-demo.mjs
```

Open **http://localhost:3000**. Sign in as `sender@payflow.example` with the `DEMO_CUSTOMER_PASSWORD` in your private `.env`. The recipient is `recipient@payflow.example`, using the same local demo password. The seeder writes the two account IDs to gitignored `scripts/.demo-state.json` without writing tokens/passwords.

Newly created accounts correctly start at **zero**. The seed makes authenticated public `POST /api/admin/accounts/{id}/fund` calls to add USD 1,000.00 to each account. Its stable funding idempotency keys make a rerun safe; it does not repeatedly top up spent funds. Never manipulate balance tables directly to create a demo.

Choose the sender account and the recipient account ID to submit a transfer, then watch the state/balance/history refresh. Use the administrator email/password from `.env` for admin monitoring and reconciliation. Do not paste `.env` into screenshots, issue reports or shared chat.

Linux/macOS equivalent:

```sh
sh scripts/init-local-env.sh
COMPOSE_PARALLEL_LIMIT=2 docker compose up --build --detach --wait --wait-timeout 600
node scripts/seed-demo.mjs
```

On Windows, stop without losing data with `docker --context desktop-linux compose down`. On a confirmed local Linux/macOS context, use `docker compose down`. **Destructive reset:** adding `--volumes` permanently deletes local financial/demo data. Only do this when you intentionally want a fresh demo. Database creation scripts run only on an empty PostgreSQL volume; Flyway runs service schema migrations. Do not point these commands or Testcontainers at a remote/employer Docker daemon.

### Environment configuration

`.env.example` documents names but is not a runnable credential file. Initializers use cryptographic randomness and never overwrite `.env` or print values.

| Variable | Meaning |
| --- | --- |
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | Shared local-only database credential; default user `payflow` |
| `JWT_SECRET` | Base64 of at least 32 random bytes; shared signing/verification material |
| `INTERNAL_API_KEY` | At least 32 random characters for service-to-service requests |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | Bootstrap admin; password is 12–72 UTF-8 bytes |
| `DEMO_CUSTOMER_PASSWORD` | Local synthetic identities only; used by the seeder |
| `DB_URL`, `DB_USER`, `DB_PASSWORD` | Per-service JDBC settings (Compose supplies them) |
| `DB_POOL_SIZE` | Per-instance database pool maximum, default 5; minimum idle 1 and connection acquisition timeout 5 seconds |
| `AUTH_SERVICE_URL`, `ACCOUNT_SERVICE_URL`, `TRANSFER_SERVICE_URL`, `LEDGER_SERVICE_URL`, `NOTIFICATION_SERVICE_URL`, `RECONCILIATION_SERVICE_URL` | Internal routing, as applicable to each caller |
| `KAFKA_BOOTSTRAP_SERVERS` | `kafka:9092` locally, transfer/notification only |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_PASSWORD` | Gateway Redis settings; local private Redis omits AUTH |
| `GATEWAY_URL` | Frontend nginx upstream, `http://gateway-service:8080` locally |
| `PORT` | Service listening port; Cloud Run supplies 8080 |

Changing bootstrap credentials does **not** change an existing administrator's persisted password. Do not rotate `.env` secrets casually against existing database volumes. Protect `.env` with your OS account permissions; the POSIX initializer uses owner-only mode.

## Public API walkthrough

Base URL: `http://localhost:8080`. Swagger UI: `http://localhost:8080/swagger-ui/index.html` provides a selector for five public service APIs: authentication, accounts, transfers, notifications and reconciliation. The gateway exposes their documents through a strict `/v3/api-docs/{service}` allowlist, fetches only configured service documentation, removes non-`/api/` paths and rewrites server URLs to `/`. It does not accept arbitrary documentation URLs or forward caller credentials. Public registration/login operations are documented as anonymous; protected operations use the bearer scheme.

Import the collection and environment from [`postman/`](postman/) for manual exploration. Set tokens/passwords only in your local Postman environment and never export or sync populated values.

| Method/path | Access | Body/behavior |
| --- | --- | --- |
| `POST /api/auth/register` | Public | `{"email":"customer@example.test","password":"<12–72 UTF-8 bytes>"}` |
| `POST /api/auth/login` | Public | Same credentials; returns `accessToken`, `user`, expiry |
| `POST /api/accounts` | Customer | `{"name":"Primary"}`; zero starting balance |
| `GET /api/accounts?page=0&size=20` | Customer | Paginated object with `content` |
| `GET /api/accounts/{id}/balance` | Owner | `availableBalance` and `ledgerBalance` |
| `GET /api/accounts/{id}/transactions` | Owner | Account operation history |
| `POST /api/admin/accounts/{id}/fund` | Admin | `{"amount":"1000.00"}` plus `Idempotency-Key` |
| `POST /api/transfers` | Customer | Source/destination UUIDs and decimal amount; `Idempotency-Key` required |
| `GET /api/transfers/{id}` | Owner/admin | Poll authoritative transfer state |
| `GET /api/notifications` | Customer | In-app simulated delivery records |
| `GET /api/admin/transfers` | Admin | Transfer monitor |
| `POST /api/admin/reconciliation` | Admin | Execute bounded reconciliation |
| `GET /api/admin/reconciliation` | Admin | Reconciliation history |

Transfer request:

```json
{
  "sourceAccountId": "<sender-account-uuid>",
  "destinationAccountId": "<recipient-account-uuid>",
  "amount": "25.00"
}
```

Use `Authorization: Bearer <accessToken>` and a stable `Idempotency-Key` for one logical operation. `202 Accepted` includes `id` and `status`; it is **not** evidence of completed settlement. Reuse the exact key and payload when retrying an ambiguous request. A different payload under an existing key is a conflict, not a new transfer. Use a new key for a genuinely new transfer.

## Money, consistency and recovery

All accounts are USD. Monetary values use exact two-decimal arithmetic/database numeric columns, not binary floating-point for business calculations. API monetary values serialize as JSON strings to preserve precision in clients. In this **immediate settlement** model, `availableBalance` equals `ledgerBalance`; there are no holds, card authorizations, overdrafts or FX conversions.

```mermaid
sequenceDiagram
    participant C as Customer
    participant T as Transfer service
    participant A as Account service
    participant L as Ledger service
    participant K as Kafka
    participant N as Notification service
    C->>T: POST transfer + idempotency key
    T->>T: Persist PENDING + request fingerprint + saga
    T-->>C: 202 accepted, transfer ID
    T->>A: Idempotent DEBIT
    T->>T: Persist DEBITED
    T->>A: Idempotent CREDIT
    alt Definitive credit rejection
        T->>T: Persist COMPENSATING
        T->>A: Idempotent REFUND
        T->>T: Persist FAILED
    else Credit succeeds
        T->>T: Persist CREDITED
        T->>L: Idempotent balanced posting
        T->>T: Commit COMPLETED + outbox event atomically
        T->>K: Publish completed event
        K->>N: At-least-once delivery
        N->>N: Deduplicate event and simulate notification
    end
```

- Timeouts are **ambiguous outcomes**. Retry the same debit/credit/refund/posting operation identity instead of assuming failure and creating another mutation.
- Once `CREDITED`, recovery must proceed **forward** to ledger completion, not refund the sender while leaving the recipient credited. Persisted state, unique operation identities and recovery workers handle crashes between HTTP success and saga checkpointing.
- Account mutations enforce nonnegative balances and serialize conflicting balance updates. The ledger writes paired entries in a transaction and database constraints validate balanced postings. Operation and ledger history are append-only.
- This is a saga, **not a global ACID transaction** across services. Transient inconsistency is observable; reconciliation records findings and recovery attempts instead of pretending all partial failures disappear immediately.
- Transfer completion and outbox creation share a database transaction. A publisher crash after broker acknowledgement but before marking publication may duplicate an event. Consumers deduplicate by event ID. This is **at-least-once**, not end-to-end exactly-once delivery.
- The completion topic has **three partitions**. Kafka ordering applies only within a partition, not globally or across account transactions. Retry topics can reorder delivery. Notification delivery is not a financial ordering mechanism.
- Notifications are **simulated/in-app records**, not real email or SMS. Dead-letter records support inspection; external provider delivery and a replay UI are outside this demo.
- Administrator funding is synthetic money issuance and is **outside transfer-ledger accounting scope**. The transfer ledger demonstrates balanced transfers, not a complete bank general ledger or proof that funded account balances equal transfer-only ledger totals.

## Storage model

Relationships shown across services are logical identifiers only; there are no cross-database foreign keys.

```mermaid
erDiagram
    USERS ||--o{ USER_ROLES : has
    ROLES ||--o{ USER_ROLES : grants
    USERS ||--o{ ACCOUNTS : "owns (logical)"
    ACCOUNTS ||--o{ ACCOUNT_OPERATIONS : records
    USERS ||--o{ TRANSFERS : "initiates (logical)"
    TRANSFERS ||--|| IDEMPOTENCY_RECORDS : deduplicates
    TRANSFERS ||--|| SAGA_STATES : tracks
    TRANSFERS ||--o{ TRANSFER_HISTORY : records
    TRANSFERS ||--o| OUTBOX_EVENTS : publishes
    TRANSFERS ||--o| LEDGER_POSTINGS : "posts (logical)"
    LEDGER_POSTINGS ||--|{ LEDGER_ENTRIES : balances
    OUTBOX_EVENTS ||--o| NOTIFICATIONS : "delivers (logical)"
    RECONCILIATION_RECORDS {
        uuid id PK
        string status
        json findings
    }
    NOTIFICATION_DEAD_LETTERS {
        uuid id PK
        string topic
        int partition_id
        bigint offset_id
    }
```

Flyway migrations under each service's `src/main/resources/db/migration/` are the authoritative column/index/constraint definitions.

## Tests and CI

From Windows with Java 21 and Docker Desktop available:

```powershell
.\gradlew.bat checkstyleMain test integrationTest messagingTest bootJar
Push-Location .\frontend
npm ci
npm test
npm run build
Pop-Location

# Run after Compose is healthy. Node loads .env without echoing credentials.
node --env-file=.env --test --test-concurrency=1 .\e2e\payflow.test.mjs
```

Unit tests are separate from `*IT` integration tests. `integrationTest` runs the PostgreSQL integration suite and excludes `*MessagingIT`; `messagingTest` separately runs the Kafka/Redis `*MessagingIT` classes and requires a usable Docker daemon. PostgreSQL integration tests also default to real containers, or can use an explicitly supplied isolated PostgreSQL instance through `PAYFLOW_TEST_DB_URL`, `PAYFLOW_TEST_DB_USER` and `PAYFLOW_TEST_DB_PASSWORD`. Do not silently skip tests when Docker is unavailable; report which suite could not run. To run only the broker/cache suite with Docker available, use `.\gradlew.bat messagingTest` (POSIX: `./gradlew messagingTest`). Frontend `build` includes TypeScript checking. The E2E suite executes real HTTP requests; it is not a mocked browser or service implementation.

[CI](.github/workflows/ci.yml) uses public GitHub-hosted runners and public actions only: wrapper validation, Java/Gradle unit and Testcontainers integration tests, frontend tests/build, Terraform format/schema validation and a full-stack Compose job. The full-stack job runs API acceptance, distributed failure/recovery checks and browser acceptance through the container frontend and gateway. It does not publish images or deploy cloud resources. No cloud credentials or repository secrets are required for CI.

Java quality checks use a deliberately small Checkstyle gate for error-prone constructs (such as string-literal identity comparisons, inconsistent equality overrides and catching Throwable/Error). TypeScript checking is part of the frontend production build.

### Full-stack verification with no local installation

Docker Desktop, WSL, `winget`, administrator elevation and local browser installation are **not required** when GitHub Actions is the verification environment. The existing Git installation is sufficient to publish manually; GitHub CLI is optional.

1. Review the source and ignored files, then manually push to an empty repository under your **personal** GitHub account using the instructions below.
2. Open the repository's **Actions** tab and select **Personal project CI** for that exact commit. Pushes to `main`, pull requests and manual dispatch trigger the workflow.
3. Wait for `backend`, `frontend`, `full-stack` and `terraform` to succeed. A green frontend job alone is not full-stack approval.
4. Inspect the full-stack job summary and acceptance artifacts. A failed, skipped or cancelled required job is not a pass; correct the failure and rerun before declaring the distributed workflow verified.

The hosted Ubuntu runner builds and starts the real seven-service Compose stack, PostgreSQL, Kafka and Redis. It uses freshly generated ephemeral credentials and synthetic data, installs browser-test dependencies only on the runner, and removes its containers and volumes afterwards. It neither uses your local `.env` nor deploys GCP resources.

**Verification timing matters:** an initial commit/push is necessary to run GitHub-hosted checks. That initial push is a verification candidate, not a claim that the distributed tests have already passed. Release readiness requires successful jobs for the latest commit. No hosted run has been performed as part of this local delivery; the author publishes manually.

Fault-injection tests are restricted to an explicitly opted-in, uniquely named `payflow-ci-<run-id>-<attempt>` Compose project. Do not run them against a development or production database. The no-Docker demonstration remains available independently through `start-local.cmd`.

### Verified execution and remaining coverage

| Check | Evidence |
| --- | --- |
| Backend packaging | All seven service `bootJar` artifacts compiled successfully |
| Java quality gate | Checkstyle passed across all eight Java modules |
| Backend unit/PostgreSQL tests | 49 tests passed: 20 unit tests and 29 real-PostgreSQL integration tests using isolated test schemas; schema cleanup verified |
| Kafka/Redis messaging tests | Four tests in the separate Docker-required `messagingTest` suite compiled successfully; runtime execution remains unverified locally and must run in Docker-capable CI |
| Hosted distributed/browser acceptance | The latest supplied screenshot shows backend/frontend/Terraform green and 6 of 7 distributed scenarios passing, including Kafka replay. The remaining immediate post-restart HTTP 503 now has an explicit bounded recovery poll; a new full-stack run and the browser stage remain pending |
| Hosted acceptance harness checks | Sixteen safety/reporting/offset/restart tests passed locally without Docker or new dependencies, including transient and persistent HTTP 503 cases; acceptance JavaScript syntax passed. Package-lock consistency, workflow YAML and all 19 embedded shell-command blocks passed their earlier local checks |
| Gradle wrapper | Windows wrapper `--version` executed successfully; official Gradle distribution SHA-256 pinned and checked |
| Frontend tests/build | Five frontend tests passed, including the two local-demo routing cases; TypeScript/production build succeeded |
| Local-demo outbox control | Five `TransferWorkersTest` cases passed, including pausing and resuming publication; Transfer Checkstyle and the five core `bootJar` tasks passed |
| Docker-free runtime | The Windows launcher started five ready services, PostgreSQL and Vite; all six HTTP acceptance scenarios passed through the frontend proxy, including browser-origin login. Safe stop/restart preserved all 11 synthetic accounts and exact balances without double-funding; four completion events remained unpublished with zero publication attempts. A second launcher refused occupied ports without affecting the first |
| Frontend runtime | Production frontend served HTTP 200 and displayed correctly; actual local screenshots captured at exact Chrome viewports of 1440 × 1000 and 390 × 1050; no horizontal overflow at either width and labelled authentication controls verified |
| Browser payment workflow | Real Chrome exercised customer login, owned-account display, transfer submission, settlement polling, exact USD 975.00 / USD 25.00 balances, sign-out, administrator login and persisted transfer monitoring against real services/PostgreSQL through an isolated test proxy |
| JVM startup | All seven final service executables returned liveness HTTP 200; gateway/notification correctly reported readiness HTTP 503 while Redis/Kafka were unavailable |
| Financial HTTP acceptance | Six real HTTP scenarios passed against five directly addressed services using an isolated PostgreSQL 17 instance |
| Financial SQL invariants after acceptance run | Synthetic `FUND` operations totalled USD 310.00; aggregate account balances remained USD 310.00; minimum balance was USD 0.00 |
| Transfer/ledger state after acceptance run | Four `COMPLETED`, two `FAILED`; four ledger debits and four credits, totalling USD 85.50 on each side |
| Outbox durability during broker absence | Four durable, unpublished completion events remained while Kafka was absent; this verifies persistence, not successful broker delivery |
| Durable forward recovery after process restart | With ledger stopped, a transfer remained `CREDITED` with source USD 8.75 / destination USD 1.25, not `COMPLETED` and without a refund. After stopping the transfer worker and restoring both processes, the same persisted transfer reached `COMPLETED` with unchanged balances |
| Gateway documentation | Swagger UI returned HTTP 200; aggregated account specification contained five public paths, excluded internal paths and used `/` as its server URL |
| Dependency failure behavior | Gateway returned HTTP 503 during Redis outage; gateway and notification liveness returned HTTP 200 while readiness returned HTTP 503 without their required dependencies |
| Delivery templates/helpers | Validation details below |
| Real demo seed/rerun | Seeder ran twice against the actual PostgreSQL-backed services through isolated test routing; both seeded balances remained USD 1,000.00 rather than being funded twice |

The aggregate SQL figures above are the snapshot after the initial six-scenario acceptance run, before the separately exercised restart and browser scenarios. The six HTTP scenarios also passed again against the final executable JARs. Both the direct-service acceptance run and browser test proxy bypassed the gateway and are **not** proof of full Compose, Redis rate-limit, Kafka notification or outbox-delivery behavior. The passing local unit/PostgreSQL result does not include the four Docker-required messaging tests. Subsequent hosted runs exercised real Compose, broker recovery, duplicate delivery and Redis behavior; the latest failed the post-restart availability observation. The corrected full-stack/browser rerun and cloud deployment remain unverified.

Delivery-file checks performed: Terraform `fmt -check -recursive` and `validate` passed with both 1.11.4 and 1.13.5 after provider initialization without cloud credentials; Compose/workflow YAML and Postman JSON parsed; Node/PowerShell/shell helper syntax passed. Both local environment initializers were exercised for secret length and overwrite refusal. The demo seeder first passed stub-HTTP contract checks, then passed an actual service-backed two-run check. Both account balances remained USD 1,000.00. The latter used isolated test routing, not the Redis-backed gateway.

The completed Compose model also passed the official Compose 2.39.4 CLI's `config --quiet` without a Docker daemon or printing resolved secrets. Its frontend build context matches the Dockerfile's root-relative COPY paths. Kafka uses the image-prepared, writable `/var/lib/kafka/data` for its named volume.

## Health, observability and troubleshooting

- All backends expose actuator liveness/readiness; Compose inherits image probes for `/actuator/health/readiness` with a 5-second timeout, 120-second startup period and 12 retries.
- Readiness reflects configured dependencies: DB services check PostgreSQL, gateway checks Redis, notification checks DB/Kafka. Transfer readiness does not require Kafka because outbox persistence permits broker downtime.
- ECS-structured JSON logs and Micrometer Prometheus endpoints are present. A Micrometer/OpenTelemetry tracing bridge dependency exists, but **no OTLP exporter or distributed-trace export pipeline is configured**. No hosted observability account, collector, dashboard or alerting platform is deployed automatically.
- Gateway health: `http://localhost:8080/actuator/health/readiness`. Internal service health/Prometheus endpoints should remain private.
- Use `docker compose ps` and `docker compose logs --tail 100 <service>` locally. Logs can contain operational identifiers; review/redact before sharing. Never dump `docker compose config` or process environments into issues because resolved config contains secrets.
- A pending transfer during dependency failure is not automatically failed. Restore the dependency and allow recovery/backoff to run; inspect reconciliation rather than manually updating money tables.
- Database pools default to five connections per instance, minimum idle one and a five-second acquisition timeout. Account, transfer and ledger SQL sessions use five-second statement and three-second lock timeouts. Size aggregate pools against the database connection budget, including rollout overlap and administrative/migration headroom.
- If startup is slow, inspect memory pressure and dependency health. Limit concurrent builds with `COMPOSE_PARALLEL_LIMIT=2`; increase the `--wait-timeout` rather than removing health checks.
- If a changed `.env` cannot authenticate against old PostgreSQL volumes, the initialized database password has not changed with the environment file. Restore the original credential or perform a deliberate local reset after accepting data loss.

## Security boundaries and limitations

JWT issuance is a **local HS256 issuer**, not a complete OAuth authorization server/OpenID Connect provider. There is no refresh-token rotation, password-reset workflow, MFA or federated identity integration. Access tokens are short-lived. Every service sharing the symmetric JWT key can mint trusted tokens; a real system needs stronger key/issuer separation.

Internal endpoints trust a **shared internal key** and private networking. That is not per-service identity, mTLS or fine-grained workload authorization. Keep backend ports private. Local Redis/Kafka use no authentication and must not be exposed. Do not use real customer data or real credentials.

The browser uses same-origin nginx `/api` routing. nginx removes the browser Origin header when proxying to the private gateway, which avoids treating a dynamically assigned Cloud Run frontend URL as a cross-origin gateway client. nginx does not grant cross-origin browser access, and authentication is explicit bearer-only, not cookies. Direct browser access to the gateway still uses its explicit CORS allowlist. HTTPS upstreams require certificate and hostname verification against the installed CA bundle.

The GCP templates improve deployment shape but deliberately document remaining gaps: single-node non-HA Kafka, basic Redis, incomplete transport encryption, database privilege hardening, state-secret protection and Cloud Run ingress/IAM trade-offs. See [`infra/README.md`](infra/README.md).

Independent local static security review found one medium-severity nginx upstream TLS verification issue. Certificate/hostname verification and the CA bundle were added, and the reviewer confirmed the fix. No unresolved reportable findings remained in that review; this is not a penetration test or security certification.

## Screenshots

### Desktop login — running production frontend

![PayFlow desktop login page captured from the running production frontend at 1440 by 1000 pixels](docs/screenshots/login-desktop.png)

This is an actual captured and inspected browser screenshot, not a mockup. All captures use synthetic data; no passwords or access tokens are shown.

### Mobile login

![PayFlow mobile login page captured from the running production frontend at 390 by 1050 pixels](docs/screenshots/login-mobile.png)

Both screenshots are actual local captures with exact Chrome viewport emulation. Horizontal overflow was checked at both widths, and the authentication controls were verified to have labels. These checks do not constitute a complete accessibility audit.

### Customer accounts and completed transfer

![Real customer dashboard after a USD 25.00 transfer settled](docs/screenshots/customer-transfer.png)

### Administrator transfer monitoring

![Real administrator view of completed and failed synthetic transfers](docs/screenshots/admin-monitoring.png)

The customer and administrator views were captured during actual browser interaction with the running PostgreSQL-backed services. The isolated test routing bypassed Redis and the production gateway, so these screenshots do not establish complete infrastructure verification.

## Publish to a personal GitHub repository manually

No repository has been created or pushed by these files. Before publishing:

1. Review every tracked file and confirm `.env`, state/plans, credentials, build outputs and private artifacts are excluded.
2. Sign into GitHub's website and verify the displayed account is **your personal account**. If you already use GitHub CLI, `gh auth status` is an optional additional check; installing it is not required.
3. Create an empty repository under your personal account using GitHub's website. Choose your desired visibility.
4. Review your local Git author identity and signing configuration; set repository-local personal values if appropriate.
5. Only then manually initialize Git if needed, create a feature branch, stage reviewed files, commit and add the exact personal repository URL as `origin`. Push the branch and open a pull request. Do not blindly execute copied commands against an existing remote.

Avoid including company names, internal project identifiers, corporate package registries, proprietary source or account metadata. The MIT license covers this project's original contributions; dependency licenses still apply.

### Exact commands for a new personal repository (no GitHub CLI required)

Run these **yourself after reviewing the local deliverable**. On GitHub's website, first create an empty personal repository named `payflow-distributed-payment-system`, without an automatically generated README, license or `.gitignore`. Choose Public if you want a public portfolio. No command below creates the remote repository.

The commands assume the local folder has not already been initialized as a Git repository and the destination is empty. Replace all uppercase placeholders. Otherwise inspect the existing branch and remote instead of overwriting them. When Git requests authentication, use your personal identity through the credential manager/browser; never put a token in the repository URL, source files or chat.

```powershell
git init -b initial-implementation
git config user.name "YOUR PERSONAL NAME"
git config user.email "YOUR PERSONAL EMAIL"
git add .
git status --short
git diff --cached --stat
git diff --cached --name-only
# Review the staged files. Confirm .env, credentials and generated outputs are absent.
git commit -m "Implement PayFlow distributed payment platform"
git branch -M main

git remote add origin https://github.com/YOUR_PERSONAL_USERNAME/payflow-distributed-payment-system.git
git remote -v
git push -u origin main
git rev-parse HEAD
git ls-remote origin refs/heads/main
```

The local and remote commit hashes should match. Then open **Actions** in the personal repository and require all jobs for this commit to pass before describing the complete Docker/Kafka/Redis workflow as verified. This is how Docker-required acceptance can run without installing Docker locally. Do not force-push. No Git initialization, commit, repository creation, push, or cloud deployment was performed as part of this delivery.

## Future enhancements

- Replace shared symmetric JWT/internal keys with an external OIDC issuer, asymmetric verification and per-service workload identity; add MFA and token revocation.
- Introduce independently operated, replicated messaging and authenticated/encrypted transport; exercise disaster recovery and broker rebalancing.
- Extend the ledger to cover funding, reversals, holds, fees and clearing accounts, with formally specified reconciliation windows.
- Add real provider delivery adapters with a notification delivery outbox, provider-level idempotency and an administrator-controlled DLT replay workflow.
- Add distributed tracing export, consumer-lag alerting, measured SLOs and load/chaos testing before setting throughput or availability targets.
- Add browser-level acceptance coverage for every dashboard flow and a complete accessibility audit.

## Repository map

```text
common/                    Shared backend support
*-service/                 Seven Spring Boot modules and service Dockerfiles
frontend/                  React/TypeScript dashboard + nginx image
e2e/                       HTTP, isolated Compose recovery and browser acceptance
scripts/                   Local secret initialization, DB creation, API demo seed
postman/                   Public API collection and empty-secret environment
infra/                     Personal GCP reference Terraform modules
.github/workflows/         Public GitHub Actions CI
compose.yaml               Complete private-by-default local stack
```

See [CONTRIBUTING.md](CONTRIBUTING.md) and [LICENSE](LICENSE).
