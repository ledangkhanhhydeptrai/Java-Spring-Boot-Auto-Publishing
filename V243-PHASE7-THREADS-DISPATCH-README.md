# V243 Phase 7 – Company Threads dispatch integration

Prerequisite: apply V243 Phase 1, 2, 3, 4A, 5A, 6A, 6B on the exact Backend V242 archive SocialHub-Backend(4).zip. This is a source overlay, not a deployer or production-ready release. V73 is additive; do not deploy a V73 binary with an earlier database schema. Keep the existing V242 and V69–V72 files unchanged. No automatic configuration changes, no secrets, no real provider calls in the test environment.

## Implemented path
- Explicit per-source or all-source LIVE authorization persists separately from draft discovery. Existing source and discovery switches remain additional gates. Starting the new dispatcher requires confirmLive=true, workspace admin permission and all runtime flags below.
- Source priority is evaluated per workspace; activate multiple sources, dispatch the first unfinished enabled source, one row at a time. Wait for a successful receipt and verified WRITTEN state before moving on. Complete an initial discovery scan before dispatch. Discovery remains periodic; newly imported work can re-enter source priority. In-flight publish may finish during Pause. An unattempted mapped PENDING job is retained and can resume; its existence alone does not consume all accounts for other sources. Errors/ambiguous outcome/missing mapping stop the source for review; not automatically retried or silently skipped.
- Before creating a job, fetch the actual numeric GID and row with read/write Google credentials, check G, L, M and fingerprint, source media and mapped Cloudinary URLs, and the Threads text length. Persist READY/APPROVED via the existing approval service and create a PENDING job with existing publishing service and V73 mapping in one transaction. Only Sheet-approved rows are eligible; no separate operator approval click needed for this flow.
- Company publishing job is excluded from existing Threads polling and manual/queue claim paths. Company dispatcher uses existing ThreadsPublishingService with its own persisted job gate. After claim and just before provider publish, verify actual row and claimed content/media again. Shared PublishingClaimGuard includes 5-minute cooldown when either current or prior attempt belongs to company Threads dispatch; company claims also check existing configurable local 24-hour cap and no conflicting legacy work. Never bypass provider authorization or limits. GET threads_publishing_limit reads actual quota_usage and config.quota_total, quota_duration. Missing or invalid quota fails closed. The local configured safety ceiling (1–100) remains in addition to Meta's current quota, not a claim that Meta grants 100/24h.
- Existing container/publish path persists PUBLISHED before optional permalink lookup. GET-only permalink recovery, no automatic re-publish; Phase 6B worker writes G/L/M for exact mapped PUBLISHED job only, with formula and fingerprint checks. Progress reports integration availability; dispatch GET reports actual configuration/state.

## Build (local, from current Backend root)
```powershell
Expand-Archive -Path "$HOME\Downloads\SocialHub-V243-Phase7-Threads-Dispatch-BE-Patch.zip" -DestinationPath (Get-Location).Path -Force
mvn clean package -DskipTests
mvn "-Dtest=CompanyThreadsQuotaTest,CompanySheetRowsTest,CompanySheetSourceRulesTest,CompanySheetDraftRulesTest,CompanySheetScheduleRulesTest,CompanySheetDiscoveryRulesTest,CompanySheetReceiptRulesTest,CompanySheetWritebackGridTest,ThreadsPublishingSafetyTest" test
```

## Configuration (for future controlled test only; do not enable on shared staging before DB integration test)
Existing defaults are false. Set only in a dedicated, authorized test environment after V73 migration and checking old workers are idle for chosen accounts:
```
app.runtime.role=api
app.company-sheet.draft-import.enabled=true
app.company-sheet.discovery.enabled=true
app.company-sheet.writeback.enabled=true
app.company-sheet.writeback.worker-enabled=true
app.company-sheet.dispatch.enabled=true
app.automation.live.enabled=false
```
Keep existing app.threads.multi-plan.max-per-24-hours within 1–100. No changes to legacy LIVE flags are required by this overlay. Do not run company and legacy automation for the same real Threads identity during acceptance test. Google credential routing reuses the prior code; require authorized Sheets write access and valid Threads connection with content publishing permissions.

## API additions
Base `/api/workspaces/{workspaceId}/google-sheets/company`.
- GET `/dispatch`: worker configuration and per-source authorization/state.
- PUT `/dispatch`: all registered sources in workspace. `{"enabled":true,"confirmLive":true}` to start, `{"enabled":false}` to pause.
- PUT `/sources/{sourceId}/dispatch`: same request for one registered source.
- Existing Phase 6 progress, receipt writeback and source APIs remain. Use new dispatch API for the LIVE UI; registry/discovery APIs alone do not authorize publishing. Old preview APIs continue to describe preview-only operations.

## Tests actually executed in authoring environment
- Reconstructed V242 plus all seven prior overlays. Compiled all company classes and modified ThreadsPublishingService/PublishingClaimGuard using Java 21 and dependencies from original JAR. For type-check only, downleveled application class-file headers to 65 and replaced Lombok-generated constructor/logger annotations with explicit equivalents in a temporary copy (not part of patch). Actual delivered publisher retains original Lombok annotations.
- CompanyThreadsQuotaSmoke: 15 JSON cases passed (including unavailable/full/malformed quota). All seven prior standalone smoke suites passed: 22+24+27+17+17+20+30 = 157 checks. Not full JUnit/Maven integration tests.
- No PostgreSQL server, Java 25 or Maven available in this environment. V73 and new SQL query execution, Spring dependency wiring, real Google/Drive/Cloudinary and Meta integration, restart and concurrent worker behavior are NOT verified. Run local Maven and staging isolated DB integration tests before deployment.

## Acceptance gates / remaining limitations
- Test V73 migration against a disposable database clone, start Spring with all company flags disabled first, then verify source and dispatch endpoints. Do not alter production data for this test. Verify job creation transaction rollback, existing V242 regression, duplicate guards, source pause/resume including a paused PENDING job, authorization loss, actual quota response, no publish on malformed quota, source edit before publish, uncertain outcome, GET-only missing permalink and writeback success. Run one authorized test row on a copy of the company Sheet, then test two sources with shared accounts.
- Only Threads integrated in this overlay. Fanpage and Group company A:Y dispatch/writeback, full frontend, all-platform isolation and end-to-end acceptance remain unfinished. Do not expose company draft imports to old Fanpage/Group flows. No throughput guarantee: current worker serializes company dispatch globally and waits for confirmed writeback before the next row in the active source. Source rows skipped by discovery (invalid media, duplicate content, missing approval, etc.) are not posted. Scan cap remains 10,000 data rows; larger grids block LIVE until addressed. The local ceiling is still retained; Meta remains authoritative. No automatic recovery for failed/uncertain jobs; manual reconciliation needed. Paused sources retain pending jobs; if a published receipt lacks a permalink during pause, GET recovery resumes when source is enabled. Google Sheets has no atomic cross-system compare-and-publish transaction: avoid rearranging or editing active rows during operations.
- No new deployments, no frontend changes, no VoxPay changes. Keep all flags off until the isolated integration tests are complete. Any changed legacy publisher/claim guard must be regression-tested; this patch is not proof that V242 LIVE remains unaffected.
