SOCIALHUB V85 — COMPANY SHEET THREADS LONG TEXT
Base: latest supplied backend source + V84 Brand Publish Goals patch.
Scope: Backend only. No change to existing V84 migration, Google Sheet template,
existing posts, account selection, approval, media mapping, or Frontend.

Behaviour:
- Company Sheet Threads caption <= 500 code points: existing publishing path.
- Longer captions: immutable sequence, conservative <= 500 UTF-8 bytes per
  part, prefer whitespace, preserve Unicode grapheme boundaries and all source
  text in DB. First part contains original media; subsequent text replies link
  to the previous confirmed part via reply_to_id.
- Logical job remains PENDING between confirmed parts. A distinct attempt and
  provider receipt exist for each part. Each successful part participates in
  the V84 brand cooldown (at least 10 minutes); existing account and Meta
  quota checks remain. Actual runtime can exceed a brand goal estimate.
- Only final success sets job PUBLISHED, using the root post ID and root
  timestamp for existing G/L/M reconciliation. No partial completion writeback.
- Proven transient pre-publish failures may retry up to 3 attempts per part.
  Ambiguous sends, other failures, and expired processing leases are held for
  review; the generic whole-job review/retry is disabled for multipart jobs.
  Dedicated part-specific manual resolution is not yet implemented.
- Text-only long captions also use reply chains; standalone long text
  attachments are not implemented in this patch.
- No claim to have verified actual Threads API traffic in this environment.

IMPORTANT: REPLY AUTHORIZATION
The existing OAuth flow requests threads_basic and threads_content_publish.
Before creating a long job and again before claim, V85 checks the actual token
via Meta's token debugger for threads_manage_replies, app and account identity.
If absent/unverifiable, state THREADS_REPLY_PERMISSION_REQUIRED; no post sent.
After confirming Meta app approval for the permission, opt in with:
  app.threads.long-text.reply-scope-enabled=true
in the normal staging config, then reconnect only intended accounts through
OAuth and verify scope. This toggle only requests an extra permission; it
cannot grant approval or override a denied token. Default false preserves
current authorization flow for other accounts. Do not log credentials.
Meta may reject the debugger request, even with existing credentials;
verify authorized test account first. No fallback to unchecked sends.

INSTALLATION
1. Start from V84 code already deployed. Commit/snapshot local changes first.
2. Extract archive into backend project root (src directory merges). Review
   git diff and confirm no unrelated changes overwritten. Existing V84
   migration must retain original checksum.
3. Run mvn clean verify or mvn clean package "-Dmaven.test.skip=true" in PS.
4. Pause the brand(s) and wait for all in-flight jobs and receipts to settle.
   V85 migration requires reviewed CI/CD approval; do not bypass checksum,
   idle guards or edit flyway tables. Stage artifact and verify exact SHA.
5. Once approved and deployed, test one authorized long post with media.
   Verify root, replies, unchanged original, and final writeback; then resume.
   A partial or uncertain multipart job blocks future deployments until settled.

READ-ONLY DB DIAGNOSTIC (psql):
SELECT d.source_row_number AS sheet_row,j.id AS job_id,j.status AS job_status,
       lp.part_no,lp.state AS part_state,lp.attempts,
       lp.external_post_id,lp.published_at,j.next_retry_at
FROM company_sheet_draft_rows d
JOIN company_sheet_dispatch_jobs m ON m.source_id=d.source_id
    AND m.source_row_number=d.source_row_number
JOIN publishing_jobs j ON j.id=m.job_id
LEFT JOIN company_sheet_threads_parts lp ON lp.job_id=j.id
WHERE d.source_id='953090e2-8e6d-4fdd-b092-b76d3697c3e1'
ORDER BY d.source_row_number,lp.part_no;

CHECKS COMPLETED LOCALLY
- ECJ Java 25 focused compile of changed classes against existing dependencies.
  Lombok boilerplate expanded solely on separate compile-check copy.
- Executed Unicode / exact text preservation / boundary smoke on Java 21.
- PGlite migration, continuation, retry proof, review blocking, cooldown SQL.
- JUnit tests included; full Maven build, integration/Meta LIVE and actual
  staging deployment NOT performed.
