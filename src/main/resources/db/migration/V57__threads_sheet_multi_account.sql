-- New version only. Do not edit applied migrations V1-V56.
-- A run is now scoped to one account inside a workspace/Sheet connection.
ALTER TABLE threads_sheet_auto_runs
    DROP CONSTRAINT threads_sheet_auto_runs_workspace_id_connection_id_key,
    ADD CONSTRAINT threads_sheet_auto_runs_workspace_connection_account_key
        UNIQUE (workspace_id, connection_id, account_id);

-- Prevent concurrent active runs for one account across tabs.
CREATE UNIQUE INDEX threads_sheet_auto_one_active_account_idx
    ON threads_sheet_auto_runs(account_id)
    WHERE state IN ('QUEUED','PREPARING','RUNNING');
