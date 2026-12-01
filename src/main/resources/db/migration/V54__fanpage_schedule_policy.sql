ALTER TABLE google_sheet_connections
    ADD COLUMN IF NOT EXISTS fanpage_interval_minutes
        integer NOT NULL DEFAULT 5
        CHECK (fanpage_interval_minutes BETWEEN 1 AND 1440),

    ADD COLUMN IF NOT EXISTS fanpage_max_posts_per_day
        integer NOT NULL DEFAULT 100
        CHECK (fanpage_max_posts_per_day BETWEEN 1 AND 100);