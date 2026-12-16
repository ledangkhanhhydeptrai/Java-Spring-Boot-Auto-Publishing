# SocialHub V243 — Phase 8B: Fanpage dispatch and company-sheet receipts

## Installation
Apply after Phase 8A (V74). Extract into the root of the current Spring Boot repository; overwrite only listed files. New migration V75 replaces the V74 job-platform guard function without editing any prior migration. It adds no tables and deletes no data. Do not deploy before integration testing.

```powershell
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetFanpageReceiptRulesTest,CompanySheetReceiptRulesTest,CompanySheetWritebackGridTest" test
```

## Design
- Reuses the existing company dispatcher and FanpageQueueProcessor; one unfinished source per workspace and platform, in priority order. It handles one outstanding row until confirmed publication and receipt writeback. Multiple sources may be enabled, but one dispatch executor performs work sequentially.
- Uses only linked, CONNECTED Facebook Page accounts within the workspace. Requires exactly one eligible bound Facebook Page connection; does not choose arbitrary credentials when ambiguous.
- Company jobs are created using a separate internal service method with a mandatory transaction, a scoped database guard, and exact source-row mapping. Legacy claim paths exclude company jobs. A common actual-account advisory lock enforces local admission and minimum five-minute spacing. Existing local Fanpage cap `app.facebook.sheet-run.allocation-max-posts-per-day` is applied as a rolling 24-hour attempt cap (default 10); this is NOT a published Meta quota and no new Fanpage quota API is asserted. Legacy pending/unresolved jobs may hold an account unavailable; do not force past that guard.
- Reuses existing photo/multi-photo, video, and Reel publishing routes. Video/Reel receipts require the existing read-only verification workers to establish PUBLISHED. Unknown outcomes are held for review, not blindly retried. A crash after a claim may need manual verification.
- Receipt rules validate the platform, source fingerprint, G/L/M and receipt URL shape. Writeback uses the bound spreadsheet ID/GID and the Phase 6B writer. Existing Sheets with the same row being moved/edited during a remote write are not atomic with the database; avoid reordering rows while running.
- Existing Threads sources remain Threads. Each A:Y tab has a single target platform (THREADS or FACEBOOK_PAGE) because the company template has only one result link. Group support is not in this patch.

## Activation (test environment only, not part of installation)
The new flag defaults to false: `app.company-sheet.fanpage-dispatch.enabled=false`. Do not change flags during compile checks. The path also requires API runtime role, existing publisher enablement, LIVE Graph configuration, the existing draft/discovery and writeback flags, explicit workspace administrator confirmation, and competing automation LIVE mode disabled. VIDEO/REEL additionally require the legacy media feature configuration or existing Sheet-run configuration. Do not enable both legacy and company runs on the same Page pool until tested.

The existing `/api/workspaces/{workspaceId}/google-sheets/company/dispatch` and `/sources/{sourceId}/dispatch` endpoints now include both platforms. PUT with `enabled=true,confirmLive=true` is explicit authorization. PUT for all sources is atomic and fails if any selected platform is not configured. Phase 8A source creation uses `targetPlatform=FACEBOOK_PAGE`. Status report includes `targetPlatform`. Disabling a source stops new claims, but an already transmitted request cannot be withdrawn, and confirmed receipts may still be written. No automatic changes to production config are shipped.

## Verification performed in the working container
- 13 changed Java classes type-compiled with Java 21 against dependencies and compatibility class files taken from the supplied Backend JAR and earlier patches. For Lombok classes, generated constructor/log members were mirrored in scratch sources for the check, not in the delivered source. This is not a full Java 25 Maven build.
- 9 standalone smoke suites passed, totaling 207 checks: parser 22, source 32, draft/workbook 27, schedule 17, discovery 17, receipt 20, writeback grid 30, Threads quota 15, new Fanpage receipt 27.
- No real PostgreSQL migration, SQL execution, Spring application startup, Meta publish, or Google writeback was run here. The new smoke suite exercises pure receipt logic, not LIVE dispatch. Runtime integration remains unverified.

## Required before LIVE
Apply V69–V75 to an isolated copy of the DB; start Spring with all new flags disabled and verify health. Test registry/discovery/dispatch report and permission checks. Verify legacy flow still works. Use an authorized test Page and a separate test Sheet: one image, multi-image, one video and one Reel (if enabled); verify exact Page selection, one claim per job, actual link and time written in G/L/M, restart behavior, quota/connection denial, pause/resume and failure review. Check an existing Threads test source still works. Keep production LIVE disabled until all gates pass.
