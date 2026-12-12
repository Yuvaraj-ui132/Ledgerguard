## Summary
<!-- Briefly describe what changed and why. Link any related issue or ADR if applicable. -->

## Type of Change
- [ ] Feature (`feat`)
- [ ] Bug fix (`fix`)
- [ ] Security hardening (`security`)
- [ ] Tests (`test`)
- [ ] Documentation (`docs`)
- [ ] Build / CI / Deployment (`build` / `ci`)

## Verification Checklist
- [ ] `mvn test "-Dtest=*Test,*Tests" -B` passes locally with 0 failures and 0 errors (including `ModularityTests`)
- [ ] `node --check src/main/resources/static/js/console.js` passes cleanly (if UI/JS touched)
- [ ] `mvn test -B` Testcontainers integration suites (`*IT`) pass locally (required when touching DB migrations, JPA, Kafka outbox, Spring AI/RAG, or RBAC)
- [ ] No hardcoded secrets, API keys, private keys, or default wildcard CORS/dev tokens added to `prod`/`cloud` configs
- [ ] Errors return RFC 9457 `ProblemDetail` payloads with `correlationId` via `GlobalExceptionHandler`
- [ ] Monetary values remain integer `BIGINT` / `long` paise with zero-sum double-entry invariants preserved
