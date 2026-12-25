CREATE TABLE ledger_postings (
    transfer_id UUID PRIMARY KEY,
    source_account_id UUID NOT NULL,
    destination_account_id UUID NOT NULL,
    amount NUMERIC(17,2) NOT NULL CHECK(amount>0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK(source_account_id<>destination_account_id)
);
CREATE TABLE ledger_entries (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES ledger_postings(transfer_id),
    account_id UUID NOT NULL,
    direction VARCHAR(6) NOT NULL CHECK(direction IN ('DEBIT','CREDIT')),
    amount NUMERIC(17,2) NOT NULL CHECK(amount>0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(transfer_id,direction)
);
CREATE INDEX ledger_account_history ON ledger_entries(account_id,created_at);
CREATE FUNCTION reject_ledger_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Financial ledger is immutable'; END $$;
CREATE TRIGGER entries_immutable BEFORE UPDATE OR DELETE ON ledger_entries
FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER postings_immutable BEFORE UPDATE OR DELETE ON ledger_postings
FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();
CREATE FUNCTION require_balanced_posting() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE posting_id UUID; valid_count INTEGER;
BEGIN
    posting_id := NEW.transfer_id;
    SELECT count(*) INTO valid_count FROM ledger_entries e JOIN ledger_postings p USING(transfer_id)
    WHERE e.transfer_id=posting_id AND e.amount=p.amount AND
      ((e.direction='DEBIT' AND e.account_id=p.source_account_id) OR
       (e.direction='CREDIT' AND e.account_id=p.destination_account_id));
    IF valid_count<>2 THEN RAISE EXCEPTION 'Posting requires two matching balanced entries'; END IF;
    RETURN NULL;
END $$;
CREATE CONSTRAINT TRIGGER posting_balanced AFTER INSERT ON ledger_postings
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_balanced_posting();
CREATE CONSTRAINT TRIGGER entries_balanced AFTER INSERT ON ledger_entries
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_balanced_posting();
