
ALTER TABLE public.company_sheet_brand_publish_goals
    ADD COLUMN start_time TIME WITHOUT TIME ZONE,
    ADD COLUMN end_time TIME WITHOUT TIME ZONE,
    ADD COLUMN daily_limit INTEGER;

ALTER TABLE public.company_sheet_brand_publish_goals
    ADD CONSTRAINT company_sheet_goal_window_check
    CHECK (
        (
            start_time IS NULL
            AND end_time IS NULL
            AND daily_limit IS NULL
        )
        OR
        (
            start_time IS NOT NULL
            AND end_time IS NOT NULL
            AND daily_limit IS NOT NULL
            AND end_time > start_time
            AND end_time - start_time >= INTERVAL '10 minutes'
            AND daily_limit BETWEEN 1 AND 8640
            AND daily_limit <=
                FLOOR(
                    EXTRACT(EPOCH FROM (end_time - start_time))
                    / 600
                ) + 1
        )
    );