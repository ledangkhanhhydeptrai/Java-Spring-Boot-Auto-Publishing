CREATE TABLE public.threads_restriction_recoveries (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),

    account_id UUID NOT NULL
        REFERENCES public.social_accounts(id),

    incident_at TIMESTAMPTZ NOT NULL,

    verified_by UUID NOT NULL,

    verification_method VARCHAR(40) NOT NULL,

    evidence TEXT NOT NULL,

    verified_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT threads_recovery_incident_unique
        UNIQUE (account_id, incident_at),

    CONSTRAINT threads_recovery_method_check
        CHECK (
            verification_method IN (
                'OPERATOR_VERIFIED'
            )
        ),

    CONSTRAINT threads_recovery_evidence_check
        CHECK (length(btrim(evidence)) > 0)
);

CREATE INDEX threads_recovery_account_idx
    ON public.threads_restriction_recoveries (
        account_id,
        verified_at DESC
    );