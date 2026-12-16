# SocialHub V243 Phase 9B — Company Group draft import and discovery

Apply after Phase 9A / V76. This is a source-only incremental patch. It does NOT enable Group publishing or write results to Google Sheets. No new Flyway migration is required. Existing V74/V75 guards remain intact, including the Group task guard. Do not deploy or enable LIVE based on a successful build.

## Changes
- Company Group sources can use the existing paged draft preview/confirm and auto-discovery flow when explicitly enabled. They reuse the workspace-scoped Unipile account registry and verify provider scope via `UnipileAccountService.list`. Only cached `running`, unlocked, unpaused accounts are considered. A draft does not assert current Group administrator membership or authorize publication. Phase 9A access-check remains separate.
- Group drafts use nullable `excel_imports.social_account_id` (already supported by V12/schema/entity) instead of pretending a Group account is a Page or Threads UUID. The `company_sheet_draft_rows` binding records exact source/row/fingerprint. Duplicate checking and source/media revalidation are retained. Group-only import uses the existing verified Drive session and internal XLSX adapter, and requires all expected rows to be inserted as DRAFT or rolls back. No publishing job or Group task can be created by this path. Legacy scheduling rejects null-account imports and the company DB guards remain.
- Preview adds `sharedGroupAccounts` (string provider IDs); for Group `sharedAccounts=[]`, `importAnchor=null`. Discovery checks both lists for WAIT_ACCOUNT. The rest of the preview API stays additive. Group sources show their actual discovery progress rather than the hard-coded GROUP_NOT_INTEGRATED placeholder; `dispatchIntegrated` and `writebackIntegrated` remain false.
- Group draft media: one image, multiple images up to ten structurally, or one ordinary video. Reel is reported `UNSUPPORTED_GROUP_MEDIA`, not silently converted. Actual transport may reject media (current Unipile resolver has 16 MiB total local ceiling and validates URLs/bytes). Existing A:Y parser rules still require O:Y media; E-only rows are not imported.

## Build (PowerShell)
```
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetDraftRulesTest,CompanySheetSourceRulesTest" test
```

## Local/test environment only: opt-in DRAFT functionality
The new flag defaults false. For a test workspace with V76 already applied, configured Google Sheets/Drive access, and an authorized Unipile account linked through the existing UI, set these in the test runtime's properties only if testing DRAFT:
```
app.company-sheet.draft-import.enabled=true
app.company-sheet.group-draft.enabled=true
app.company-sheet.discovery.enabled=true
```
Leave all LIVE dispatch/publisher flags as they were; do not turn on new LIVE flags. The phase does not require changing deployment configuration just to compile.

Use existing Phase 9A `/api/workspaces/{workspaceId}/google-sheets/company` source registration (`targetPlatform=FACEBOOK_GROUP`, `facebookGroupId=<internal UUID>`). Preview `POST /sources/{sourceId}/drafts/preview` with `{ "startRow":2,"confirmImport":false }`; confirm `POST /sources/{sourceId}/drafts/confirm` with `{ "startRow":2,"fingerprint":"<preview fingerprint>","confirmImport":true }`. Group accounts are returned in the new field. For auto-discovery use existing discovery endpoint and explicit admin authorization; source desiredEnabled must be true. A source cannot be enabled for LIVE Group yet. Run all still refuses when Group is included. Confirm that the draft row count matches and no group task/job was created before proceeding to runtime integration.

## Validation in this environment
Six production classes and the changed smoke test compiled with Java 21 using JAR dependencies and accumulated previous-phase compiled classes. For Lombok classes, generated members were mirrored in scratch source for this class-level check only. Nine smoke suites ran: parser 22, source 39, draft/POI 35 (8 new checks), schedule 17, discovery 17, receipt 20, writeback 30, Threads quota 15, Fanpage receipt 27 = 222 checks. This is not a full Maven/Java 25 build or an integration test. No PostgreSQL migration, real Google Sheets, Drive, Cloudinary, Unipile, Meta, or LIVE publishing was exercised.

## Remaining blocker
The existing Group sender is bound to a legacy authorization generation, connection, approved task snapshot, old import linkage, and column-L writeback target. A company source needs a new scoped authorization/task binding, exact account/group permission recheck, and a durable confirmed Group result mapped to G/L/M. Keep the old creation guard until that path is integrated. Existing Group quota and provider restriction handling must not be bypassed. No change to CI/CD, VPS, VoxPay, Threads/Fanpage LIVE logic, or legacy Group transport.
