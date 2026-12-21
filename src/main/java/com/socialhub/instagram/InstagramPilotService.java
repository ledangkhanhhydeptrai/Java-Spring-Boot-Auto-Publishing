package com.socialhub.instagram;

import com.socialhub.media.drive.DriveTokenCipher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
public class InstagramPilotService {
    private static final String PURPOSE = "instagram-pilot";
    private static final String SOURCE_SQL = """
        SELECT p.id,p.content,pm.public_url,pm.media_type
        FROM posts p JOIN post_media pm ON pm.post_id=p.id
        WHERE p.workspace_id=? AND p.status='READY'
          AND pm.public_url IS NOT NULL
          AND pm.media_type IN ('IMAGE','VIDEO')
          AND (SELECT count(*) FROM post_media x WHERE x.post_id=p.id)=1
          AND NOT EXISTS (SELECT 1 FROM company_sheet_draft_rows d
                          WHERE d.post_id=p.id AND d.hold_reason IS NOT NULL
                            AND d.hold_reason<>'')
        """;

    public record Account(UUID id, String username, String state, OffsetDateTime expiresAt) {}
    private record Credentials(UUID id, String externalId, String token) {
        @Override public String toString() { return "Credentials[redacted]"; }
    }
    public record Candidate(UUID id, String caption, String mediaUrl, String mediaType) {}
    public record Job(UUID id, UUID accountId, String account, UUID postId, String caption, String mediaUrl,
                      String mediaType, String state, String externalId, String permalink, String detail,
                      OffsetDateTime updatedAt) {}
    private record Stored(Job job, String container) {}
    public record Snapshot(boolean configured, boolean publishingEnabled, List<Account> accounts,
                           List<Candidate> candidates, List<Job> jobs) {}

    private final JdbcTemplate db;
    private final InstagramSettings settings;
    private final InstagramGraph graph;

    InstagramPilotService(JdbcTemplate db, InstagramSettings settings, InstagramGraph graph) {
        this.db = db;
        this.settings = settings;
        this.graph = graph;
    }

    @Transactional
    public void saveAccount(UUID ws, InstagramGraph.Authorized auth) {
        db.update("""
            INSERT INTO instagram_accounts(workspace_id,external_id,username,state)
            VALUES (?,?,?,'DISCONNECTED') ON CONFLICT(workspace_id,external_id) DO NOTHING
            """, ws, auth.externalId(), auth.username());
        UUID id = db.queryForObject("""
            SELECT id FROM instagram_accounts WHERE workspace_id=? AND external_id=? FOR UPDATE
            """, UUID.class, ws, auth.externalId());
        if (id == null) throw new IllegalStateException("Account unavailable");
        String cipher = new DriveTokenCipher(settings.tokenKey).seal(auth.token(), ws, id, PURPOSE);
        db.update("""
            UPDATE instagram_accounts SET username=?,token_cipher=?,expires_at=now()+make_interval(secs=>?),
              state=CASE WHEN state='HOLD' THEN 'HOLD' ELSE 'CONNECTED' END,updated_at=now()
            WHERE workspace_id=? AND id=?
            """, auth.username(), cipher, auth.expiresIn(), ws, id);
    }

    public Snapshot snapshot(UUID ws) {
        if (!settings.configured()) return new Snapshot(false, false, List.of(), List.of(), List.of());
        List<Account> accounts = db.query("""
            SELECT id,username,CASE WHEN state='CONNECTED' AND (expires_at IS NULL OR expires_at<=now())
              THEN 'EXPIRED' ELSE state END AS state,expires_at
            FROM instagram_accounts WHERE workspace_id=? ORDER BY username
            """, (rs,n) -> new Account(rs.getObject("id",UUID.class), rs.getString("username"),
                rs.getString("state"), rs.getObject("expires_at",OffsetDateTime.class)), ws);
        return new Snapshot(true, settings.publishEnabled, accounts,
            db.query(SOURCE_SQL + " ORDER BY p.created_at DESC LIMIT 200", (rs,n) -> candidate(rs), ws)
                    .stream().filter(this::validCandidate).toList(),
            readJobs(ws, null).stream().map(Stored::job).toList());
    }

    private static Candidate candidate(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Candidate(rs.getObject("id", UUID.class), rs.getString("content"),
                rs.getString("public_url"), rs.getString("media_type"));
    }
    private boolean validCandidate(Candidate p) {
        return p.caption() != null && p.caption().codePointCount(0,p.caption().length()) <= 2200
                && settings.allowedMedia(p.mediaUrl());
    }
    private Candidate source(UUID ws, UUID post) {
        return db.query(SOURCE_SQL + " AND p.id=?", (rs,n) -> candidate(rs), ws, post).stream()
                .filter(this::validCandidate).findFirst().orElseThrow(() -> conflict("Bài không còn READY, đang giữ hoặc media chưa hợp lệ"));
    }

    private Credentials credentials(UUID ws, UUID account) {
        return db.query("""
            SELECT id,external_id,token_cipher FROM instagram_accounts
            WHERE workspace_id=? AND id=? AND state='CONNECTED' AND expires_at>now()
                AND token_cipher IS NOT NULL
            """, (rs,n) -> new Credentials(rs.getObject("id", UUID.class), rs.getString("external_id"),
                    new DriveTokenCipher(settings.tokenKey).open(rs.getString("token_cipher"),ws,account,PURPOSE)), ws, account)
                .stream().findFirst().orElseThrow(() -> conflict("Tài khoản Instagram không sẵn sàng"));
    }

    // No transaction may span the provider call. Persist the irreversible transition first.
    public Job prepare(UUID ws, UUID account, UUID post) {
        settings.require(true);
        Candidate candidate = source(ws,post);
        UUID job = UUID.randomUUID();
        try {
            int inserted=db.update("""
                INSERT INTO instagram_pilot_jobs(id,workspace_id,account_id,post_id,caption,media_url,media_type,state)
                SELECT ?,?,?,?,?,?,?,'PREPARING' FROM (SELECT id FROM instagram_accounts
                WHERE id=? AND workspace_id=? AND state='CONNECTED' AND expires_at>now() FOR UPDATE) allowed
                """,job,ws,account,post,candidate.caption(),candidate.mediaUrl(),candidate.mediaType(),account,ws);
            if (inserted!=1) throw conflict("Tài khoản Instagram không sẵn sàng");
        } catch (DataIntegrityViolationException ex) {
            throw conflict("Bài đã có job hoặc tài khoản còn job chưa kết thúc");
        }
        try {
            Credentials credential = credentials(ws,account);
            String container = graph.create(credential.externalId(),credential.token(),candidate.caption(),candidate.mediaType(),candidate.mediaUrl());
            db.update("""
                UPDATE instagram_pilot_jobs SET container_id=?,state='CONTAINER_CREATED',updated_at=now()
                WHERE workspace_id=? AND id=? AND state='PREPARING'
                """,container,ws,job);
        } catch (RuntimeException ex) {
            handleFailure(ws,account,ex);
            // create only creates a container, never a public post. No retry in pilot.
            transition(ws,job,"PREPARING","FAILED",safeDetail(ex));
        }
        return one(ws,job).job();
    }

    public Job check(UUID ws, UUID jobId) {
        settings.require(true);
        Stored stored = one(ws,jobId);
        Job job = stored.job();
        if ("PUBLISHED".equals(job.state()) && job.permalink()==null) {
            return link(ws,job);
        }
        if (!"CONTAINER_CREATED".equals(job.state())) return job;
        Credentials c = credentials(ws,job.accountId());
        try {
            String status=graph.status(stored.container(),c.token());
            if ("FINISHED".equals(status)) transition(ws,jobId,"CONTAINER_CREATED","READY",null);
            else if ("ERROR".equals(status)||"EXPIRED".equals(status))
                transition(ws,jobId,"CONTAINER_CREATED","FAILED","Instagram container " + status);
            else if ("PUBLISHED".equals(status))
                transition(ws,jobId,"CONTAINER_CREATED","NEEDS_REVIEW","Container unexpectedly reports PUBLISHED");
            else db.update("""
                UPDATE instagram_pilot_jobs SET detail='Instagram media is not ready',updated_at=now()
                WHERE workspace_id=? AND id=? AND state='CONTAINER_CREATED'
                """,ws,jobId);
        } catch (RuntimeException ex) {
            handleFailure(ws,job.accountId(),ex);
            throw conflict("Chưa đọc được trạng thái container; không đăng lại");
        }
        return one(ws,jobId).job();
    }

    public Job publish(UUID ws, UUID jobId) {
        settings.require(true);
        Stored stored=one(ws,jobId);
        Job job=stored.job();
        if (!"READY".equals(job.state())) throw conflict("Job chưa sẵn sàng hoặc đã gửi trước đó");
        Candidate now=source(ws,job.postId());
        if (!now.caption().equals(job.caption()) || !now.mediaUrl().equals(job.mediaUrl()) || !now.mediaType().equals(job.mediaType()))
            throw conflict("Nội dung đã thay đổi; không gửi bản cũ");
        Credentials c=credentials(ws,job.accountId());
        if (db.update("""
            UPDATE instagram_pilot_jobs j SET state='PUBLISHING',detail=NULL,updated_at=now()
            WHERE j.workspace_id=? AND j.id=? AND j.state='READY'
              AND EXISTS(SELECT 1 FROM instagram_accounts a WHERE a.id=j.account_id
                AND a.state='CONNECTED' AND a.expires_at>now())
            """,ws,jobId)!=1) throw conflict("Job đã được xử lý hoặc tài khoản đã bị giữ");
        String external;
        try {
            external=graph.publish(c.externalId(),stored.container(),c.token());
        } catch (RuntimeException ex) {
            handleFailure(ws,job.accountId(),ex);
            transition(ws,jobId,"PUBLISHING","NEEDS_REVIEW",safeDetail(ex));
            return one(ws,jobId).job();
        }
        // Persist remote ID before any optional permalink fetch.
        if (db.update("""
            UPDATE instagram_pilot_jobs SET external_id=?,state='PUBLISHED',detail=NULL,updated_at=now()
            WHERE workspace_id=? AND id=? AND state='PUBLISHING'
            """,external,ws,jobId)!=1) throw conflict("Không xác minh được receipt; không gửi lại");
        return link(ws,one(ws,jobId).job());
    }

    private Job link(UUID ws,Job job) {
        try {
            Credentials c=credentials(ws,job.accountId());
            String permalink=graph.permalink(job.externalId(),c.token());
            db.update("""
                UPDATE instagram_pilot_jobs SET permalink=?,detail=NULL,updated_at=now()
                WHERE workspace_id=? AND id=? AND state='PUBLISHED' AND external_id=?
                """,permalink,ws,job.id(),job.externalId());
        } catch (RuntimeException ex) {
            handleFailure(ws,job.accountId(),ex);
            db.update("""
                UPDATE instagram_pilot_jobs SET detail='Published; permalink not yet verified',updated_at=now()
                WHERE workspace_id=? AND id=? AND state='PUBLISHED' AND permalink IS NULL
                """,ws,job.id());
        }
        return one(ws,job.id()).job();
    }

    @Transactional
    public void disconnect(UUID ws, UUID account) {
        settings.require(false);
        List<UUID> locked=db.queryForList("SELECT id FROM instagram_accounts WHERE workspace_id=? AND id=? FOR UPDATE",UUID.class,ws,account);
        if (locked.isEmpty()) throw conflict("Không tìm thấy tài khoản");
        if (Boolean.TRUE.equals(db.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM instagram_pilot_jobs WHERE account_id=? AND state IN
              ('PREPARING','CONTAINER_CREATED','READY','PUBLISHING','NEEDS_REVIEW'))
            """,Boolean.class,account))) throw conflict("Tài khoản còn job chưa kết thúc; giữ lịch sử để đối soát");
        db.update("""
            UPDATE instagram_accounts SET state=CASE WHEN state='HOLD' THEN 'HOLD' ELSE 'DISCONNECTED' END,
              token_cipher=NULL,expires_at=NULL,updated_at=now() WHERE workspace_id=? AND id=?
            """,ws,account);
    }

    private void handleFailure(UUID ws, UUID account, RuntimeException ex) {
        if (ex instanceof InstagramGraph.ProviderError error && error.holdAccount()) {
            db.update("UPDATE instagram_accounts SET state='HOLD',updated_at=now() WHERE workspace_id=? AND id=?",ws,account);
        }
    }
    private static String safeDetail(RuntimeException ex) {
        return ex instanceof InstagramGraph.ProviderError ? ex.getMessage() : "Instagram result unavailable; no automatic retry";
    }
    private void transition(UUID ws,UUID id,String from,String to,String detail) {
        db.update("UPDATE instagram_pilot_jobs SET state=?,detail=?,updated_at=now() WHERE workspace_id=? AND id=? AND state=?",
                to,detail,ws,id,from);
    }
    private Stored one(UUID ws,UUID id) {
        return readJobs(ws,id).stream().findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,"Instagram job not found"));
    }
    private List<Stored> readJobs(UUID ws,UUID id) {
        String sql="""
            SELECT j.*,a.username FROM instagram_pilot_jobs j JOIN instagram_accounts a
              ON a.workspace_id=j.workspace_id AND a.id=j.account_id WHERE j.workspace_id=?
            """;
        return db.query(sql+(id==null?" ORDER BY j.created_at DESC LIMIT 100":" AND j.id=?"),(rs,n)->new Stored(
                new Job(rs.getObject("id",UUID.class),rs.getObject("account_id",UUID.class),rs.getString("username"),
                    rs.getObject("post_id",UUID.class),rs.getString("caption"),rs.getString("media_url"),
                    rs.getString("media_type"),rs.getString("state"),rs.getString("external_id"),
                    rs.getString("permalink"),rs.getString("detail"),rs.getObject("updated_at",OffsetDateTime.class)),
                rs.getString("container_id")),id==null?new Object[]{ws}:new Object[]{ws,id});
    }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT,message); }
}
