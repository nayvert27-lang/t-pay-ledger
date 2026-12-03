-- 1) Ledger entries are immutable: no UPDATE, no DELETE, ever.
CREATE FUNCTION forbid_ledger_mutation() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'ledger_entries is append-only (% not allowed)', TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_ledger_entries_immutable
    BEFORE UPDATE OR DELETE ON ledger_entries
    FOR EACH ROW EXECUTE FUNCTION forbid_ledger_mutation();

-- 2) Double-entry invariant enforced by the database itself: at COMMIT time, every transaction's
--    DEBIT total must equal its CREDIT total. A bug in application code cannot persist an unbalanced posting.
CREATE FUNCTION check_double_entry() RETURNS trigger AS $$
DECLARE
    debits  NUMERIC;
    credits NUMERIC;
BEGIN
    SELECT COALESCE(SUM(amount) FILTER (WHERE direction = 'DEBIT'), 0),
           COALESCE(SUM(amount) FILTER (WHERE direction = 'CREDIT'), 0)
      INTO debits, credits
      FROM ledger_entries
     WHERE transaction_id = NEW.transaction_id;

    IF debits <> credits THEN
        RAISE EXCEPTION 'Unbalanced transaction %: debits % <> credits %', NEW.transaction_id, debits, credits;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_ledger_double_entry
    AFTER INSERT ON ledger_entries
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION check_double_entry();
