package com.ledgerguard.triage;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/triage")
@RequiredArgsConstructor
class TriageController {

    private final TriageFacade triageFacade;

    @PostMapping("/breaks/{breakId}")
    @ResponseStatus(HttpStatus.CREATED)
    BreakTriageProposalView triageBreak(@PathVariable UUID breakId) {
        return triageFacade.triageBreak(breakId);
    }
}
