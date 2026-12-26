# Reservation agent guide

This file is the policy index, not a duplicate architecture document.

## Before changing code

1. Read [README.md](README.md) and [docs/architecture.md](docs/architecture.md).
2. Inspect the owning module's POM, public contracts, tests, and migrations before adding a type or dependency.
3. Reuse Numou Foundation primitives and existing Reservation abstractions. Do not introduce duplicate clocks, money, tenant context, event envelopes, transaction abstractions, or shared value objects.
4. Keep changes inside the module that owns the responsibility; update the module map and relevant docs when boundaries change.

## Non-negotiable boundaries

- Domain remains framework-, persistence-, and transport-neutral.
- SPI contains ports, not provider implementations.
- Application orchestrates use cases; it does not contain SQL or product-specific policy.
- Adapters own persistence, external clients, and provider-specific behavior.
- Quarkus, Kafka, and PostgreSQL remain optional composition/infrastructure concerns.
- Reservation owns generic booking identity, lifecycle, allocation, and waitlist behavior. Consumer domains own resource master data and domain-specific policies.
- Never make a cross-service workflow appear atomic through a local database transaction.

## Correctness requirements

- Include tenant predicates in every tenant-owned read, lock, update, and delete.
- Treat availability checks as advisory; allocation must be revalidated against the authoritative locked ledger inside the transaction.
- Reservation, ledger, idempotency result, and outbox intent must commit or roll back together.
- Idempotency must be arbitrated by a database uniqueness constraint and compare a canonical request fingerprint; never use check-then-save as the correctness mechanism.
- Publish external events only after commit. Consumers must tolerate at-least-once delivery and deduplicate by stable event identity.
- Do not claim production readiness without PostgreSQL integration evidence for contention, replay, tenant isolation, rollback, and migrations.

## Change discipline

- Prefer small cohesive modules and focused files over god classes.
- Avoid compatibility aliases unless a real consumer requires them; document a removal path.
- Add or update tests with every behavior change, including failure and concurrency cases where relevant.
- Do not silently change public contracts, persisted snapshot shape, event schemas, or migrations. Make compatibility explicit.
- Never commit credentials, tenant data, personal data, generated build output, or local environment files.

## Verification

Run the narrowest relevant tests first, then the affected Maven reactor/module tests and PostgreSQL integration suite from the Numou workspace. Record commands and outcomes in the PR. If a required environment is unavailable, state that clearly; do not imply tests passed.
