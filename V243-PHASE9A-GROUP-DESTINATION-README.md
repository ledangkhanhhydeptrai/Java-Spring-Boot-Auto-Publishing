# V243 Phase 9A — Group destination registry and permission preflight

Apply on top of V243 Phase 8B, not on a fresh V242 tree. This patch adds Group source registration and provider permission checks only. No Group DRAFT import, Group scheduling, actual Group publishing, or Group G/L/M writeback is implemented. The existing V74 guard against creating Group tasks from company drafts remains unchanged. Old Sheet Group runner is not adapted to A:Y.

## Build

`mvn clean package -DskipTests`

`mvn "-Dtest=CompanySheetSourceRulesTest" test`

Migration V76 adds `facebook_group_id` and a workspace-scoped foreign key, allowing FACEBOOK_GROUP in the source registry. It does not alter old jobs or data. Once a Group is referenced by a source, deleting that Group alone is restricted. Source destination is immutable. Keep existing LIVE flags disabled during testing; do not deploy until the migration and runtime integration are tested.

## API (workspace admin)

Base `/api/workspaces/{workspaceId}/google-sheets/company`.

1. `GET /group/destinations` lists internal UUID and name of Group in this workspace.
2. `POST /sources` with JSON (replace placeholders):
   ```json
   {"brandName":"Brand A","spreadsheetUrl":"https://docs.google.com/spreadsheets/d/<spreadsheet-id>/edit#gid=0","priority":100,"targetPlatform":"FACEBOOK_GROUP","facebookGroupId":"<internal-group-uuid>"}
   ```
   Validates the existing A:Y header and Group ownership. No Page_ID mapping. Existing Threads and Fanpage request formats still work. Group ID required only for Group. Source registry returns `facebookGroupId`.
3. `POST /group/{sourceId}/check-access` checks existing workspace-granted Unipile accounts and verified Group admin membership via the existing provider service. No credentials returned, no new grants or publishing calls. It uses existing account registry entries (sync via existing Unipile accounts UI/API if needed), checks at most 10 accounts per request, stops on provider API errors, and returns `truncated` when not all entries were considered. If provider scope is unconfigured, existing service returns its authorization/config error. `transportConfigured` means the existing provider transport flag is enabled, not that A:Y Group publishing is ready. `dispatchIntegrated=false`, `writebackIntegrated=false` intentionally.
4. Existing source audit endpoint can read A:Y for Group sources, but draft import and discovery authorization are blocked. Dispatch status and progress show `GROUP_NOT_INTEGRATED`. The all-sources LIVE authorization is atomic and fails if a Group source is included; use individual Threads/Fanpage sources while Group LIVE remains unimplemented. Registry desired state alone cannot grant LIVE authorization.

## Validation performed here

Six production Java classes and the changed source rules smoke test compiled using Java 21 and the prior phase classes / dependencies recovered from the uploaded backend JAR. All nine pure-logic/POI smoke suites passed (214 checks: parser 22, source 39, draft 27, schedule 17, discovery 17, receipt 20, writeback 30, Threads quota 15, Fanpage receipt 27). No full Maven build, actual PostgreSQL migration, Spring startup or live Google/Unipile calls were executed. Do not treat this as a production readiness check.

## Remaining Group integration

Existing Group runner expects legacy linked imports, group task bindings, a single explicitly eligible/admin Unipile account, legacy Sheet hashes and column-L writeback. A:Y Group needs a dedicated media/draft/task binding, scoped authorized task dispatch, confirmed permalink validation and durable G/L/M receipts. Existing Group task guard stays until those are integrated and tested. No changes to Unipile credentials, worker flags, CI/CD, VoxPay or old Group runner.
