package com.ledgerguard.ingestion;

import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Local-development endpoint for idempotently seeding demo accounts, payments, and CSV data.
 * Disabled completely when the {@code prod} Spring profile is active.
 */
@RestController
@RequestMapping("/api/v1/dev")
@Profile("!prod")
@RequiredArgsConstructor
class DevDemoController {

    private final DemoDataSeederService demoDataSeederService;

    @PostMapping("/seed-demo")
    ResponseEntity<DemoSeedResponse> seedDemoData() {
        return ResponseEntity.ok(demoDataSeederService.seedDemoData());
    }
}
