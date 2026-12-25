# Full-stack acceptance

## No local installation required

The personal GitHub Actions workflow runs the complete stack on a hosted Ubuntu runner after your manual push. It installs Docker-dependent/browser test prerequisites there, not on your computer. An initial push is necessary to obtain the first hosted result; no local static check substitutes for a successful hosted run.

The workflow executes these suites sequentially:

| Suite | Coverage |
| --- | --- |
| `harness.test.mjs` | Sixteen dependency-free checks for CI opt-in, project isolation, destination/SQL guards, bounded polling, safe reporting, single-container restart, Kafka offsets and strict post-restart HTTP recovery |
| `payflow.test.mjs` | Six public HTTP scenarios against the gateway |
| `compose.test.mjs` | Seven real infrastructure scenarios: balanced ledger plus notification; consumer outage recovery; Kafka replay deduplication; broker outage/outbox recovery; ledger outage and transfer-process restart; Redis limits/expiry/outage recovery; retry topics and DLT persistence |
| `browser.spec.mjs` | Two Chromium scenarios covering customer payments/history and administrator monitoring/reconciliation through the container frontend |

`compose.test.mjs` deliberately stops services and clears disposable Redis rate buckets. It requires `CI=true`, `PAYFLOW_COMPOSE_ACCEPTANCE=true`, a `payflow-ci-<numeric-run-id>-<numeric-attempt>` project, Linux, and an absolute `PAYFLOW_DOCKER_PATH`. It validates container labels and the repository's Compose paths before fault injection, restores services, and performs financial SQL inspection in read-only transactions. Never opt an ordinary development or production stack into these tests.

Fault recovery starts the exact validated container ID rather than allowing Compose to start its dependencies. The ledger-recovery scenario explicitly confirms that Ledger remains stopped after Transfer restarts. Kafka replay waits only for the partition advanced by the replay; empty partitions need no committed offset. Nonempty partitions still require acknowledgement, and failure diagnostics include expected/observed offsets without payloads or credentials.

Only the public transfer-status observation immediately after a deliberate Transfer restart retries HTTP 503. Container health does not guarantee that the gateway route is already usable. This opt-in keeps the existing 180-second deadline and requires an actual successful response with the expected persisted state. Persistent unavailability, other HTTP errors, FAILED, and premature COMPLETED still fail; payment submissions are never retried by this mechanism.

The hosted runner generates `.env`, runs `npm ci` in this directory, installs Chromium, and starts the complete Compose stack. It then uses:

```sh
node --test e2e/harness.test.mjs
node --env-file=.env --test --test-concurrency=1 e2e/payflow.test.mjs
node --env-file=.env --test --test-concurrency=1 e2e/compose.test.mjs
# From the e2e directory:
node --env-file=../.env node_modules/@playwright/test/cli.js test --config=playwright.config.mjs
```

Only `browser-summary.json` and explicitly masked failure screenshots are uploaded. Raw Playwright diagnostics, DOM error-context files, traces, storage state and HTML reports are not uploaded. Browser tests use fresh synthetic fixtures, not actual customer credentials. A green run requires all checks to pass. The latest supplied hosted run passed six distributed scenarios, including Kafka replay, and failed on HTTP 503 immediately after Transfer restart. The updated restart poll and browser stage require a new hosted run.

## Existing HTTP suite

These tests require a running Compose stack and the administrator credentials used during its first startup. They create uniquely named synthetic users and durable financial records; run only against a disposable local/test environment.

```powershell
$env:ADMIN_EMAIL = "<your local bootstrap email>"
$env:ADMIN_PASSWORD = "<your local bootstrap password>"
$env:PAYFLOW_BASE_URL = "http://localhost:8080"
node --test --test-concurrency=1 e2e\payflow.test.mjs
```

The suite asserts authentication and authorization, exact settled balances, duplicate and conflicting idempotency keys, same payload with a new key, concurrent withdrawals, concurrent idempotency requests, input validation, and administrator reporting. Polling is bounded; an unresolved saga fails the test rather than being treated as success.

These HTTP tests alone do not prove broker redelivery or outbox recovery; the Compose suite supplies those checks. Ambiguous downstream outcomes and compensation are also covered by backend failure-path tests. Do not substitute a skipped Testcontainers run for evidence that the full stack works.

For infrastructure-constrained development, `PAYFLOW_E2E_SERVICE_URLS` can explicitly supply a JSON object with `auth`, `account`, `transfer`, and `reconciliation` base URLs. This runs the financial HTTP workflow directly against real services and PostgreSQL, but **does not validate the gateway, Redis, or Kafka**. The normal Compose/CI mode leaves this variable unset.
