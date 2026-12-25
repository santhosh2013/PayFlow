CREATE TABLE notifications (
    id UUID PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    transfer_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    status VARCHAR(20) NOT NULL CHECK(status IN ('PENDING','DELIVERED','FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    message VARCHAR(200) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    delivered_at TIMESTAMPTZ
);
CREATE INDEX notifications_customer ON notifications(customer_id,created_at DESC,id);
CREATE TABLE notification_dead_letters (
    id UUID PRIMARY KEY,
    topic VARCHAR(200) NOT NULL,
    partition_id INTEGER NOT NULL,
    offset_id BIGINT NOT NULL,
    status VARCHAR(30) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(topic,partition_id,offset_id)
);
