CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL,
    account_number VARCHAR(34) NOT NULL UNIQUE,
    name VARCHAR(80) NOT NULL,
    currency CHAR(3) NOT NULL DEFAULT 'USD' CHECK (currency='USD'),
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','BLOCKED')),
    available_balance NUMERIC(17,2) NOT NULL DEFAULT 0 CHECK (available_balance>=0),
    ledger_balance NUMERIC(17,2) NOT NULL DEFAULT 0 CHECK (ledger_balance>=0),
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CHECK (available_balance=ledger_balance)
);
CREATE INDEX accounts_owner ON accounts(owner_id,created_at,id);
CREATE TABLE account_operations (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL,
    account_id UUID NOT NULL REFERENCES accounts(id),
    kind VARCHAR(10) NOT NULL CHECK (kind IN ('DEBIT','CREDIT','REFUND','FUND')),
    amount NUMERIC(17,2) NOT NULL CHECK (amount>0),
    balance_after NUMERIC(17,2) NOT NULL CHECK (balance_after>=0),
    initiator_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE(transfer_id,kind)
);
CREATE INDEX operations_history ON account_operations(account_id,created_at DESC,id);
CREATE FUNCTION immutable_operations() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN RAISE EXCEPTION 'Financial operation history is immutable'; END $$;
CREATE TRIGGER operations_no_mutation BEFORE UPDATE OR DELETE ON account_operations
FOR EACH ROW EXECUTE FUNCTION immutable_operations();
