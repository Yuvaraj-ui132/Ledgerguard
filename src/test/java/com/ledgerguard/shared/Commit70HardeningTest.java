package com.ledgerguard.shared;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class Commit70HardeningTest {

    @Test
    @SuppressWarnings("unchecked")
    void dockerComposeWiresDevAuthFlagDefaultFalseAndCiIncludesTrivyScan() throws Exception {
        Yaml yaml = new Yaml();

        Map<String, Object> compose = yaml.load(Files.readString(Path.of("docker-compose.yml")));
        Map<String, Object> services = (Map<String, Object>) compose.get("services");
        Map<String, Object> app = (Map<String, Object>) services.get("app");
        Map<String, Object> env = (Map<String, Object>) app.get("environment");

        assertThat(env).containsEntry("LEDGERGUARD_DEV_AUTH_ENABLED", "${LEDGERGUARD_DEV_AUTH_ENABLED:-false}");

        String ciYaml = Files.readString(Path.of(".github/workflows/ci.yml"));
        assertThat(ciYaml)
                .contains("aquasecurity/trivy-action@57a97c7e7821a5776cebc9bb87c984fa69cba8f1")
                .containsPattern("aquasecurity/trivy-action@[0-9a-f]{40}")
                .contains("severity: 'HIGH,CRITICAL'")
                .contains("exit-code: '1'");
    }

    @Test
    void envExampleDefinesDistinctAuditHmacSecretAndDevAuthDisabled() throws Exception {
        String envExample = Files.readString(Path.of(".env.example"));
        assertThat(envExample)
                .contains("AUDIT_HMAC_SECRET=")
                .contains("LEDGERGUARD_DEV_AUTH_ENABLED=false");
    }
}
