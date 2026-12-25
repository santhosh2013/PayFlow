CREATE TABLE transfers (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL,
    source_account_id UUID NOT NULL,
    destination_account_id UUID NOT NULL,
    amount NUMERIC(17,2) NOT NULL CHECK(amount>0),
    currency CHAR(3) NOT NULL DEFAULT 'USD' CHECK(currency='USD'),
    status VARCHAR(20) NOT NULL CHECK(status IN ('PENDING','DEBITED','CREDITED','COMPENSATING','COMPLETED','FAILED')),
    last_error VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK(source_account_id<>destination_account_id)
);
CREATE INDEX transfers_customer ON transfers(customer_id,created_at DESC);
CREATE INDEX transfers_monitor ON transfers(created_at DESC,id);
CREATE TABLE idempotency_records (
    customer_id UUID NOT NULL,
    request_key VARCHAR(128) NOT NULL,
    fingerprint VARCHAR(200) NOT NULL,
    transfer_id UUID NOT NULL REFERENCES transfers(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(customer_id,request_key)
);
CREATE TABLE saga_states (
    transfer_id UUID PRIMARY KEY REFERENCES transfers(id),
    state VARCHAR(20) NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX saga_pending ON saga_states(next_attempt_at) WHERE state NOT IN ('COMPLETED','FAILED');
CREATE TABLE transfer_history (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES transfers(id),
    state VARCHAR(20) NOT NULL,
    detail VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX history_transfer ON transfer_history(transfer_id,created_at);
CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL UNIQUE REFERENCES transfers(id),
    event_key VARCHAR(36) NOT NULL,
    payload JSONB NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX outbox_pending ON outbox_events(next_attempt_at,created_at) WHERE published_at IS NULL;
