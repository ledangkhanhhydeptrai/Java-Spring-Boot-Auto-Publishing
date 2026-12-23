-- Display-only staff registry and per-Sheet assignments. No changes to job or scheduler data.
SET LOCAL lock_timeout = '5s';

CREATE TABLE public.company_sheet_assignees (
    workspace_id uuid NOT NULL REFERENCES public.workspaces(id) ON DELETE CASCADE,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    display_name varchar(120) NOT NULL CHECK (length(btrim(display_name)) BETWEEN 1 AND 120),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, id)
);
CREATE UNIQUE INDEX company_sheet_assignees_name_uq
    ON public.company_sheet_assignees (workspace_id, lower(btrim(display_name)));

-- Required for a composite foreign key that prevents assignments crossing workspaces.
CREATE UNIQUE INDEX company_sheet_sources_workspace_id_uq
    ON public.company_sheet_sources(workspace_id, id);

CREATE TABLE public.company_sheet_assignee_bindings (
    workspace_id uuid NOT NULL,
    source_id uuid NOT NULL,
    assignee_id uuid NOT NULL,
    assigned_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, source_id),
    FOREIGN KEY (workspace_id, source_id)
        REFERENCES public.company_sheet_sources(workspace_id, id) ON DELETE CASCADE,
    FOREIGN KEY (workspace_id, assignee_id)
        REFERENCES public.company_sheet_assignees(workspace_id, id) ON DELETE CASCADE
);
CREATE INDEX company_sheet_assignee_bindings_person_idx
    ON public.company_sheet_assignee_bindings(workspace_id, assignee_id);
