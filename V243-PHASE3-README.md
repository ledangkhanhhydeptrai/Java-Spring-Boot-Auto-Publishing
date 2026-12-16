# SocialHub V243 Phase 3 — Company Sheet → Threads DRAFT

Prerequisites: V242 backend plus Phase 1 and Phase 2. Additive patch: 3 Java classes, V70 migration, 2 test files. Does not replace legacy classes or configuration. V70 depends on V69. No deletion, no live dispatch, no modification of the existing Google Sheets workbook.

## Build first

```powershell
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetRowsTest,CompanySheetSourceRulesTest,CompanySheetDraftRulesTest" test
```

The confirm endpoint is disabled by default (`app.company-sheet.draft-import.enabled=false`). Preview remains available. Only enable locally or in a dedicated authorized test environment with V69/V70 migrations applied and the persistent Drive mapping flow already configured. In PowerShell, an example for a LOCAL backend process is `$env:APP_COMPANY_SHEET_DRAFT_IMPORT_ENABLED = "true"` (Spring Boot relaxed binding); do not change staging settings or deploy yet. Use a copy of the company Sheet and a test workspace. Do not use legacy manual approval/planner functions on these new drafts or link the new imports to legacy A:I writeback.

## Endpoints (workspace OWNER/ADMIN)

Base: `/api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/drafts`

POST `/preview`
```json
{"startRow":2,"confirmImport":false}
```
The source must be registered using Phase 2. Server reads real company A:Y with exact spreadsheet ID and GID. `sharedAccounts` contains the workspace's connected Threads accounts whose token has not expired; `importAnchor` is metadata required by the existing Excel importer, NOT the final publishing account. `eligible` counts structural and dedup candidates, not verified media or quota. `nextRow` is the next page cursor (200 physical rows/page, up to 10001 including header); continue even if a page has no candidates. `scanLimitReached` identifies the grid exceeding this cap. A preview never creates posts or jobs.

POST `/confirm`
```json
{"startRow":2,"fingerprint":"<exact value from preview>","confirmImport":true}
```
Server re-reads the page and rebuilds the plan under the workspace draft import advisory lock. It uses the existing Excel import transaction to create DRAFT posts only, preserves original row numbers, verifies media count/type/order and Drive persistent mapping, then saves source row bindings in V70. The entire page rolls back if any selected draft or media binding fails. For Drive sources the existing authorized conversion/mapping must already be ready; this patch does not download/upload media. It requires one actual media per structured cell, and rejects expanded folders that would change count/order. It does not modify source status or mark G=Hoàn thành. It does not create or link legacy google_sheet_connections or google_sheet_import_links.

## Decisions and safety

- Only Phase 1 ELIGIBLE rows (G=Đăng, no L/M evidence, valid O:Y and content) are candidates. CTA optional. Do not use H/I/J for routing. No text-only.
- The existing workspace-wide identical-content rule is preserved. This can exclude intentionally repeated content across brands: explicit business review is required before changing that rule. Already bound rows, changed rows, moved identical fingerprints and deleted posts are not silently reimported. A deleted post leaves a binding tombstone.
- Account pool is dynamic and shared within one workspace. It is not a scheduling or quota implementation. The first sorted account is legacy import metadata only, no account is assigned to an actual publishing job. Real per-account allocation/Meta quota and source-priority scheduling belong to later integration.
- Source enable/disable still represents desired state; manual draft preview/confirm is independent of that setting. No active automatic publishing is wired by this patch. `dispatchIntegrated=false` is deliberate.
- The API uses a bounded page. Google edits can race an external read, and old/manual import APIs are not all covered by the same advisory lock. Before any future LIVE job, revalidate current source approval, media, ownership, result columns, source identity and global publishing dedup. Do not treat preview fingerprint as permission for dispatch.
- Legacy import list can display these drafts; legacy manual endpoints are not isolated by this patch. Do not manually approve or publish them until scheduler/writeback integration and regression tests are done. Keep confirm disabled on the existing staging system.
- Only Threads draft import is implemented in this phase. Fanpage/Group company format, live jobs, quota, discovery, pause, writeback, progress and Frontend remain pending. Existing V242 legacy flows remain unchanged.

## Validation performed in preparation environment

- Java 21 compilation of the three new classes using Spring/Apache POI jars extracted from the supplied backend JAR, real local Phase 1/2 classes, real ExcelImportService interface/DTO and MaintenanceGate source, compile-only stubs for AccessService and DriveMediaCenterService (signatures checked against supplied source). This is not full Java 25 Maven verification.
- Standalone rules/workbook smoke test with actual Apache POI: 27 assertions PASS, including 10 images, reel type, row 301 preservation, no schedule, existing post, edited row, tombstone, duplicate, no eligible account and non-approved states.
- PostgreSQL migrations/transactions, real Drive authorization, full Spring context, and publishing behavior were not tested here. Do not deploy or enable confirm until local build, isolated migration and integration tests are complete.
