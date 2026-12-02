# Fanpage — Excel/Drive multi-media integration candidate

Apply on `feature/fanpage-multi-media` after commit 42696c3. This is a no-deploy verification branch, not permission to publish or to modify the staging database.

## Scope
The existing Fanpage Start flow prepares mixed/oversized image groups and Drive media from the mapped Excel row, retains the original Post and media for Threads, creates individually approved child Posts/jobs transactionally, and uses the existing Fanpage bulk-run worker and claim guard. Up to ten images per part; each video is a separate part. Actual scheduled jobs consume the configured Page gap and daily budget, including existing jobs. Original source fingerprints exclude G/H/I/L. The confirmed link writer collects verified, distinct child receipts in part order, writes newline-separated links in I only once all parts are PUBLISHED, and updates canonical G without overwriting unrelated columns. Existing I conflicts require review. Legacy single-part handling remains available. Drive conversion uses existing format/size/count/permission limits, persistent V58 cache, and authorized source roots.

## Deployment conditions (not commands to run now)
V58 stays unchanged; V59 is additive. Both must be applied through the controlled, backed-up migration release procedure, not the normal idle-only JAR swap. Check against a staging database clone and verify the old jobs, mappings, permissions, and maintenance drain before approving the release. Do not merge main before that procedure is ready. The new path is disabled by default. After the migrations and full verification, activation requires the existing Fanpage and writeback gates plus these explicit opt-ins:

```properties
app.facebook.sheet-run.multi-media-preview-enabled=true
app.facebook.sheet-run.multi-media-preparation-enabled=true
app.facebook.sheet-run.multi-media-live-enabled=true
# Enable only for approved sheet sources in the authorized workspace:
app.facebook.sheet-run.multi-media-sheet-drive-roots-enabled=true
```
Existing Drive center configuration and workspace scope still apply. Do not broaden access to private or unapproved files. No frontend or Threads publisher/scheduler changes. Shared status parsing and writeback changes require regression verification. No new Group feature.

## Verification
Local pure Java checks: grouping 20, preparation 24, receipt compatibility 25, dispatch source/schedule 18 (87 total). Changed Java source parsed with javac; this is not dependency/type checking. CI builds with Java 25 and runs the V58/V59 synthetic PostgreSQL fixture. Actual migration on a production-like clone, Spring startup, live API calls, and full publishing/writeback are not yet verified. Do not enable live mode solely on the basis of the pure tests. The fixture checks mapping invariants, not the full worker transaction. Existing V58/V59 schema is required even with feature flags off, since the parent reservation and confirmed receipt queries use it.

Expected for the 400 existing rows with five images and three videos: four child jobs per eligible row (1,600 if all qualify), scheduled over the configured daily budget. This is a planning expectation, not a live result. Provider errors, source edits, unavailable media or missing authorization block progress without automatic repost of confirmed children. The existing worker handles uncertain provider outcomes under its existing review policy.
