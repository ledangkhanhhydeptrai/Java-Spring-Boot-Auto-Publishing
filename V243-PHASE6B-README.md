# SocialHub V243 — Phase 6B: Threads confirmed-result writeback
Prerequisite: apply Phase 1, 2, 3, 4A, 5A and 6A first. Overlay the ZIP at the root of the existing Spring Boot repository. Adds four Java classes, two test files and V72; no existing files replaced.

## Build
```
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetWritebackGridTest,CompanySheetReceiptRulesTest" test
```
Verification performed here: Java 21 compilation of new classes using Spring, Jackson and Google Auth JARs from the supplied backend, actual source for ApiException, MaintenanceGate and CompanySheetRows, previously compiled receipt rules and local compatibility stubs for AccessService and WorkspaceGoogleIdentityService. 30 grid/payload safety checks passed. No full Maven or Java 25 build, real Spring startup, PostgreSQL migration, SQL concurrency, actual Google API or real publishing test performed.

## Explicit opt-in (isolated test environment only)
Both flags default to false. No config files are overwritten. Do not enable on the company VPS yet.
```
app.company-sheet.writeback.enabled=true
app.company-sheet.writeback.worker-enabled=true
app.runtime.role=api
```
Use a separate authorized test database and test Sheet, with publishing disabled during writeback-only testing. Google service identity needs Editor permission. Credential routing matches the legacy writeback (workspace-specific if enabled, otherwise application default credentials).
Manual writeback requires workspace admin, feature enabled, and explicit confirmation:
```
GET /api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/rows/{row}/receipt-preview
POST /api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/rows/{row}/writeback
{"confirmWrite":true}
GET /api/workspaces/{workspaceId}/google-sheets/company/sources/{sourceId}/writeback
```
The manual endpoint rechecks the live Sheet and actual DB receipt; preview is not write permission. No client-supplied link or timestamp is accepted. Existing Phase 6A preview/progress DTOs remain unchanged; their `writebackIntegrated` flags still represent that earlier preview implementation. The new writeback status API reports the actual writeback configuration and WRITTEN/RETRY/REVIEW/AUTH_REQUIRED totals.

## Behavior
- Only exactly one PUBLISHED Threads job for a source-bound post in the same workspace, with external_post_id, confirmed Threads permalink and published_at.
- Uses numeric tab gid with Google spreadsheets.getByDataFilter and spreadsheets.batchUpdate UpdateCellsRequest. Reads header and exact row; verifies original fingerprint, approval/receipt and formulas; only changes G/L/M as literal strings. No edits to N or other cells, no new post, no job state change.
- V72 stores row-level receipt result and retry state. DB locks serialize this worker and manual attempts on the same draft/job. Worker selects at most one eligible receipt per 15-second tick in API role, and checks the explicitly authorized discovery admin. Source pause stops discovery, not reconciliation of already published receipts; turning off discovery authorization stops future automatic receipt attempts. An in-flight operation may finish.
- Re-read after a Google write before marking WRITTEN; if network failure or process restart occurs, the next attempt recognizes an already matching G/L/M without rewriting. Conflicts/formulas/invalid header go REVIEW; authorization failures go AUTH_REQUIRED; transient failures retry with 30-second to 15-minute backoff. REVIEW/AUTH_REQUIRED require human review and manual recheck. Do not reset/repost a PUBLISHED job to repair writeback.
- Google Sheets does not provide an atomic compare-and-set against the exact cell values in this workflow. DB locks do NOT prevent a person editing or sorting the Google Sheet between read and write. Restrict concurrent edits/sorting/moving of approved rows while auto-writeback runs; post-read checks reduce but cannot eliminate this risk. Source rows are still positional, with fingerprints as guard. Formulas in write targets are not overwritten. A moved or edited source is not automatically remapped.
- At most 10,000 source rows as in earlier phases. Only Threads; Fanpage/Group remain outside this patch. No scheduler LIVE, no real Meta quota query, no publishing pause integration. This patch does not create jobs. A build success does not certify production behavior.

Google API reference:
https://developers.google.com/workspace/sheets/api/reference/rest/v4/spreadsheets/getByDataFilter
https://developers.google.com/workspace/sheets/api/reference/rest/v4/spreadsheets/request#UpdateCellsRequest
