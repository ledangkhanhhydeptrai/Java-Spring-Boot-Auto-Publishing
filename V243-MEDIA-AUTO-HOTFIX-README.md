# V243 – Company Sheet automatic media preparation

## Scope
- Two production classes: `CompanySheetDraftService`, `CompanySheetDiscoveryService`.
- Two test files (JUnit wrapper and executable smoke test). No new migration; V77 unchanged. No frontend, CI/CD, or legacy Drive service changes.
- Root cause confirmed in source: old mapped import resolves existing receipts only; V243 discovery did not prepare missing Drive receipts. A zero mapping count is consistent with this, but does not prove the exact production exception (the old log hides it).

## Behavior
- Only background discovery with a current authorized claim can automatically prepare Drive media. Manual confirm unchanged.
- Re-read exact source and verify preview fingerprint, use existing `DriveMediaCenterService.restore` and `direct` with the current plan fingerprint. Existing Drive permission, revision, MIME and size checks remain active.
- Each O:Y cell must resolve to exactly one Drive file of expected type. No folder expansion. Use existing durable mapping, outside the Post transaction. Re-read source again and verify actor, lease, fingerprint, duplicates and media binding in existing import transaction.
- At most five new uploads per scan; after two minutes no further new upload starts if one has already succeeded. This is not a hard network timeout. WAIT_MEDIA resumes the same page after 15 seconds; previously persisted mappings survive import rollback. Import remains atomic by page, so DRAFT counts may remain zero until all selected rows' media are ready.
- Stage/HTTP code and row/column logging; no raw exception message, token, URL or post text. Authorization failures remain fail closed. A blocked/invalid media may still block the whole page; do not bypass the guard.

## Install & verify
1. Pause registered LIVE sources from UI; check new CD guard returns `V243 COMPANY SHEET IDLE PASS` before pushing. No deletion of jobs or manual DB edits.
2. Extract ZIP at current V243 backend repository root. Review git diff. Run `mvn "-Dtest=CompanySheetMediaPreparationTest" test`, then `mvn clean package -DskipTests`. Commit source and push through existing CD.
3. Verify Backend health, CI/CD, Flyway V77, and correct deployment. Use an authorized test source with one approved image or video first. Start from UI; look for `Company Sheet media prepared`, WAIT_MEDIA if applicable, and imported DRAFT. Verify actual publish/link/writeback before enabling more content.

## Verification limitations
Java 21 type check of changed classes against actual dependencies from V242 baseline JAR and cumulative V243 source. For type resolution only, newer application class headers were copied with a Java 21 version marker in a temporary directory, never shipped. Smoke test executed with actual compiled DriveMediaCenterService and ApiException sources and production helper methods: 14 checks passed. Full Java 25/Maven, PostgreSQL, live Google Drive/Cloudinary, Meta and restart behavior not tested here. No server changes performed by this patch generation.
