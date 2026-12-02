package com.ledgerguard.outbox;

interface OutboxTransport {

    void publish(OutboxEventEnvelope envelope);
}
