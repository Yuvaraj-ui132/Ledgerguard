package com.ledgerguard.ingestion;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Profile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DevDemoControllerTest {

    @Test
    void delegatesToDemoDataSeederServiceAndReturns200WhenNonProd() throws Exception {
        Profile profile = DevDemoController.class.getAnnotation(Profile.class);
        assertThat(profile).isNotNull();
        assertThat(List.of(profile.value())).containsExactlyInAnyOrder("local", "dev", "test");

        DemoDataSeederService seederService = mock(DemoDataSeederService.class);
        UUID clearingId = UUID.randomUUID();
        DemoSeedResponse seedResponse = new DemoSeedResponse(
                false,
                Map.of("DEMO_SETTLEMENT_CLEARING", clearingId),
                List.of("RZP_TXN_901", "RZP_TXN_902", "RZP_TXN_903"),
                "external_reference,settled_amount_paise,reported_fee_paise,currency,settled_at,raw_narration\n"
        );
        when(seederService.seedDemoData()).thenReturn(seedResponse);

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new DevDemoController(seederService)).build();

        mockMvc.perform(post("/api/v1/dev/seed-demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alreadySeeded").value(false))
                .andExpect(jsonPath("$.accounts.DEMO_SETTLEMENT_CLEARING").value(clearingId.toString()))
                .andExpect(jsonPath("$.seededPaymentRefs[0]").value("RZP_TXN_901"))
                .andExpect(jsonPath("$.seededPaymentRefs.length()").value(3))
                .andExpect(jsonPath("$.sampleRazorpayCsv").isString());

        verify(seederService).seedDemoData();
    }
}
