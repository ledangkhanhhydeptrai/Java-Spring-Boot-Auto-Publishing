# SocialHub V243 – Phase 9C: Company Sheet Group dispatch

Apply on top of Phase 9B, not on V242 alone. This is a source patch, not a deployed or production-certified release. No application configuration, CI/CD, credentials or legacy migration files are included.

## Implementation
- V77 adds `company_sheet_group_tasks` and replaces the V74 Group task guard. Only the scoped company creation transaction may create READY tasks; only the authorized company claim transaction may move them to PROCESSING. The legacy claim store excludes company tasks unless that transaction has set the exact task ID. Terminal tasks are not reset or reassigned by the automatic dispatcher.
- The existing `/api/workspaces/{workspaceId}/google-sheets/company/dispatch` and `/sources/{sourceId}/dispatch` endpoints now include Group. Each registered tab keeps one target platform and, for Group, one explicit destination. Only a persisted admin-authorized dispatch with `confirmLive=true` can run.
- Reuses Unipile's existing authorized one-task transport, provider permission checks, immutable account binding, claim/outbox/inbox, and confirmed Group permalink validation. A source and media snapshot are rechecked before sending. No automatic retry of an uncertain external publish. Existing provider restriction handling is preserved; a paused workspace restriction is not bypassed. Group keeps the existing conservative 10 attempts per Group/day and minimum five minutes for the actual Group or bound account; no new provider quota API is claimed. One outstanding row per source, ordered by source priority and row, per workspace/platform.
- The existing receipt preview and writeback endpoints now accept a Group receipt only when the mapped task, destination and provider-confirmed inbox/outbox match. Writes G/L/M through the same GID-aware Google service. The ledger's `job_id` field is a publishing job UUID for Threads/Fanpage and a task UUID for Group (no job FK existed on this ledger). Pausing dispatch does not discard a confirmed receipt. Do not move or sort rows during writeback; source reads and Google writes are not a remote compare-and-swap.
- `/progress` adds `groupAccounts` with string account IDs, plus Group counts in `sources`. The original `accounts` property remains unchanged for UUID social accounts. `dispatchIntegrated`/`writebackIntegrated` indicate code paths, not deployment readiness. Use `/dispatch` and `/writeback` for worker status. Registry enabled state is not by itself authorization to publish.

## Build

Extract to repository root, after Phase 9B.

```powershell
Expand-Archive -Path "$HOME\Downloads\SocialHub-V243-Phase9C-Group-Dispatch-BE-Patch.zip" -DestinationPath (Get-Location).Path -Force
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetGroupReceiptRulesTest,CompanySheetFanpageReceiptRulesTest,CompanySheetReceiptRulesTest,CompanySheetRowsTest,CompanySheetSourceRulesTest,CompanySheetDraftRulesTest,CompanySheetDiscoveryRulesTest,CompanySheetScheduleRulesTest,CompanySheetWritebackGridTest,CompanyThreadsQuotaTest" test
```

## Runtime (DO NOT enable LIVE just because build succeeds)

The new property `app.company-sheet.group-dispatch.enabled` defaults to false. To test on an isolated staging database and authorized test destination after V77 migration verification, the Group dispatcher requires company draft import, group draft, discovery, writeback and writeback-worker flags, API runtime, the existing authorized Unipile transport configuration, and no competing `app.automation.live.enabled` worker. Keep existing provider restrictions and authorization. Do not change old provider or production configuration as part of this patch. Existing Threads/Fanpage flags are unchanged.

Before live testing:
1. Apply V69–V77 on an isolated copy of the actual database. Check migration success and startup; test SQL including progress, dispatch and receipts. Exercise both existing V242 endpoints and V243 endpoints.
2. Register a dedicated A:Y test tab and the explicit authorized Group; verify `check-access`, `draft-preview`, and discovery with LIVE disabled. Verify no task is claimed by the legacy route.
3. Verify one approved image/video row only, exact account and Group authorization, and source snapshot changes/pause blocking the send. Test one authorized publication only after the admin explicitly approves. Verify inbox provider confirmation and exact Group permalink, and G/L/M in the original tab.
4. Test restart before claim, restart after reservation with unknown result (review, never repost), Writeback retry and pause. Verify no other Sheet starts before completion of the prior enabled Sheet within the platform. Test 401/403/429 handling without bypass. Validate the old Threads/Fanpage and Group pipelines.
5. Only after integration results pass, consider production activation. No changes to VPS/CI/CD are included.

## Verification in this environment
- All 11 changed/new main Java classes compiled using Java 21 `javac -proc:none`, the extracted Backend runtime JAR libraries/classes and the accumulated Phase 1–9B compiled classes.
- Recompiled and ran 10 smoke classes: 241 assertions/checks passed (19 new Group receipt checks). This verifies pure logic and POI workbook handling only, not database transactions, Spring application startup, Meta/Unipile or Google API calls.
- Maven full build, Flyway V77 on PostgreSQL, concurrency and live provider/Google integration not run here. Group Reel-specific publishing not implemented; existing authorized photo, multi-image and ordinary video routes only. Failed/ambiguous rows block later work for review, not silently skip or retry.
