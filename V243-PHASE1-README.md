# SocialHub V243 — Phase 1: Company Sheet read-only contract

Baseline: uploaded SocialHub-Backend(4).zip, source pom Java 25, Flyway V68. This is an additive source patch, not a complete V243 publishing release. No modifications to existing tracked files, database schema, auth, configuration, scheduler, worker, media provider, CI/CD, or existing Sheet APIs. No credentials or actual company data are included.

## Install locally
Extract this archive into the existing Backend repository root (the directory containing pom.xml). Do not extract into a new nested SocialHub-Backend directory. Review git status. Build using the project's JDK 25 and Maven: `mvn -DskipTests clean package`. Run the focused test using `mvn -Dtest=CompanySheetRowsTest test`. Do not deploy until the full build and API checks have passed on an authorized test environment. No database migration or reset is needed for this patch.

## Read-only API
POST `/api/workspaces/{workspaceId}/google-sheets/company/audit`, authenticated workspace OWNER/ADMIN. Body:

```json
{"spreadsheetUrl":"https://docs.google.com/spreadsheets/d/REPLACE_WITH_REAL_SHEET_ID/edit#gid=0","startRow":2}
```

Use a real URL with the specific gid, including gid=0 when appropriate. The workspace's existing Google identity must have access. The server resolves the tab from the gid and validates the header A:Y. It reads one page of at most 200 physical rows; repeat using `nextRow` until null. Counts are per page. Empty rows are counted but not included in `rows`. Empty pages do not terminate the scan prematurely. The existing maximum of 10,000 data rows is enforced; `scanLimitReached=true` means the grid extends beyond that cap, not that all rows have been read. Tab names currently follow the existing A1 reader restriction (up to 80 chars, no apostrophe/newline). No cross-page snapshot guarantee; audit again before any future write or dispatch. The API does not persist Brand or Sheet records, enable workers, import Posts, allocate accounts, publish, or write back.

## Mapping and explicit interim choices
- C main text; D optional CTA joined with two newlines only if present; F topic is data, not an account-routing instruction.
- G must equal Đăng (case/whitespace normalized); Hoàn thành, non-approved rows, existing L links, and existing M time without L do not qualify. M is treated as result time, never planned scheduling input.
- O is the video slot, P:Y the ordered image slots. E is aggregate information only in this phase; no duplicate media from E. E-only rows need review; no guessing media type from aggregated links. H/I/J/N are not used in eligibility or routing. H/I/J header positions are validated as part of the sample template; N header is ignored. Blank K may be inferred from O:Y; known explicit types must match. One video or 1–10 images, no mixing; duplicates or invalid URLs rejected. Google Drive media type/permission/actual bytes must still be verified through the existing provider pipeline in the next integration phase. Direct Cloudinary URL and Drive URL syntax uses the existing pure DriveMediaPlan parser. No URLs are fetched.
- `ELIGIBLE` is only structural eligibility, not a publish-ready status. Fingerprint is an input content snapshot, not a deduplication or job identifier.
- The company note about CTA is interpreted as omit missing CTA and keep main content. The note about E vs O:Y is conservatively interpreted as using typed O:Y as authoritative; change only if company confirms E-only sources. Existing single-status G and link/time L/M represent one outcome per row; multi-platform outcome handling is not yet specified or implemented.

## Verified locally
- Compiled the pure parser, original DriveMediaPlan and CloudinaryImageUrl, and standalone smoke with available JDK 21 (the pure classes are compatible). 22 synthetic checks PASS.
- Parsed the actual uploaded TSV sample offline (2000 data rows, 25 columns): ELIGIBLE 22; COMPLETED 34; NOT_APPROVED 154; EMPTY 1790. All 22 approved rows contain CTA; 21 Video + 1 Single Photo. The original sample is not included.
- Full Maven/JDK25 build and Spring/Google API integration not run here because Maven and JDK25 are unavailable. The JUnit wrapper is provided but not executed here. No LIVE tests, no deployment.

## Next integration work (not included)
1. Durable Brand/source identity (workspace, spreadsheetId, gid), independent per-source enable/pause, and ordered activation. No hardcoded Brand count. Handle physical row edits/moves safely.
2. Integrate the new template into existing import, approval, typed Drive media preparation, job identity, pre-publish revalidation and verified G/L/M result writeback. Do not translate to old header positions in production or reuse one source's results for another source.
3. Multi-source orchestration: all can be enabled, only the selected next Sheet dispatches for the shared account pool. Current ThreadsSheetAutoService.start/otherActiveIdentity blocks concurrent runs for the same real identity; keep admission protection and add a source-level queue, not remove guards. Define behavior when current Sheet is empty, paused, or receives new approved rows. Existing FanpageSheetBatchRows requires matching or nonblank Topic for explicit selected Pages; company sample has blank Topic, so routing must be adapted rather than bypassing account checks.
4. Keep global real-account cooldown/quota, check current provider limits via official Meta documentation before adjusting; do not assume local 100 equals provider limit. Automatic discovery, per-source progress, recovery and safe confirmed writeback; then frontend.
