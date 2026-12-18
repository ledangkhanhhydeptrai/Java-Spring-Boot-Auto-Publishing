V85 Backend-only optional exact Brand filter for Company Sheet READ endpoints.
GET /api/workspaces/{workspaceId}/google-sheets/company/sources?brand=FS%20x%20Agency%20Threads
GET /api/workspaces/{workspaceId}/google-sheets/company/progress?brand=FS%20x%20Agency%20Threads
GET /api/workspaces/{workspaceId}/google-sheets/company/dispatch?brand=FS%20x%20Agency%20Threads

Omit brand for existing complete workspace responses. Exact case-sensitive stored Brand name
(after trim); unknown Brand returns empty source/account lists. Explicit empty/invalid name gives
400, not an unfiltered report. All queries use bound parameters and authorized workspace scope.
Progress source counts and assigned-account job/task counts are scoped to the selected Brand.
When filtered, account cards with zero assigned jobs/tasks are omitted; this does not mean
unassigned accounts cannot be used. Dispatch configuration, scale-pilot status and shared account
pool remain workspace-wide; only dispatch.sources is filtered. All mutations and automation
workers unchanged. No migration, no config or CI/CD edits. Frontend NOT modified in this patch.

Apply over latest V85 sources. Recommended: mvn -Dtest=CompanySheetBrandFilterTest test
Build: mvn clean verify
Local checks: 12 pure validation smoke checks passed, 9 Java files syntax parsed,
SQL parameter count and workspace/Brand predicate checks passed. Full Maven build, Mockito tests,
live PostgreSQL execution and deployment not run here.
