# Fanpage multi-media preparation (branch only)

Base: SocialHub_Backend_Current.zip + Drive phase 1 + Large Test + Fanpage Planner, confirmed planner branch a85a49e. This is an additive preparation ledger, not a LIVE release. Do not merge main or apply V58 to staging yet. Existing deploy guard rejects a new Flyway migration, by design. No change to V1–V57, Threads, Group, existing publisher or CI deploy scripts.

## Implemented

- Preview still reads live Sheet B:M and checks Topic/account, date, H/I/G/L, allowed Drive roots. Prepare uses the same server-resolved plan, only for an existing uniquely linked imported parent with no Facebook publishing job and at least two media parts.
- New POST `/api/workspaces/{workspaceId}/fanpage/multi-media/connections/{connectionId}/rows/{row}/prepare-batch` takes `{ "fingerprint": "<preview fingerprint>", "confirmUpload": true }`. Requires admin and both `app.facebook.sheet-run.multi-media-preview-enabled=true` and `app.facebook.sheet-run.multi-media-preparation-enabled=true` (default false). Drive retains its separate workspace and allowed root configuration. Do not enable these on current staging.
- V58 stores immutable parent mapping, parts, individual asset receipts, workspace cache. Each request resolves up to five missing media, with soft 30 MiB batch budget and one video at a time. Direct Cloudinary media do not need uploading. Source fingerprint is revalidated each request; changes block rather than silently replace a plan. Previously confirmed URLs persist across restart. Unknown upload outcomes still require review; no claim of provider exactly-once behavior.
- Progress returns `readyForPlanning`, proposed slots for that one row, and `publishingEnabled=false`. Slots are proposals only; not reservations, no job is scheduled. Old approved posts, jobs, and Sheet cells remain untouched. Cache is scoped to this new preparation service and not used by Threads or legacy media workers.
- Pure helper accepts multi-permalink result only if every expected part has a distinct verified PUBLISHED receipt; joins URLs with newline, refuses cell overflow. It is **not wired to Sheets writeback**.

## Still required before LIVE

1. Transactional child Post + approval + job creation; recheck parent, media snapshots, all account slots, and prevent legacy planner or other manual paths from scheduling the same parent. Wire existing bulk-run audit/authorization, pause/recovery and worker claims to each part. One row must map to many jobs, without introducing duplicate parent mappings.
2. Integrate prepare batches into Start worker with bounded progress and failure handling; support new rows not already imported and configured Drive roots. Current endpoint only handles an existing uniquely linked import. Need durable conversion recovery after unknown provider outcome.
3. Aggregate confirmed PUBLISHED results into I, preserve G/H/F/L, handle conflicts and restart/reconciliation. Threads currently expects one Facebook permalink in I and must be made compatible with a multiline value, including row hashes, before LIVE. Decide and test partial completion behavior.
4. Controlled migration V58 on staging, cloned DB integration tests, regressions for old Fanpage/Threads, real provider tests and actual LIVE acceptance. Existing automatic deploy deliberately refuses new migration. Do not bypass it.

## Verification

Local JDK 21 pure checks: 20 planner + 24 preparation rules PASS. Java 25 Maven and PostgreSQL unavailable locally. CI runs these checks, synthetic PostgreSQL fixture for additive schema constraints and a full Maven package. Fixture does not exercise Spring service, provider calls or full Flyway upgrade; those remain unverified. No production credentials are used.
