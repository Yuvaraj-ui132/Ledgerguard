package com.ledgerguard.reconciliation;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "ledgerguard.reconciliation")
class ReconciliationProperties {

    private long searchWindowHours = 72;
    private long fuzzyWindowHours = 48;
    private long feeToleranceBps = 200;
    private long feeBufferPaise = 200;
    private List<String> allowedProviders = new ArrayList<>(List.of(
            "RAZORPAY",
            "RAZORPAY_SETTLEMENT",
            "STRIPE",
            "STRIPE_US",
            "PAYU",
            "CASHFREE",
            "CASHFREE_SETTLEMENT",
            "PHONEPE",
            "BANK_NEFT",
            "HDFC_NODAL",
            "HDFC_BANK_STATEMENT",
            "HDFC_CMS",
            "INTERNAL"
    ));
}
