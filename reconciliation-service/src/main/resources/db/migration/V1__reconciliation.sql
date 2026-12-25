CREATE TABLE reconciliation_records (
    id UUID PRIMARY KEY,
    status VARCHAR(20) NOT NULL CHECK(status IN ('RUNNING','CLEAN','FINDINGS','PARTIAL','FAILED')),
    examined INTEGER NOT NULL DEFAULT 0,
    findings JSONB NOT NULL DEFAULT '[]'::jsonb,
    failure VARCHAR(200),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    finished_at TIMESTAMPTZ
);
CREATE INDEX reconciliation_history ON reconciliation_records(created_at DESC,id);
