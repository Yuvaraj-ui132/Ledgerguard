package com.ledgerguard.outbox;

enum OutboxStatus {
    PENDING,
    PUBLISHED,
    DEAD_LETTER
}
