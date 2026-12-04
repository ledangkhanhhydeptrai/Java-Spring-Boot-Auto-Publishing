-- Existing connections remain in the legacy shared-writeback mode.
ALTER TABLE public.google_sheet_connections
    ADD COLUMN threads_isolated boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT ck_gsc_threads_isolated_no_writeback
        CHECK (NOT threads_isolated OR NOT writeback_enabled);
