-- Add one non-broker state; do not modify existing task or outbox rows.
ALTER TABLE group_dispatch_outbox DROP CONSTRAINT ck_group_dispatch_outbox_state;
ALTER TABLE group_dispatch_outbox ADD CONSTRAINT ck_group_dispatch_outbox_state
    CHECK (state IN ('PENDING','BROKER_CONFIRMED','DEAD','DIRECT_RESERVED'));
