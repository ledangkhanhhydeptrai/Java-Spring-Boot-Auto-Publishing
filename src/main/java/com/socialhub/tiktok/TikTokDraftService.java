package com.socialhub.tiktok;

import com.socialhub.media.drive.DriveTokenCipher;
import org.springframework.http.HttpStatus;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.socialhub.common.ApiException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class TikTokDraftService {
    private static final Logger LOG = LoggerFactory.getLogger(TikTokDraftService.class);
    // Distinguish a locally closed send from a provider-confirmed FAILED state.
    private static final String LOCAL_EXPIRED = "LOCAL_UPLOAD_EXPIRED_UNSENT: ";
    private static final String LOCAL_PRECHECK = "LOCAL_UPLOAD_PRECHECK_REJECTED: ";

    public record Account(UUID id, String displayName, String state, OffsetDateTime expiresAt, String detail,
                          boolean publishScopeGranted) {
    }

    public record Job(UUID id, UUID accountId, String account, String fileName, long fileSize, String state,
                      boolean canCheck, String detail, OffsetDateTime updatedAt, String publishMode) {
        // Preserve the existing draft safety fixture constructor.
        public Job(UUID id, UUID accountId, String account, String fileName, long fileSize, String state,
                   boolean canCheck, String detail, OffsetDateTime updatedAt) {
            this(id,accountId,account,fileName,fileSize,state,canCheck,detail,updatedAt,"INBOX");
        }
    }

    public record Snapshot(boolean configured, boolean uploadEnabled, long maxBytes, List<Account> accounts,
                           List<Job> jobs, boolean directPostEnabled) {
    }

    private record StoredAccount(UUID id, String openId, String state, String accessCipher, String refreshCipher,
                                 OffsetDateTime accessExpires, OffsetDateTime refreshExpires) {
        @Override
        public String toString() {
            return "StoredAccount[redacted]";
        }
    }

    private record StoredJob(Job view, String publishId, boolean expiryAgeReached) {
    }

    private record Reservation(
            UUID id,
            String token,
            TikTokApi.CreatorInfo creator) {

        @Override
        public String toString() {
            return "Reservation[redacted]";
        }
    }

    private final JdbcTemplate db;
    private final TikTokSettings settings;
    private final TikTokApi api;
    private final TransactionTemplate tx;

    TikTokDraftService(JdbcTemplate db, TikTokSettings settings, TikTokApi api, PlatformTransactionManager manager) {
        this.db = db;
        this.settings = settings;
        this.api = api;
        this.tx = new TransactionTemplate(manager);
    }

    void saveAccount(UUID ws, TikTokApi.Tokens tokens, TikTokApi.Profile profile) {
        settings.require(false);
        if (!tokens.openId().equals(profile.openId())) throw conflict("Sai tài khoản TikTok");
        tx.executeWithoutResult(status -> {
            db.update("""
                    INSERT INTO tiktok_accounts(workspace_id,client_key,open_id,display_name,state)
                    VALUES (?,?,?,?,'DISCONNECTED') ON CONFLICT(client_key,open_id) DO NOTHING
                    """, ws, settings.clientKey, tokens.openId(), profile.displayName());
            List<UUID> ids = db.queryForList("""
                    SELECT id FROM tiktok_accounts WHERE workspace_id=? AND client_key=? AND open_id=? FOR UPDATE
                    """, UUID.class, ws, settings.clientKey, tokens.openId());
            if (ids.isEmpty()) throw conflict("Tài khoản đã liên kết workspace khác");
            UUID id = ids.get(0);
            expireInflight(ws, id);
            ensureNotSending(ws, id);
            boolean restricted = Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM tiktok_accounts WHERE workspace_id=? AND id=?
                        AND posting_restricted=true)
                    """, Boolean.class, ws, id));
            writeTokens(ws, id, tokens);
            if (restricted) hold(ws, id, "spam_risk_user_banned_from_posting");
            db.update("UPDATE tiktok_accounts SET display_name=? WHERE workspace_id=? AND id=?", profile.displayName(), ws, id);
        });
    }

    private boolean hasPublishScope(UUID ws, UUID account) {
        return Boolean.TRUE.equals(db.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1
                            FROM tiktok_accounts
                            WHERE workspace_id = ?
                              AND id = ?
                              AND client_key = ?
                              AND state = 'CONNECTED'
                              AND publish_scope_granted = true
                              AND posting_restricted = false
                        )
                        """,
                Boolean.class,
                ws,
                account,
                settings.clientKey));
    }

    public TikTokApi.CreatorInfo creatorInfo(
            UUID ws,
            UUID accountId) {

        settings.requireDirectPost();

        TikTokApi.CreatorInfo creator = tx.execute(status -> {
            StoredAccount account = lockedAccount(ws, accountId);

            expireInflight(ws, accountId);
            ensureNotSending(ws, accountId);

            String token = usableToken(ws, account);

            if (token == null || !hasPublishScope(ws, accountId)) {
                return null;
            }

            try {
                return api.creatorInfo(token);
            } catch (TikTokApi.ProviderError ex) {
                if (ex.postingHold()) {
                    hold(ws, accountId, ex.code);
                }
                return null;
            }
        });

        if (creator == null) {
            throw conflict(
                    "Không thể lấy thông tin Creator. "
                            + "Kiểm tra kết nối và quyền video.publish");
        }

        // Only private viewing is available in this explicitly scoped pilot.
        if (!creator.privacyOptions().contains("SELF_ONLY"))
            throw conflict("Tài khoản không hỗ trợ quyền riêng tư Chỉ mình tôi trong pilot.");
        return new TikTokApi.CreatorInfo(creator.nickname(), List.of("SELF_ONLY"),
                creator.commentDisabled(), creator.duetDisabled(), creator.stitchDisabled(), creator.maxVideoDurationSeconds());
    }

    static void validateDirectOptions(
            TikTokApi.CreatorInfo creator,
            TikTokApi.DirectPostOptions options) {

        if (creator == null
                || options == null
                || options.title() == null
                || options.title().length() > 2200
                || !"SELF_ONLY".equals(options.privacyLevel())
                || !creator.privacyOptions().contains(
                options.privacyLevel())
                || (creator.commentDisabled()
                && !options.disableComment())
                || (creator.duetDisabled()
                && !options.disableDuet())
                || (creator.stitchDisabled()
                && !options.disableStitch())
                || (options.brandContent()
                && "SELF_ONLY".equals(
                options.privacyLevel()))) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Tùy chọn đăng không phù hợp với tài khoản TikTok");
        }
    }

    public Snapshot snapshot(UUID ws) {
        if (!settings.configured()) return new Snapshot(false, false, TikTokSettings.MAX_BYTES, List.of(), List.of(), false);
        List<Account> accounts = db.query("""
                SELECT id,display_name,CASE WHEN state='CONNECTED' AND refresh_expires_at<=now()
                    THEN 'EXPIRED' ELSE state END AS state,access_expires_at,detail,publish_scope_granted
                FROM tiktok_accounts WHERE workspace_id=? AND client_key=? ORDER BY display_name
                """, (rs, n) -> new Account(rs.getObject("id", UUID.class), rs.getString("display_name"),
                rs.getString("state"), rs.getObject("access_expires_at", OffsetDateTime.class), rs.getString("detail"), rs.getBoolean("publish_scope_granted")), ws, settings.clientKey);
        return new Snapshot(true, settings.uploadEnabled, TikTokSettings.MAX_BYTES, accounts,
                jobs(ws, null).stream().map(StoredJob::view).toList(), settings.directPostAvailable());
    }

    /**
     * The reservation is committed before any draft-init request. Neither network errors
     * nor a UI timeout trigger another upload. A digest is unique for that account.
     */

    public TikTokMediaValidator.Metadata preflight(MultipartFile file) {
        settings.requireDirectPost();
        return inspectDirectVideo(readVideo(file));
    }

    private static TikTokMediaValidator.Metadata inspectDirectVideo(byte[] bytes) {
        try {
            return TikTokMediaValidator.inspect(bytes);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
    }

    public Job upload(
            UUID ws,
            UUID account,
            MultipartFile file,
            boolean consent) {

        return submit(ws, account, file, consent, null, null);
    }

    public Job directPost(
            UUID ws,
            UUID account,
            MultipartFile file,
            boolean consent,
            TikTokApi.DirectPostOptions options,
            String expectedNickname) {

        settings.requireDirectPost();

        if (options == null || expectedNickname == null || expectedNickname.isBlank() || expectedNickname.length()>255) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Thiếu tùy chọn Direct Post");
        }

        return submit(ws, account, file, consent, options, expectedNickname);
    }

    private Job submit(
            UUID ws,
            UUID account,
            MultipartFile file,
            boolean consent,
            TikTokApi.DirectPostOptions options,
            String expectedNickname) {

        boolean direct = options != null;

        if (direct) {
            settings.requireDirectPost();
        } else {
            settings.require(true);
        }

        if (!consent) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Cần xác nhận trước khi gửi video TikTok");
        }

        byte[] bytes = readVideo(file);
        // Server-side revalidation before DB reservation or provider calls.
        TikTokMediaValidator.Metadata metadata = direct ? inspectDirectVideo(bytes) : null;
        String name = safeName(file.getOriginalFilename());
        String digest = sha256(bytes);

        Reservation reservation = tx.execute(status -> {
            StoredAccount row = lockedAccount(ws, account);

            expireInflight(ws, account);
            ensureNotSending(ws, account);

            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(
                        SELECT 1
                        FROM tiktok_draft_jobs
                        WHERE account_id=?
                          AND state='NEEDS_REVIEW'
                    )
                    """, Boolean.class, account))) {

                throw conflict(
                        "Có lượt gửi chưa đối soát; không gửi video mới");
            }

            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(
                        SELECT 1
                        FROM tiktok_draft_jobs
                        WHERE account_id=?
                          AND file_sha256=?
                    )
                    """, Boolean.class, account, digest))) {

                throw conflict(
                        "Video này đã có lịch sử gửi; kiểm tra trạng thái cũ");
            }

            Long count = db.queryForObject("""
                    SELECT count(*)
                    FROM tiktok_draft_jobs
                    WHERE account_id=?
                      AND created_at > now() - interval '24 hours'
                    """, Long.class, account);

            if (count == null || count >= 5) {
                throw conflict(
                        "Đã đạt giới hạn thử nghiệm 5 lượt gửi trong 24 giờ");
            }

            String token = usableToken(ws, row);

            if (token == null) {
                return null;
            }

            TikTokApi.CreatorInfo creator = null;

            if (direct) {
                if (!hasPublishScope(ws, account)) {
                    return null;
                }

                try {
                    creator = api.creatorInfo(token);
                } catch (TikTokApi.ProviderError ex) {
                    if (ex.postingHold()) {
                        hold(ws, account, ex.code);
                    }
                    return null;
                }

                // Revalidate fresh creator settings and displayed identity before
                // durable reservation, so a rejected option never creates a job.
                if (!creator.nickname().equals(expectedNickname))
                    throw conflict("Thông tin Creator đã đổi. Đọc lại và xác nhận tài khoản.");
                validateDirectOptions(creator, options);
                validateVideoDuration(
                        bytes,
                        creator.maxVideoDurationSeconds());
                if (metadata == null || metadata.durationSeconds() > creator.maxVideoDurationSeconds())
                    throw new ApiException(HttpStatus.BAD_REQUEST,
                            "Video vượt quá thời lượng TikTok cho phép: " + creator.maxVideoDurationSeconds() + " giây");
            }

            UUID job = UUID.randomUUID();

            db.update("""
                            INSERT INTO tiktok_draft_jobs(
                                id,
                                workspace_id,
                                account_id,
                                file_name,
                                file_sha256,
                                file_size,
                                state,
                                publish_mode
                            )
                            VALUES (?,?,?,?,?,?,'INITIALIZING',?)
                            """,
                    job,
                    ws,
                    account,
                    name,
                    digest,
                    bytes.length,
                    direct ? "DIRECT_POST" : "INBOX");

            return new Reservation(job, token, creator);
        });

        if (reservation == null) {
            throw conflict(
                    "Kết nối hoặc quyền TikTok không sẵn sàng");
        }

        UUID job = reservation.id();
        String phase = "INIT";

        try {
            TikTokApi.Init init;

            if (direct) {
                init = api.initializeDirect(
                        reservation.token(),
                        bytes.length,
                        reservation.creator(),
                        options);
            } else {
                init = api.initialize(
                        reservation.token(),
                        bytes.length);
            }

            phase = "PERSIST_RECEIPT";

            if (db.update("""
                            UPDATE tiktok_draft_jobs
                            SET state='UPLOADING',
                                publish_id=?,
                                updated_at=now()
                            WHERE workspace_id=?
                              AND id=?
                              AND state='INITIALIZING'
                            """,
                    init.publishId(),
                    ws,
                    job) != 1) {

                throw new IllegalStateException(
                        "Receipt not committed");
            }

            phase = "PUT";

            api.upload(
                    TikTokApi.uploadUri(init.uploadUrl()),
                    bytes);

            LOG.info(
                    "[TIKTOK UPLOAD] jobId={} mode={} phase=PUT_ACCEPTED bytes={}",
                    job,
                    direct ? "DIRECT_POST" : "INBOX",
                    bytes.length);

            phase = "STORE_ACCEPTED";

            transition(
                    ws,
                    job,
                    "UPLOADING",
                    "PROCESSING",
                    null);

        } catch (TikTokApi.ProviderError ex) {

            LOG.warn(
                    "[TIKTOK UPLOAD] jobId={} phase={} http={} code={}",
                    job,
                    phase,
                    ex.status,
                    ex.code);

            if (ex.postingHold()) {
                hold(ws, account, ex.code);
            }

            String current = one(ws, job).view().state();

            if ("INITIALIZING".equals(current)
                    && ex.definiteInitFailure()) {

                transition(
                        ws, job, current,
                        "FAILED", ex.getMessage());

            } else if ("INITIALIZING".equals(current)
                    || "UPLOADING".equals(current)) {

                transition(
                        ws, job, current,
                        "NEEDS_REVIEW", ex.getMessage());
            }

        } catch (RuntimeException ex) {

            String code =
                    ex instanceof TikTokApi.UploadFailure failure
                            ? failure.code
                            : "unexpected_local_failure";

            LOG.warn(
                    "[TIKTOK UPLOAD] jobId={} phase={} code={}",
                    job,
                    phase,
                    code);

            String current = one(ws, job).view().state();

            if ("INITIALIZING".equals(current)
                    || "UPLOADING".equals(current)) {

                transition(
                        ws,
                        job,
                        current,
                        "NEEDS_REVIEW",
                        "Chưa xác nhận kết quả gửi ("
                                + phase + ": " + code
                                + "); không tự gửi lại");
            }
        }

        return one(ws, job).view();
    }


    public Job check(UUID ws, UUID jobId) {
        settings.require(false);
        StoredJob stored = one(ws, jobId);
        return tx.execute(status -> {
            StoredAccount account = lockedAccount(ws, stored.view().accountId());
            expireInflight(ws, account.id());
            ensureNotSending(ws, account.id());
            StoredJob current = one(ws, jobId);
            if (!current.view().canCheck()) return current.view();
            // Read-only provider operation limited to one status query per account per 3 seconds.
            if (Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM tiktok_draft_jobs WHERE account_id=?
                        AND last_checked_at>now()-interval '3 seconds')
                    """, Boolean.class, account.id())))
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "Chờ vài giây trước khi kiểm tra lại");
            String token = usableToken(ws, account);
            if (token == null) return current.view();
            db.update("UPDATE tiktok_draft_jobs SET last_checked_at=now() WHERE workspace_id=? AND id=?", ws, jobId);
            try {
                TikTokApi.Status remote = api.status(token, current.publishId());
                boolean precheckRejected = canClosePrecheck(current.view(), remote);
                boolean locallyExpired = !precheckRejected && canCloseExpired(current.view(), remote, current.expiryAgeReached());
                boolean localClosed = precheckRejected || locallyExpired;
                String next = localClosed ? "FAILED" : checkedState(current.view(), remote);
                String detail = precheckRejected ? localPrecheckDetail(current.view().fileSize())
                        : locallyExpired ? localExpiryDetail(current.view().fileSize()) : checkedDetail(current.view(), remote, next);
                if (hasPrecheckProof(current.view()) && "PROCESSING_UPLOAD".equals(remote.state())
                        && remote.uploadedBytes() == null) detail = current.view().detail();
                if (localClosed && !locallyClosed(current.view().state(), current.view().detail()))
                    LOG.info("[TIKTOK STATUS] jobId={} resolution={} providerState=PROCESSING_UPLOAD uploadedBytes=0",
                            jobId, precheckRejected ? "LOCAL_UPLOAD_PRECHECK_REJECTED" : "LOCAL_UPLOAD_EXPIRED_UNSENT");
                LOG.info("[TIKTOK STATUS] jobId={} providerState={} uploadedBytes={} expectedBytes={} localState={}",
                        jobId, TikTokApi.safeCode(remote.state()), remote.uploadedBytes(), current.view().fileSize(), next);
                transition(ws, jobId, current.view().state(), next, detail);
                if ("FAILED".equals(next) && !localClosed && ("auth_removed".equals(remote.reason()) ||
                        "spam_risk_user_banned_from_posting".equals(remote.reason())))
                    hold(ws, account.id(), remote.reason());
            } catch (TikTokApi.ProviderError ex) {
                if (ex.postingHold()) hold(ws, account.id(), ex.code);
                if (locallyClosed(current.view().state(), current.view().detail()) || hasPrecheckProof(current.view()))
                    LOG.warn("[TIKTOK STATUS] jobId={} localEvidencePreserved=true http={} code={}", jobId, ex.status, ex.code);
                else setDetail(ws, jobId, ex.getMessage() + "; không gửi lại");
            } catch (RuntimeException ex) {
                if (locallyClosed(current.view().state(), current.view().detail()) || hasPrecheckProof(current.view()))
                    LOG.warn("[TIKTOK STATUS] jobId={} localEvidencePreserved=true code=status_unavailable", jobId);
                else setDetail(ws, jobId, "Chưa đọc được trạng thái TikTok; không gửi lại");
            }
            return one(ws, jobId).view();
        });
    }

    static boolean locallyClosed(String state, String detail) {
        return "FAILED".equals(state) && detail != null
                && (detail.startsWith(LOCAL_EXPIRED) || detail.startsWith(LOCAL_PRECHECK));
    }

    static boolean hasPrecheckProof(Job current) {
        // These exact legacy messages are generated only when local URI validation
        // rejects a signed endpoint before HttpClient.send; never match timeout/HTTP errors.
        return "NEEDS_REVIEW".equals(current.state()) &&
                ("Chưa xác nhận kết quả gửi (PUT: unapproved_upload_endpoint); không tự gửi lại".equals(current.detail())
                        || "Chưa xác nhận kết quả gửi (PUT: invalid_upload_uri); không tự gửi lại".equals(current.detail()));
    }

    static boolean canClosePrecheck(Job current, TikTokApi.Status remote) {
        boolean alreadyClosed = "FAILED".equals(current.state()) && current.detail() != null
                && current.detail().startsWith(LOCAL_PRECHECK);
        // The caller holds the account lock, excludes active senders and has fetched
        // a fresh status for the stored receipt. Still not a provider FAILED result.
        return current.canCheck() && (hasPrecheckProof(current) || alreadyClosed)
                && "PROCESSING_UPLOAD".equals(remote.state())
                && remote.uploadedBytes() != null && remote.uploadedBytes().longValue() == 0;
    }

    static String localPrecheckDetail(long size) {
        return LOCAL_PRECHECK + "Backend đã chặn URL trước PUT; TikTok vẫn PROCESSING_UPLOAD, 0 / " + size +
                " byte. Đóng lượt gửi cục bộ, chưa có FAILED từ TikTok. Không gửi lại video này.";
    }

    static boolean canCloseExpired(Job current, TikTokApi.Status remote, boolean expiryAgeReached) {
        // TikTok's signed FILE_UPLOAD URL is issued for one hour. Require a
        // two-hour local job age, no active sender (checked under the account lock),
        // a fresh successful status response and two explicit zero-byte observations.
        // The manual status check, never a worker, may close the local send.
        boolean previousZero = "NEEDS_REVIEW".equals(current.state())
                && current.detail() != null && current.detail().startsWith("PROCESSING_UPLOAD: 0 / " + current.fileSize() + " byte;");
        return expiryAgeReached && current.canCheck()
                && (previousZero || ("FAILED".equals(current.state()) && current.detail() != null && current.detail().startsWith(LOCAL_EXPIRED)))
                && "PROCESSING_UPLOAD".equals(remote.state())
                && remote.uploadedBytes() != null && remote.uploadedBytes().longValue() == 0;
    }

    static String localExpiryDetail(long size) {
        return LOCAL_EXPIRED + "TikTok vẫn PROCESSING_UPLOAD, 0 / " + size +
                " byte; lượt gửi cũ hết hạn tại SocialHub, chưa có FAILED từ TikTok. Không gửi lại video này.";
    }

    static String checkedState(Job current, TikTokApi.Status remote) {
        String next = TikTokApi.localState(remote.state());
        if ("DIRECT_POST".equals(current.publishMode()) && "INBOX".equals(next)) return "NEEDS_REVIEW";
        if ("INBOX".equals(current.state()) && "PROCESSING".equals(next)) return "INBOX";
        if ("PROCESSING".equals(next)) {
            // FILE_UPLOAD is the only supported transfer mode. Incomplete or unreported
            // bytes are not proof of delivery; keep the account's review guard in effect.
            Long received = remote.uploadedBytes();
            if (!"PROCESSING_UPLOAD".equals(remote.state()) || received == null ||
                    received.longValue() != current.fileSize()) return "NEEDS_REVIEW";
        }
        return next;
    }

    static String checkedDetail(Job current, TikTokApi.Status remote, String next) {
        if ("FAILED".equals(next)) return remote.reason();
        if ("INBOX".equals(next) || "PUBLISHED".equals(next)) return null;
        if ("PROCESSING_UPLOAD".equals(remote.state())) {
            Long received = remote.uploadedBytes();
            String amount = received == null || received.longValue() > current.fileSize()
                    ? "chưa xác nhận" : Long.toString(received);
            return "PROCESSING_UPLOAD: " + amount + " / " + current.fileSize() + " byte; "
                    + ("NEEDS_REVIEW".equals(next) ? "chưa đủ bằng chứng; không gửi lại" : "chờ TikTok xử lý");
        }
        return "Trạng thái TikTok chưa nhận diện hoặc không đúng chế độ truyền; không gửi lại";
    }

    public Account disconnect(UUID ws, UUID accountId) {
        settings.require(false);
        return tx.execute(status -> {
            StoredAccount row = lockedAccount(ws, accountId);
            expireInflight(ws, accountId);
            ensureNotSending(ws, accountId);
            String detail = null;
            if (!"DISCONNECTED".equals(row.state())) {
                try {
                    String token = usableToken(ws, row);
                    if (token == null) {
                        if (row.accessCipher() == null) throw new IllegalStateException();
                        token = cipher().open(row.accessCipher(), ws, row.id(), settings.purpose("access"));
                    }
                    api.revoke(token);
                } catch (RuntimeException ex) {
                    // Local access must end even if remote revocation cannot be verified.
                    detail = "Đã xóa token tại SocialHub; hãy gỡ quyền ứng dụng trong TikTok";
                }
                db.update("""
                        UPDATE tiktok_accounts SET state='DISCONNECTED',publish_scope_granted=false,access_cipher=NULL,refresh_cipher=NULL,
                          access_expires_at=NULL,refresh_expires_at=NULL,detail=?,updated_at=now()
                        WHERE workspace_id=? AND id=?
                        """, detail, ws, accountId);
            }
            return snapshot(ws).accounts().stream().filter(a -> a.id().equals(accountId)).findFirst()
                    .orElseThrow(() -> conflict("Không tìm thấy tài khoản"));
        });
    }

    private static void validateVideoDuration(
            byte[] bytes,
            int maxDurationSeconds) {

        ByteBuffer buffer = ByteBuffer.wrap(bytes)
                .order(ByteOrder.BIG_ENDIAN);

        double duration = findMovieDuration(
                buffer, 0, bytes.length, false);

        if (!Double.isFinite(duration)
                || duration <= 0
                || maxDurationSeconds <= 0) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Không xác định được thời lượng video MP4");
        }

        if (duration > maxDurationSeconds) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "Video vượt quá thời lượng TikTok cho phép: "
                            + maxDurationSeconds + " giây");
        }
    }

    private static double findMovieDuration(
            ByteBuffer buffer,
            int start,
            int end,
            boolean insideMovie) {

        int position = start;

        while (end - position >= 8) {
            long size = Integer.toUnsignedLong(
                    buffer.getInt(position));

            int type = buffer.getInt(position + 4);
            int header = 8;

            if (size == 1) {
                if (end - position < 16) {
                    return -1;
                }

                size = buffer.getLong(position + 8);
                header = 16;

            } else if (size == 0) {
                size = end - position;
            }

            if (size < header || size > end - position) {
                return -1;
            }

            int payload = position + header;
            int boxEnd = position + (int) size;

            // moov
            if (type == 0x6D6F6F76 && !insideMovie) {
                return findMovieDuration(
                        buffer, payload, boxEnd, true);
            }

            // mvhd
            if (type == 0x6D766864 && insideMovie) {
                if (boxEnd - payload < 20) {
                    return -1;
                }

                int version = Byte.toUnsignedInt(
                        buffer.get(payload));

                long timescale;
                long duration;

                if (version == 0) {
                    timescale = Integer.toUnsignedLong(
                            buffer.getInt(payload + 12));

                    duration = Integer.toUnsignedLong(
                            buffer.getInt(payload + 16));

                    if (duration == 0xFFFFFFFFL) {
                        return -1;
                    }

                } else if (version == 1) {
                    if (boxEnd - payload < 32) {
                        return -1;
                    }

                    timescale = Integer.toUnsignedLong(
                            buffer.getInt(payload + 20));

                    duration = buffer.getLong(payload + 24);

                } else {
                    return -1;
                }

                if (timescale <= 0 || duration <= 0) {
                    return -1;
                }

                return (double) duration / timescale;
            }

            position = boxEnd;
        }

        return -1;
    }

    private StoredAccount lockedAccount(UUID ws, UUID id) {
        return db.query("""
                        SELECT id,open_id,state,access_cipher,refresh_cipher,access_expires_at,refresh_expires_at
                        FROM tiktok_accounts WHERE workspace_id=? AND id=? AND client_key=? FOR UPDATE
                        """, (rs, n) -> new StoredAccount(rs.getObject("id", UUID.class), rs.getString("open_id"), rs.getString("state"),
                        rs.getString("access_cipher"), rs.getString("refresh_cipher"),
                        rs.getObject("access_expires_at", OffsetDateTime.class), rs.getObject("refresh_expires_at", OffsetDateTime.class)),
                ws, id, settings.clientKey).stream().findFirst().orElseThrow(() -> conflict("Không tìm thấy tài khoản TikTok trong workspace"));
    }

    // Caller holds the account row lock; refresh-token rotation is persisted atomically.
    private String usableToken(UUID ws, StoredAccount row) {
        if (!"CONNECTED".equals(row.state())) return null;
        try {
            OffsetDateTime now = OffsetDateTime.now();
            if (row.refreshExpires() == null || !row.refreshExpires().isAfter(now)) {
                hold(ws, row.id(), "refresh_expired");
                return null;
            }
            if (row.accessExpires() != null && row.accessExpires().isAfter(now.plusMinutes(2)))
                return cipher().open(row.accessCipher(), ws, row.id(), settings.purpose("access"));
            String refresh = cipher().open(row.refreshCipher(), ws, row.id(), settings.purpose("refresh"));
            TikTokApi.Tokens next = api.refresh(refresh);
            if (!row.openId().equals(next.openId())) throw new IllegalStateException("TikTok identity mismatch");
            writeTokens(ws, row.id(), next);
            return next.access();
        } catch (RuntimeException ex) {
            hold(ws, row.id(), "refresh_or_credential_failed");
            return null;
        }
    }

    private DriveTokenCipher cipher() {
        return new DriveTokenCipher(settings.tokenKey);
    }

    private void writeTokens(UUID ws, UUID id, TikTokApi.Tokens tokens) {
        db.update("""
                        UPDATE tiktok_accounts SET access_cipher=?,refresh_cipher=?,access_expires_at=now()+make_interval(secs=>?),
                            refresh_expires_at=now()+make_interval(secs=>?),publish_scope_granted=?,state='CONNECTED',detail=NULL,updated_at=now()
                        WHERE workspace_id=? AND id=? AND client_key=?
                        """, cipher().seal(tokens.access(), ws, id, settings.purpose("access")),
                cipher().seal(tokens.refresh(), ws, id, settings.purpose("refresh")),
                tokens.expires(), tokens.refreshExpires(), tokens.scopes().contains("video.publish"), ws, id, settings.clientKey);
    }

    private void hold(UUID ws, UUID account, String detail) {
        db.update("""
                UPDATE tiktok_accounts SET state='HOLD',detail=?,posting_restricted=(posting_restricted OR ?='spam_risk_user_banned_from_posting'),updated_at=now()
                WHERE workspace_id=? AND id=? AND state='CONNECTED' AND client_key=?
                """, TikTokApi.safeCode(detail), TikTokApi.safeCode(detail), ws, account, settings.clientKey);
    }

    private void expireInflight(UUID ws, UUID account) {
        db.update("""
                UPDATE tiktok_draft_jobs SET state='NEEDS_REVIEW',detail='Lượt gửi bị gián đoạn; không gửi lại',updated_at=now()
                WHERE workspace_id=? AND account_id=? AND state IN ('INITIALIZING','UPLOADING')
                  AND updated_at<now()-interval '10 minutes'
                """, ws, account);
    }

    private void ensureNotSending(UUID ws, UUID account) {
        if (Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM tiktok_draft_jobs WHERE workspace_id=? AND account_id=?
                     AND state IN ('INITIALIZING','UPLOADING'))
                """, Boolean.class, ws, account))) throw conflict("Tài khoản đang gửi một video; vui lòng chờ");
    }

    private List<StoredJob> jobs(UUID ws, UUID id) {
        String sql = """
                SELECT j.id,j.account_id,a.display_name,j.file_name,j.file_size,j.publish_id,j.detail,j.updated_at,j.publish_mode,
                    (j.created_at <= now()-interval '2 hours') AS expiry_age_reached,
                    CASE WHEN j.state IN ('INITIALIZING','UPLOADING') AND j.updated_at<now()-interval '10 minutes'
                      THEN 'NEEDS_REVIEW' ELSE j.state END AS state
                FROM tiktok_draft_jobs j JOIN tiktok_accounts a ON a.id=j.account_id AND a.workspace_id=j.workspace_id
                WHERE j.workspace_id=? AND a.client_key=?
                """;
        Object[] args = id == null ? new Object[]{ws, settings.clientKey} : new Object[]{ws, settings.clientKey, id};
        return db.query(sql + (id == null ? " ORDER BY j.created_at DESC LIMIT 100" : " AND j.id=?"), (rs, n) -> {
            String state = rs.getString("state"), receipt = rs.getString("publish_id"), detail = rs.getString("detail");
            return new StoredJob(new Job(rs.getObject("id", UUID.class), rs.getObject("account_id", UUID.class),
                    rs.getString("display_name"), rs.getString("file_name"), rs.getLong("file_size"), state,
                    receipt != null && (List.of("PROCESSING", "INBOX", "NEEDS_REVIEW").contains(state) || locallyClosed(state, detail)),
                    detail, rs.getObject("updated_at", OffsetDateTime.class), rs.getString("publish_mode")), receipt, rs.getBoolean("expiry_age_reached"));
        }, args);
    }

    private StoredJob one(UUID ws, UUID job) {
        return jobs(ws, job).stream().findFirst().orElseThrow(() -> conflict("Không tìm thấy lượt gửi TikTok"));
    }

    private void transition(UUID ws, UUID job, String from, String to, String detail) {
        db.update("""
                UPDATE tiktok_draft_jobs SET state=?,detail=?,updated_at=now()
                WHERE workspace_id=? AND id=? AND state=?
                """, to, detail, ws, job, from);
    }

    private void setDetail(UUID ws, UUID job, String detail) {
        db.update("UPDATE tiktok_draft_jobs SET detail=?,updated_at=now() WHERE workspace_id=? AND id=?", detail, ws, job);
    }

    static byte[] readVideo(MultipartFile file) {
        if (file == null || file.getSize() < 12 || file.getSize() > TikTokSettings.MAX_BYTES)
            throw new ApiException(HttpStatus.BAD_REQUEST, "Chọn MP4 tối đa 20 MiB");
        try {
            byte[] content = file.getBytes();
            if (!validMp4(content)) throw new ApiException(HttpStatus.BAD_REQUEST, "File không phải MP4 hợp lệ");
            return content;
        } catch (IOException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Không đọc được video");
        }
    }

    static boolean validMp4(byte[] bytes) {
        return bytes.length >= 12 && bytes.length <= TikTokSettings.MAX_BYTES
                && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p';
    }

    static String safeName(String name) {
        if (name == null || name.isBlank()) return "video.mp4";
        String result = name.replace('\\', '/');
        result = result.substring(result.lastIndexOf('/') + 1)
                .replaceAll("[\\p{Cntrl}]", "").strip();
        return result.isEmpty() ? "video.mp4" : result.substring(0, Math.min(255, result.length()));
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }

    private static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }
}
