package com.ledgerguard.triage;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PiiRedactorBoundaryTest {

    private final PiiRedactor redactor = new PiiRedactor();

    @Test
    void redactsUpiHandlesEmailsCaseInsensitivePansAndAmexCardsWithoutCorruptingSystemLabels() {
        String raw = "Settlement PAY-1002 | UPI: alice@okaxis & merchant.pay@ybl & user_1@icici "
                + "| Email: ops.contact@merchant.co.in | PAN_UPPER: ABCDE1234F | PAN_LOWER: abcde1234f "
                + "| AMEX1: 3712-345678-90123 | AMEX2: 3412 345678 90123 | AMEX3: 371234567890123 "
                + "| VISA: 4111-2222-3333-4444 | Provider: RAZORPAY_SETTLEMENT HDFC_NODAL MDR+GST";

        String sanitized = redactor.redact(raw);

        assertThat(sanitized)
                .doesNotContain("alice@okaxis")
                .doesNotContain("merchant.pay@ybl")
                .doesNotContain("user_1@icici")
                .doesNotContain("ops.contact@merchant.co.in")
                .doesNotContain("ABCDE1234F")
                .doesNotContain("abcde1234f")
                .doesNotContain("3712-345678-90123")
                .doesNotContain("3412 345678 90123")
                .doesNotContain("371234567890123")
                .doesNotContain("4111-2222-3333-4444")
                .contains("[REDACTED_UPI]")
                .contains("[REDACTED_EMAIL]")
                .contains("[REDACTED_PAN]")
                .contains("[REDACTED_CARD]")
                .contains("[REDACTED_NUMBER]")
                .contains("RAZORPAY_SETTLEMENT")
                .contains("HDFC_NODAL")
                .contains("MDR+GST");
    }

    @Test
    void preservesNonEmailAtTextThatIsNotUpiOrEmail() {
        String systemTag = "BATCH@100 / STEP@2";
        assertThat(redactor.redact(systemTag)).isEqualTo(systemTag);
    }

    @Test
    void redactsTrailingPunctuationUpiHyphenDelimitedUpiAnd17To19DigitAccountNumbers() {
        String raw = "paid to ravi@okaxis. Ref UPI-ravi@okaxis-REF12 Account 1234567890123456789";

        String sanitized = redactor.redact(raw);

        assertThat(sanitized)
                .doesNotContain("ravi@okaxis")
                .doesNotContain("1234567890123456789")
                .contains("paid to [REDACTED_UPI].")
                .contains("[REDACTED_UPI]-REF12")
                .contains("Account [REDACTED_NUMBER]");
    }
}
