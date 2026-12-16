# SocialHub V243 – Phase 6A: Progress & Receipt Preflight (Threads)

Requires Phase 1, 2, 3, 4A, 5A already applied. Additive patch: no existing files replaced,
no new migration (V71 remains latest), no publishing calls, no Sheet writes, no new worker.
Do not deploy this as a complete LIVE multi-brand release.

## Endpoints
Admin access required. Prefix `/api/workspaces/{workspaceId}/google-sheets/company`.
- GET `/progress`: DB-only snapshot of company sources and Threads accounts. Per-source
  counts are imported/bound rows, not all live Sheet rows; a tombstone or ambiguous job is
  REVIEW. Per-account counts are jobs (not unique source rows); not global quota counters.
  PUBLISHED indicates stored DB receipt fields, not Google Sheets writeback confirmation.
  Discovery state reflects persisted configuration/lease, not a runtime worker health check.
- GET `/sources/{sourceId}/rows/{row}/receipt-preview`: exact workspace/source/row,
  exactly one Threads job with PUBLISHED and receipt evidence. Resolve tab GID, check A:Y
  header and live row fingerprint; reject changed source, unexpected/ambiguous receipt,
  conflicting L/M, and revoked approval. Proposes G=Hoàn thành, L=permalink, M=actual
  published time in Asia/Ho_Chi_Minh (dd/MM/yyyy HH:mm:ss).
  Already matching result returns ALREADY_WRITTEN. READY means a proposed change only.
  FORMATTED_VALUE cannot prove cells are formula-free. A real writer must validate formulas
  and handle concurrent edits/reconciliation before committing. Preview never writes.
- Both endpoints explicitly return dispatchIntegrated/writebackIntegrated=false as applicable.

Pause configuration and discovery controls remain as in Phase 2/5A; no live job pause yet.

## Validation
- Four new Java classes compiled with Java 21 against Spring jars from supplied backend,
  actual parser/previous patch classes and compile-only AccessService/Sheets reader stubs.
- 20 pure receipt rule checks passed using a synthetic Cloudinary image row.
- No full Maven build, no PostgreSQL query execution, no Google API or Meta integration test.
- Local build: `mvn clean package -DskipTests`
- Unit test: `mvn "-Dtest=CompanySheetReceiptRulesTest" test`

## Remaining work before LIVE
Real job dispatch and shared quota enforcement, source row revalidation at publish time,
writeback worker + audit/reconciliation + failure handling, actual pause/resume with in-flight
job semantics, Fanpage/Group, integration tests and FE. No CI/CD or VoxPay changes.
