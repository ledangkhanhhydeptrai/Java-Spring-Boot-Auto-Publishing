# SocialHub V243 — Phase 2: persistent Brand / Sheet registry

Prerequisite: SocialHub-Backend(4).zip baseline (Flyway V68) + V243 Phase 1 patch. This is an additive patch; no existing Java/configuration/SQL file is replaced. Source registry only, NOT a publishing release.

## Installation and local test
Extract at repository root containing pom.xml. Review `git status --short`, then run `mvn -DskipTests clean package` and `mvn -Dtest=CompanySheetSourceRulesTest,CompanySheetRowsTest test`. Start on an isolated authorized test database containing the V68 schema. Flyway applies new V69 (`public.company_sheet_sources`); no reset is required. Do not manually edit V68 or run SQL against the live VPS. Do not deploy until local integration tests and later publishing phases are complete.

## Registry contract
One tab represents one Brand entry. Identity is `(workspace_id, spreadsheet_id, tab_gid)`; the same physical tab cannot be registered twice inside a workspace, even using different URL spellings. Different tabs of one file, or different files, can be registered. There is no fixed count of 5 or 10. Brand names are display labels; duplicate names are allowed. Source identity is immutable; metadata can be edited without changing the source. Registering a tab verifies Google access, header A:Y and a bounded first audit page using Phase 1 before insertion. Registration does not import or modify Google Sheets. Tab name is a registration snapshot; audit re-resolves by gid. A separate authorization and validation check is still required before any future publication.

Lower `priority` values come first (default 100), ties ordered by `created_at`, then `id`. This is a deterministic registry listing order, not an implemented scheduler. `desiredEnabled` defaults to false; all sources can be enabled at once, individually enabled or disabled. `dispatchIntegrated` is always false in this phase. No scheduler reads this table; no existing V242 run is started, resumed, paused or canceled by these endpoints. No actual publishing counters are fabricated. No source deletion endpoint until job/source lifecycle rules are integrated. `desiredEnabled` expresses future intent only.

## Endpoints
All require authenticated workspace OWNER/ADMIN, using existing AccessService. Base: `/api/workspaces/{workspaceId}/google-sheets/company/sources`.

| Method | Relative path | Body / query |
| --- | --- | --- |
| GET | `/` (use base URL without trailing slash) | list ordered by priority |
| POST | `/` (use base URL without trailing slash) | `{"brandName":"Brand A","spreadsheetUrl":"REAL_GOOGLE_SHEET_URL_WITH_GID","priority":10}` |
| GET | `/{sourceId}` | detail |
| PUT | `/{sourceId}` | `{"brandName":"Brand A","priority":20}` |
| PUT | `/{sourceId}/desired-enabled` | `{"desiredEnabled":true}` (false to disable) |
| PUT | `/desired-enabled` | `{"desiredEnabled":true}` (false to disable all); returns number changed |
| GET | `/{sourceId}/audit?startRow=2` | Phase 1 read-only audit using registered source |

Registration returns 201, duplicate source returns 409, invalid input returns 400, unknown or different workspace source returns 404 (after workspace admin access check). Actual Google access errors propagate. No URL/credentials from company are embedded in the patch. Use the exact gid of each authorized tab, including gid=0 if applicable. `priority` is an integer >=0. All mutations are single SQL statements scoped by workspace; no transactions remain open across Google I/O. When conflicting simultaneous control changes occur, the last committed statement controls desired state. A future scheduler must revalidate state and establish atomic admission; this is intentionally not implemented now.

## Local acceptance checklist (isolated test database)
1. Build and run tests. Start Spring and confirm Flyway V69 and `/actuator/health` UP.
2. In Swagger, authenticate as workspace OWNER/ADMIN, register two valid tabs (same file but different gid, or two files). Each `desiredEnabled=false`, `dispatchIntegrated=false`.
3. Register a duplicate using another equivalent URL spelling; expect 409. Invalid header/URL and denied Google access must not insert a row.
4. List sources; change a priority and verify ordering. Enable all; disable one individually; verify the other remains enabled. Restart Spring; confirm persisted configuration remains. No new publishing jobs should arise from these endpoints.
5. Read `/{sourceId}/audit` for each tab and compare source identity and data. Try another workspace's source UUID from a workspace you administer; expect 404. A non-admin must receive 403. Check original V242 API behavior separately.

Read-only database check (test environment):
```sql
SELECT version, success FROM public.flyway_schema_history WHERE version = '69';
SELECT workspace_id, brand_name, spreadsheet_id, tab_gid, priority, desired_enabled
FROM public.company_sheet_sources ORDER BY workspace_id, priority, created_at, id;
```

## Verification completed by patch author
- 24 standalone pure input/identity checks passed under JDK 21.
- New main Java classes compiled under JDK 21 against Spring 7.0.10 jars extracted from the uploaded Backend JAR, actual Phase 1 audit service and actual GoogleSheetsDto/ApiException. Two compile-only application-boundary stubs were used for AccessService and GoogleSheetsPreviewService (not included in the archive).
- No full Maven/JDK25 build, Spring Boot startup, PostgreSQL migration execution, Google API call, authorization integration or LIVE publishing test was performed here. Those require the user's test environment. Phase 1 build success was reported by user, not independently rerun here.

## Remaining
Phase 3: import A:Y into existing Post/Job pipeline, establish immutable source-row ownership and dedup/reconciliation under row edits, typed media materialization, explicit platform outcome contract (one G/L/M result per row). Then sequential source admission with shared accounts, real provider quota/cooldown verification, automatic discovery, safe source-specific pause and progress, and verified G/L/M writeback. Only then Frontend integration and end-to-end testing. Do not weaken existing active-run, account identity or publishing guards. No VoxPay changes.
