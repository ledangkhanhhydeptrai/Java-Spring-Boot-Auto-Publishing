# Drive Media Center — phase 1 (isolated pilot)

Base: SocialHub_Backend_Current.zip, 56 existing migrations through V57. This patch only adds files. No existing service, configuration, migration, job, approval, post, or Sheet is changed. No publishing calls. The old GoogleDriveImageService, ExcelImportMediaBatchService, Threads and Fanpage publishers remain untouched.

## Verification before merging
Extract ZIP at Backend repository root on branch `feature/drive-media-center`. Push that branch, then check GitHub Actions **Drive Media Center Verification (no deploy)**. It compiles/runs the planner checks and packages the full backend with the existing Java 25 build command, but has no VPS steps or secrets. Existing test suite is not executed by this workflow. Local planner verification: 30 checks passed using Java 21; actual full Maven build and provider integration not yet performed.

## Runtime configuration — disabled by default
Only after branch build passes and a controlled deployment is approved, enable using the existing staging configuration mechanism. Example (values are placeholders, not actual folder IDs):

```properties
app.media.drive-center.enabled=true
app.media.drive-center.workspace-id=<authorized workspace UUID>
app.media.drive-center.allowed-root-ids=<folder or file ID>,<another root ID>
app.media.drive-center.max-files=100
app.media.drive-center.max-entries=1000
app.media.drive-center.max-depth=10
app.media.drive-center.max-image-mb=10
app.media.drive-center.max-video-mb=50
app.media.drive-center.max-total-mb=250
```

Do not change existing Google credentials or restart manually while jobs are active. Enable Drive API in the credentials' Google Cloud project and grant the service account Viewer access to the intended test folder/files. Existing ADC is used with an independent Drive read-only scope; its access is not guaranteed by Sheets API access. Configure exact authorized roots at runtime, not in Java. Nested children of authorized folders are scanned automatically; unrelated roots require explicit authorization. This pilot is limited to one configured workspace to prevent cross-workspace access using shared server credentials. Use only media permitted to become public, because delivery URLs are public. Cloudinary upload and storage charges may apply. Preview does not upload.

## API (authenticated workspace OWNER/ADMIN)
Use existing authenticated API client or Swagger UI; use HTTPS, do not paste credentials into chat. Prefix `/api/workspaces/{workspaceId}/drive-media`.

1. POST `/preview` body `{"first":"https://drive.google.com/drive/folders/<authorized folder ID>","second":""}`. D/E can contain one URL per line. Response has `preview:true`, `fingerprint`, `items` and `ignored`.
2. POST `/convert` with identical `first` and `second`, the preview `fingerprint`, and `"confirmUpload":true`. This uploads supported files to Cloudinary and returns one delivery URL per media. A changed plan is rejected; rerun preview. No post is scheduled. Direct Cloudinary links are reused without fetching or validating remote availability.
3. To read existing staged Sheet D/E instead, POST `/sheet/{connectionId}/rows/{row}/preview` with `{}`. POST `/sheet/{connectionId}/rows/{row}/convert` with `{"fingerprint":"<preview fingerprint>","confirmUpload":true}`. The input is the last synchronized staging snapshot, not a live Google Sheet read. Check it is current before using.
4. Convert the same small folder twice; verify identical URL per file and `REUSED_CACHE` for the second request in the same process. Compare job counts / current Threads publishing progress and original D/E. No changes should be caused by these endpoints in database or Sheets.

## Scope and limits
- JPG/PNG/WEBP and MP4/MOV with ISO BMFF `ftyp`; unsupported image/video types, shortcuts, missing access, corrupt or changed bytes fail rather than silently omit media. Other known non-media files are reported as ignored. Images and videos are uploaded in original format; no transcoding is implemented. Provider limits may be lower than configured caps. One operation at a time per process. Temporary in-memory download bounded by file cap; very large video/chunked upload is not implemented in this phase.
- Deduplication within a plan by Drive file ID/direct URL, per-process bounded cache, deterministic per-workspace Drive ID/version/checksum/type Cloudinary public ID; existing upload methods use `overwrite=false`. No persistent mapping table, no guarantee that a repeat after restart avoids transferring bytes or that existing old asset IDs are reused. Verify provider behavior during pilot. If an upload fails midway, earlier uploaded assets remain; no partial successful result is returned, and a retry uses same IDs. Cloudinary results are not a database transaction. No automatic publisher integration or batch processing is enabled yet.
- A successful conversion returns a list of URLs; it does not change `post_media`, generate jobs, or update Sheet G/H/I/L. The next phase must connect the center to Fanpage preparation and implement multipart jobs, per-component idempotency, limits, and writeback. Existing Threads and Group flows intentionally remain unchanged; end-to-end live regression still required.
- No new Flyway migration, no changes to CI/CD scripts or guards. If auto deploy blocks because a job is actively processing, do not bypass guard.
