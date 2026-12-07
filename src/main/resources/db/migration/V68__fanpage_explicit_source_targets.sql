-- Durable, automatic Workspace Fanpage snapshot per Sheet; existing requests retain legacy routing until reconciled.
SET LOCAL lock_timeout = '5s';
ALTER TABLE fanpage_auto_start ADD COLUMN selected_page_ids TEXT NOT NULL DEFAULT '';
