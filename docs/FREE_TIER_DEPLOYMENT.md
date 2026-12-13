# LedgerGuard Zero-Cost Cloud Deployment Guide (`$0/month`)

This guide walks through deploying **LedgerGuard** end-to-end on 100% free-tier managed infrastructure using **[Render](https://render.com/)**, **[Neon PostgreSQL (`pgvector`)](https://neon.tech/)**, and **[Upstash Serverless Kafka](https://upstash.com/)**.

---

## Architecture Overview (`$0/month`)

| Component | Managed Free-Tier Service | Key Configuration |
| :--- | :--- | :--- |
| **Application Runtime** | Render Free Web Service (`render.yaml`, Docker) | Multi-stage `Dockerfile` (`eclipse-temurin:21-jre-jammy`, non-root user `ledgerguard`), `/actuator/health` |
| **Ledger + RAG Database** | Neon PostgreSQL 16 (Free Tier) | `pgvector` HNSW cosine index (`V9` migration) + HikariCP `maximum-pool-size: 5` (`application-cloud.yml` / `application-prod.yml`) |
| **Event Outbox Broker** | Upstash Serverless Kafka (Free Tier) | `SASL_SSL` + `SCRAM-SHA-256` via standard Spring Boot Kafka env vars (optional `InMemoryOutboxTransport` fallback) |
| **Break Triage Copilot** | Deterministic Offline Engine + Optional Gemini/OpenAI | Deterministic guardrails + PII redaction operate cleanly without any paid LLM key |

---

## 1. Provision Neon PostgreSQL (Free Tier + `pgvector`)

1. Create a free Neon project (**PostgreSQL 16**) and database named `ledgerguard`.
2. Open the **Neon SQL Editor** and ensure the `pgvector` extension is enabled (Flyway `V9__init_pgvector_break_memory.sql` also runs this idempotently):
   ```sql
   CREATE EXTENSION IF NOT EXISTS vector;
   ```
3. Copy your Neon connection details cleanly in JDBC format (keep `sslmode=require`):
   - `SPRING_DATASOURCE_URL`: `jdbc:postgresql://<your-neon-endpoint>.aws.neon.tech/ledgerguard?sslmode=require`
   - `SPRING_DATASOURCE_USERNAME`: `<neon-role>`
   - `SPRING_DATASOURCE_PASSWORD`: `<neon-password>`

> **Free-Tier Connection Safety:** `src/main/resources/application-prod.yml` automatically sets HikariCP `maximum-pool-size: 5`, `minimum-idle: 1`, `idle-timeout: 300000`, `max-lifetime: 600000`, and `keepalive-time: 120000` so LedgerGuard respects Neon free-tier connection limits and recycles idle SSL sockets gracefully.

---

## 2. Configure Upstash Serverless Kafka (Optional, Free Tier)

If you want live cross-partition event relay (`KafkaOutboxTransport`) instead of the built-in `InMemoryOutboxTransport`:

1. Create a free Upstash Kafka cluster and topic named **`ledgerguard.domain.events`**.
2. Set the following Render environment variables from your Upstash credentials:
   - `LEDGERGUARD_OUTBOX_KAFKA_ENABLED`: `true`
   - `SPRING_KAFKA_BOOTSTRAP_SERVERS`: `<your-upstash-endpoint>:9092`
   - `SPRING_KAFKA_PROPERTIES_SECURITY_PROTOCOL`: `SASL_SSL`
   - `SPRING_KAFKA_PROPERTIES_SASL_MECHANISM`: `SCRAM-SHA-256`
   - `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG`:
     ```text
     org.apache.kafka.common.security.scram.ScramLoginModule required username="<upstash-user>" password="<upstash-password>";
     ```

If left disabled (`LEDGERGUARD_OUTBOX_KAFKA_ENABLED=false`), LedgerGuard's transactional `outbox_events` relay runs cleanly using `InMemoryOutboxTransport` with zero Kafka connection errors.

---

## 3. Deploy to Render via `render.yaml` Blueprint (or Koyeb Free Nano)

1. Push your fork/repo to GitHub and in **Render Dashboard -> Blueprints -> New Blueprint Instance**, connect the repository.
2. Render automatically reads `render.yaml`:
   - `runtime: docker` (`./Dockerfile`)
   - `plan: free`
   - `healthCheckPath: /actuator/health`
   - `SPRING_PROFILES_ACTIVE=cloud`
   - `AUDIT_HMAC_SECRET` (`generateValue: true`)
3. Fill in the `sync: false` secrets (`SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `JWT_SECRET` — must be >= 32 bytes and distinct from `AUDIT_HMAC_SECRET` — and optional `CORS_ALLOWED_ORIGINS` / `GEMINI_API_KEY`).
4. **Render Free Cold-Start Note:** Render free web services spin down after inactivity; expect a **30–50 second cold-start** while JVM + Flyway + Spring Modulith initialize on the first request (`Dockerfile` includes `HEALTHCHECK --start-period=45s` and passes `-Dserver.port=${PORT:-8080}`).

### Alternative: Koyeb Free Nano (`0.1 vCPU / 512MB`)
If deploying on **Koyeb**:
- Select **Docker** buildpack (`Dockerfile`), HTTP port `8080`, health check `/actuator/health`, and set the exact same environment variables from `.env.example` / `render.yaml`.
- Notice `Dockerfile` pins explicit `512 MB`-friendly JVM heap/metaspace limits (`-XX:+UseContainerSupport -Xmx320m -Xms128m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m`).

---

## 4. Production Security (`cloud` / `prod`) & Offline Recruiter Demo JWTs

When `SPRING_PROFILES_ACTIVE=cloud` (or `prod`) is active:
- **Dev endpoints are disabled:** `DevAuthController` (`POST /api/v1/dev/token`) and `DevDemoController` (`POST /api/v1/dev/seed-demo`) are annotated with `@Profile({"local", "dev", "test"})` and `ledgerguard.security.dev-auth-enabled=true` opt-in (`application-cloud.yml` explicitly sets `dev-auth-enabled: false`), and `SecurityConfig` leaves `/api/v1/dev/**` unpermitted—meaning unauthenticated token minting is completely disabled outside local/dev/test opt-in environments.
- **Fail-Closed Distinct Secrets Enforced:** `application-cloud.yml` and `application-prod.yml` require both `JWT_SECRET` (at least 32 bytes for HS256) and a distinct `AUDIT_HMAC_SECRET` (at least 32 bytes for keyed audit-chain HMAC-SHA256). Startup fails closed with `IllegalStateException` if either secret is missing, placeholder, `< 32` bytes, or identical to the other.
- **Database Role Hardening Note:** For production PostgreSQL deployments, use a dedicated non-owner runtime role (without DDL/trigger-disable privileges) separate from the migration/schema owner so `BEFORE UPDATE OR DELETE OR TRUNCATE` triggers on `journal_entries`, `journal_postings`, and `audit_chain_events` cannot be disabled at runtime (note: this prevents trigger bypass, not direct `INSERT`/`UPDATE` abuse by roles holding the app's table grants).

### Minting a Scoped Demo JWT Offline for the Ops Command Center UI

To test the live deployed Ops Command Center UI (`https://<your-app>.onrender.com/`) safely as an administrator or auditor, mint a short-lived HS256 JWT offline using your Render `JWT_SECRET`:

```python
import base64, hashlib, hmac, json, time

SECRET = "replace-with-your-render-JWT_SECRET".encode()

def b64u(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()

now = int(time.time())
header = b64u(json.dumps({"alg": "HS256", "typ": "JWT"}, separators=(",", ":")).encode())
payload = b64u(json.dumps({
    "sub": "admin.dave",
    "roles": ["ADMIN"],
    "iss": "ledgerguard",
    "iat": now,
    "exp": now + 3600,
}, separators=(",", ":")).encode())

signing_input = f"{header}.{payload}".encode()
sig = b64u(hmac.new(SECRET, signing_input, hashlib.sha256).digest())
print(f"{header}.{payload}.{sig}")
```

Paste the printed JWT into **Custom JWT -> Paste Bearer JWT (`eyJ...`) -> Apply Token** in the Ops Command Center header to unlock all 4 tabs (`ADMIN` or scoped `OPS_MAKER`, `OPS_CHECKER`, `AUDITOR`, `INGESTION`).
