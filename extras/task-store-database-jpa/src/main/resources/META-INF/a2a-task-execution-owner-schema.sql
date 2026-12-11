CREATE TABLE a2a_task_execution_owners (
    task_id VARCHAR(255) PRIMARY KEY,
    owner_epoch BIGINT NOT NULL CHECK (owner_epoch >= 0),
    owner_id VARCHAR(255),
    mode VARCHAR(16),
    expires_at TIMESTAMPTZ(6),
    started BOOLEAN NOT NULL DEFAULT FALSE,
    CONSTRAINT a2a_task_execution_owner_claim_fields CHECK (
        (owner_id IS NULL AND mode IS NULL AND expires_at IS NULL AND started = FALSE)
        OR
        (owner_id IS NOT NULL AND owner_id !~ '^[[:space:]]*$' AND mode IS NOT NULL
            AND mode IN ('ORDINARY', 'LIVE', 'RECOVERY')
            AND expires_at IS NOT NULL AND owner_epoch > 0)
    )
);

CREATE INDEX a2a_task_execution_owner_expiry
    ON a2a_task_execution_owners (expires_at, task_id)
    WHERE owner_id IS NOT NULL;
