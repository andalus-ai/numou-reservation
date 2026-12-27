-- Harden the recovery audit's tenant relationship and enforce append-only evidence.
-- V2 introduced the audit table with an event-only foreign key. This migration
-- makes tenant ownership part of the referential constraint and prevents
-- application-level UPDATE/DELETE from rewriting recovery history.

ALTER TABLE reservation_outbox_event
    ADD CONSTRAINT uq_reservation_outbox_event_tenant_event
    UNIQUE (tenant_id, event_id);

ALTER TABLE reservation_outbox_recovery_audit
    DROP CONSTRAINT reservation_outbox_recovery_audit_event_id_fkey;

ALTER TABLE reservation_outbox_recovery_audit
    ADD CONSTRAINT fk_reservation_outbox_recovery_audit_tenant_event
    FOREIGN KEY (tenant_id, event_id)
    REFERENCES reservation_outbox_event (tenant_id, event_id);

CREATE OR REPLACE FUNCTION reject_reservation_outbox_recovery_audit_mutation()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION 'reservation outbox recovery audit is append-only'
        USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER trg_reservation_outbox_recovery_audit_append_only
    BEFORE UPDATE OR DELETE ON reservation_outbox_recovery_audit
    FOR EACH ROW
    EXECUTE FUNCTION reject_reservation_outbox_recovery_audit_mutation();

COMMENT ON CONSTRAINT fk_reservation_outbox_recovery_audit_tenant_event
    ON reservation_outbox_recovery_audit IS
    'Prevents recovery audit records from associating an event with the wrong tenant.';
