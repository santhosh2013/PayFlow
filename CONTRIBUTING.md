# Contributing

PayFlow is a personal educational project. Use synthetic data and personal accounts only. Do not add employer profiles, private dependencies, corporate registries, internal URLs or organization-specific integrations.

## Development workflow

1. Open an issue describing one scoped change, including the observable behavior and risk.
2. Create a feature branch; never work directly on the main branch.
3. Follow existing Java 21, Spring Boot and TypeScript patterns. Keep money arithmetic exact and validate all external input.
4. Add regression tests for failures, authorization/ownership, concurrency, retry and idempotency where applicable. Do not mock the component under test merely to make a test pass.
5. Run the relevant available tests. Require full verification before approval, either with local Docker or through the hosted CI workflow:

```powershell
.\gradlew.bat checkstyleMain test integrationTest messagingTest bootJar
Push-Location .\frontend
npm ci
npm test
npm run build
Pop-Location
docker compose up --build --detach --wait --wait-timeout 600
node --env-file=.env --test --test-concurrency=1 .\e2e\payflow.test.mjs
```

Integration and acceptance tests normally need Docker. PostgreSQL integration tests can alternatively use explicitly supplied isolated database settings; Kafka/Redis `*MessagingIT` tests belong to the separate Docker-required `messagingTest` task. Report missing infrastructure honestly; a skipped test is not a passing test. Never omit `messagingTest` when claiming complete backend verification. Terraform changes additionally need `terraform fmt -check -recursive`, `terraform init -backend=false`, and `terraform validate` from `infra`. Do not apply cloud changes as part of code review.

If local installation or elevation is unavailable, use the personal GitHub-hosted workflow instead. Push your feature branch and open a pull request; its Ubuntu runner supplies Docker and installs browser dependencies there, not on your machine. The full-stack job exercises actual broker/consumer outages, duplicate events, Redis behavior, saga recovery and the container-served dashboard. Keep the change awaiting verification until every required job passes for its latest commit. No cloud credentials or repository secrets are needed.

Fault-injection acceptance is restricted to a disposable CI Compose project. Do not set its CI opt-in flags merely to run it against your ordinary development stack: the tests deliberately stop services and alter ephemeral rate-limit state.

## Review checklist

- Explain the problem, chosen behavior, alternatives and evidence.
- Preserve account ownership checks, immutable financial history and balanced ledger invariants.
- Retry ambiguous operations using the same identity; never compensate a completed credit blindly.
- Cover crash/retry boundaries, duplicates, insufficient funds and cross-customer access.
- Update API examples and docs when contracts change.
- Never commit `.env`, real credentials, tokens, database dumps, Terraform state/plans or screenshots containing sensitive data.
- Check dependency licenses and use public upstream dependencies.
- Keep CI generic and credential-free unless a separately reviewed optional personal deployment requires otherwise.

## Security reports

Do not publish secrets or exploit details with customer information. Use the repository's private vulnerability-reporting channel if its owner enables one; otherwise contact the maintainer privately through their published GitHub contact method. No external contact address or security service is assumed.

By contributing, you agree that your original contribution is licensed under this repository's MIT license.
