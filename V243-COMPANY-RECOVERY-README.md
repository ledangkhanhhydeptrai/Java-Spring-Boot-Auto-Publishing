# V243 Company Sheet Recovery (schema V78 unchanged)

Base: user's SocialHub-V243-Company-Current.zip.

Changes:
- Header validation accepts equivalent Unicode spacing but never a different label/column.
- Discovery logs source, row, HTTP and fixed reason; does not log values, URL or credentials.
- Dispatch reports actual scan blocker instead of WAIT_FULL_SCAN. All scan readiness, exact-row,
  quota, account and priority guards remain unchanged.
- Explicit paused-to-live transition wakes a failed scan without clearing its error count.
- Explicit resume rechecks existing REVIEW receipts for mapped PUBLISHED jobs/tasks only.
  No post/job creation or actual publishing retry is performed by this requeue.
- Writeback logs safe reasons and preserves existing fingerprint/formula/receipt checks.

IMPORTANT DEPLOY ORDER:
The existing Auto CD guard blocks deployment while any receipt is not WRITTEN.
Keep source paused. Correct Sheet M1 to `Thời gian đăng` (after confirming it is the
correct result column, not a shifted schema). Use the separate UI patch first to
invoke the existing per-row writeback endpoint for row 6. Check actual G/L/M and
DB receipt WRITTEN, then run company_sheet_idle before backend push. Do not mark
WRITTEN manually or bypass the guard. If still REVIEW, investigate source content,
formula, link/time or permissions; no republish.

Backend: extract at root containing pom.xml.
mvn clean test "-Dtest=CompanySheetRecoveryTest"
mvn clean package -DskipTests

Verification in author environment: Java 21 pure-rule smoke 27/27 using actual
CompanySheetRows, ReceiptRules, DiscoveryRules and original media/group utility source.
No full Maven Java 25, PostgreSQL, Google or Meta integration test here.
No migration, no database reset, no CI/CD modification.
