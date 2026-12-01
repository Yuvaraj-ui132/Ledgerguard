# LedgerGuard

Double-entry payment ledger, settlement reconciliation engine, and guardrailed AI triage system built as a **Spring Modulith** modular monolith on Java 21, Spring Boot, and PostgreSQL 16.

## Architecture Modules (`com.ledgerguard`)

- `ingestion` — Idempotent payment API & raw event intake
- `ledger` — Accounts, immutable journal entries, postings, and balance updates
- `reconciliation` — Settlement batch upload & 3-pass matching engine
- `triage` — Guardrailed AI break classification & PII redaction
- `approval` — Maker-Checker workflow & RBAC
- `outbox` — Transactional outbox & reliable event relay
- `shared` — RFC 7807 `ProblemDetail` exception handler, security config, and audit helpers

## Prerequisites

- **Java 21 (LTS)**
- **Maven 3.9+** (or Maven Wrapper if configured)
- **Docker** (for PostgreSQL 16 and Testcontainers integration tests)

## Local Setup & Run

1. **Create your local environment file:**
   ```bash
   cp .env.example .env
   ```

2. **Start PostgreSQL 16:**
   ```bash
   docker compose up -d
   ```

3. **Run verification tests (Spring Modulith + Testcontainers PostgreSQL):**
   ```bash
   mvn test
   ```

4. **Run the application:**
   ```bash
   mvn spring-boot:run
   ```

5. **Inspect API & Health Endpoints:**
   - Health check: `http://localhost:8080/actuator/health`
   - Swagger UI: `http://localhost:8080/swagger-ui.html`
