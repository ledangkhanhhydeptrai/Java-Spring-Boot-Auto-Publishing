# V243 Phase 5A — recurring company Sheet draft discovery (Threads)

Prerequisite: apply Phase 1, 2, 3 and 4A. Overlay this ZIP at the root of the existing Spring Boot repository. It replaces the Phase 3 CompanySheetDraftService with an additive internal authorization check; no legacy publishing service is replaced. Migration V71 adds one table, company_sheet_discovery. Do not modify V69/V70 or reset data.

## Verification
```
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetDiscoveryRulesTest,CompanySheetDraftRulesTest,CompanySheetScheduleRulesTest" test
```
This package was compiled with Java 21 against Spring/POI libraries extracted from the supplied JAR and local compatibility stubs for several original application classes (AccessService, ExcelImportService/DTO, DriveMediaCenterService). The 17 pure Java cursor/backoff assertions passed. Full Maven build, Spring startup, real PostgreSQL migration/claim/concurrency checks, Google API and Drive imports have NOT been executed here. Do not deploy to VPS yet.

## Local isolated integration only
Default flags are false; no configuration files are overwritten.
```
app.company-sheet.draft-import.enabled=true
app.company-sheet.discovery.enabled=true
app.runtime.role=api
```
Use a separate test database and authorized test Sheet, with actual publishing disabled. Register a source with Phase 2, then set its desired_enabled=true using Phase 2 API. Explicitly authorize recurring DRAFT import as workspace admin:
```
PUT /api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/discovery
{"enabled":true}
GET /api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/discovery
```
Disable via PUT {"enabled":false}. Phase 2 source pause also excludes new scans and prevents automatic confirmations. An import that already acquired the source/claim transaction locks may finish; pause is not cancellation of an in-flight transaction. A revoked administrator or permission error disables discovery until a current admin reauthorizes. Status reports state, scan cursor, timestamps, last page imported, cap flag, error count. No raw provider errors or tokens are returned or logged by this new service.

## Behavior and limitations
- One page per worker tick, 200 rows, up to row 10001 (existing Phase 1 cap); a completed cycle starts at row 2 again. Pages are selected by next due time then source priority; this is scan ordering, NOT publish ordering. Worker runs one task at a time per process; database claims use SKIP LOCKED and a 20-minute expiry. Source and claim are rechecked in import transaction.
- Next page due after 10 seconds; next cycle due after 120 seconds; global task tick is 10 seconds. Actual scan timing depends on number of sources, Google response time, maintenance and import duration. Error backoff 30 seconds to 15 minutes, retry same page. Persistent invalid media may block that source's page until corrected; no silent skipping. If cursor update fails after import, existing row bindings prevent duplicate import on rescan.
- Existing Phase 3 restrictions remain: workspace-wide exact content check, durable row identity and fingerprint, existing connected Threads accounts, approved Drive mapping. Existing row edits are not auto-reimported. Page only containing duplicates/unapproved rows creates no drafts. No text-only or mixed video/image posts.
- No live publishing jobs are created, no quota consumption, no Google Sheets writeback. Phase 4A remains preview-only. Fanpage/Group and actual Meta quota checks are not integrated. Actual publishing dispatch, per-source queue, G/L/M writeback and reconciliation still need implementation and integration tests before production.
