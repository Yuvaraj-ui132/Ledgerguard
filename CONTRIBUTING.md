# Contributing to LedgerGuard

Thank you for your interest in contributing to **LedgerGuard**! Because LedgerGuard is a financial ledger and guardrailed AI system, every pull request must uphold strict module boundaries, monetary invariants, and automated test verification.

---

## Local Development Setup

### Prerequisites
- **Java 21 (LTS)**
- **Maven 3.9+**
- **Node.js 20+** (for validating the zero-build Ops Command Center UI JS)
- **Docker** (optional for fast `*Test`/`*Tests` runs; required for full PostgreSQL 16 `pgvector` + Kafka `*IT` Testcontainers suites)

### Fast Verification Loop (No Docker Required)

```bash
mvn test "-Dtest=*Test,*Tests" -B
node --check src/main/resources/static/js/console.js
```

### Full Integration Suite (Docker + Testcontainers)

```bash
mvn test -B
```

> Note: `pom.xml` configures `maven-surefire-plugin` to execute `*Test.java`, `*Tests.java`, and `*IT.java` during `mvn test` (`mvn verify` also runs cleanly).

---

## Spring Modulith Boundaries

LedgerGuard is structured as 8 strictly encapsulated Spring Modulith modules under `com.ledgerguard`:
`shared` (OPEN) · `ledger` · `ingestion` · `outbox` · `reconciliation` · `triage` · `approval` · `audit`

- Keep JPA `@Entity` classes, Spring Data repositories, and controllers **package-private** inside their module.
- Expose cross-module contracts exclusively via public `*Facade` / SPI interfaces and immutable DTO records (`*View`, `*Command`, `*Result`).
- Never introduce cyclic dependencies between modules. Verify architecture rules on every change via `ModularityTests`.

---

## Financial & Security Invariants Checklist

Before submitting code, verify your changes preserve every core invariant:

1. **Integer Paise Only (`BIGINT`):** Never use `double`, `float`, or imprecise floating-point math for money; store and compute strictly in `long` integer paise (`1 INR = 100 paise`).
2. **Idempotency & Canonical Locking:** Mutating ingestion APIs must enforce `Idempotency-Key` SHA-256 payload validation (`201` replay on match, `409 Conflict` on drift) and acquire multi-account row locks in ascending UUID order.
3. **Immutable History & Four-Eyes Governance:** Never `UPDATE` or `DELETE` posted `journal_entries` or `audit_chain_events`. Checker approvals must enforce distinct normalized Maker/Checker identities (`422` on self-approval).
4. **RFC 9457 `ProblemDetail` & Correlation IDs:** Surface errors cleanly through `GlobalExceptionHandler` so responses carry `status`, `title`, `detail`, `timestamp`, and `correlationId` (`X-Correlation-Id`), without leaking stack traces or secrets.
5. **Fail-Closed Security & Input Validation:** Never commit real secrets/tokens or broaden default CORS/dev auth into `prod`/`cloud` profiles; validate batch sizes, multipart caps, and CSV/narration inputs defensively.

---

## Commit & Pull Request Guidelines

- Use [Conventional Commits](https://www.conventionalcommits.org/):
  - `feat(<scope>): ...` · `fix(<scope>): ...` · `security(<scope>): ...` · `test(<scope>): ...` · `docs(<scope>): ...` · `build(<scope>): ...` · `ci(<scope>): ...`
- Keep commits small, focused, and green on tests.
- Fill out all checklist items in [`.github/PULL_REQUEST_TEMPLATE.md`](.github/PULL_REQUEST_TEMPLATE.md) when opening a PR.
