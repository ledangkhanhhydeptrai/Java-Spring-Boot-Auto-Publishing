# SocialHub V243 Phase 4A — Threads schedule preflight

Requires V242 + Phases 1, 2, 3 (V69/V70). Additive patch, no migrations, no configuration edits, no modifications to existing classes. No job creation, no automatic approval, no worker or Meta calls, no Sheet writes.

## Build
```powershell
mvn clean package -DskipTests
mvn "-Dtest=CompanySheetScheduleRulesTest" test
```

## API
`GET /api/workspaces/{workspaceId}/google-sheets/company/schedule/preview`
Requires workspace admin. Read-only repeatable-read database transaction. Returns enabled sources by priority then creation date/id; selects the first with unfinished bound drafts or no bindings. The latter returns WAIT_IMPORT instead of skipping. Counts a bound post as published only if a Threads job has PUBLISHED and a nonempty published_url. Tombstones and existing unresolved jobs remain unfinished. These counts are not a live Sheet scan or verified writeback status. If all stored bindings are finished, new/unscanned content may still exist. Do not use this response as authorization to move to another Sheet.

The shared account pool includes connected Threads accounts with unexpired tokens. Uses the existing local `app.threads.multi-plan.max-per-24-hours` setting (default 50, capped at 100, invalid <=0 fails closed). Matches V242's conservative attempt-counting query across all local aliases of the same external identity, including other workspaces. Counts recent attempts and confirmed publications without a recent attempt. Counts all attempts even if unsuccessful. Holds accounts with active/uncertain existing jobs or active legacy sheet runs. One tentative slot per external identity, no reservation. No external ID is returned by the API. Earliest proposed slot >= snapshot+6 minutes, and after the latest recorded usage+5 minutes, and after enough 24h usage has expired. Time fields are UTC instants; display in Asia/Ho_Chi_Minh on FE later.

Returns at most one next-wave assignment per free account from up to 100 unplanned DRAFT/NOT_SUBMITTED rows of the selected source. Sorts by physical row, then earliest account slot and stable UUID order. Does not distribute to other sources in that wave. `metaQuotaVerified=false`, `dispatchIntegrated=false` are deliberate. No actual Meta quota endpoint, no remote activity awareness, no current source/media validation or guarantee token will still be valid at proposed time. Paused sources excluded from preview; this is not a LIVE pause implementation. Existing jobs are not modified.

## Remaining gates before LIVE
- Fresh source approval, content/media identity and permissions, discovery of newly added rows, and safe source completion including writeback.
- Actual provider quota check and existing shared runtime locks; transactionally recheck all local/remote guards and avoid old planner overlap. Integrate durable source-row/job binding, dedup, real scheduling, pause and crash recovery.
- Writeback to correct company A:Y columns after confirmed publication, including review of ambiguous outcomes.
- Fanpage/Group company format is not implemented.
- DB query integration tests, actual PostgreSQL migrations, full Maven tests, controlled provider tests and frontend. Do not deploy or enable the Phase 3 confirm flag just to try this preview.

## Verification
New Java classes compiled with javac 21 and Spring libraries from the provided backend JAR, using the earlier compile-only AccessService stub (signature checked against source). 17 standalone assertions passed for ordering, alias dedup, busy and inconsistent aliases, duplicate post IDs, rolling 24h boundaries, and local cap. Full Spring/Maven Java 25, PostgreSQL SQL and live publishing were not executed.
