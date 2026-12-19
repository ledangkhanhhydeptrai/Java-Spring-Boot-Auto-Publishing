ALTER TABLE public.company_sheet_draft_rows
    DROP CONSTRAINT ck_company_sheet_draft_hold_reason,
    ADD CONSTRAINT ck_company_sheet_draft_hold_reason
    CHECK (
        hold_reason IS NULL
        OR hold_reason IN (
            'CROSS_SOURCE_DUPLICATE',
            'ACCOUNT_DELETED_PUBLISHED',
            'ACCOUNT_DELETED_PENDING'
        )
    );
