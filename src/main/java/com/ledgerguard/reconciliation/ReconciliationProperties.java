package com.ledgerguard.reconciliation;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "ledgerguard.reconciliation")
class ReconciliationProperties {

    private long searchWindowHours = 72;
    private long fuzzyWindowHours = 48;
    private long feeToleranceBps = 300;
    private long feeBufferPaise = 500;
}
