package com.ledgerguard.triage;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

interface BreakTriageProposalRepository extends JpaRepository<BreakTriageProposalEntity, UUID> {
}
