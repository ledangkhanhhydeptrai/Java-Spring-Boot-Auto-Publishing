package com.socialhub.threads;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** Company Sheet only. One approved original, immutable plan, and one provider publish per claim.
 * No provider request is issued by this class. All mutations run in the publisher's claim/result transactions. */
public final class CompanyThreadsLongText {
    private CompanyThreadsLongText() {}
    static final String SAFE_PROOF = "COMPANY_THREADS_LONG_PART_SAFE_V85";
    public static final String CLAIM = """
        j.status='PENDING' AND j.attempt_count>0 AND j.next_retry_at<=now()
        AND j.external_post_id IS NULL AND j.published_at IS NULL AND j.published_url IS NULL
        AND EXISTS (SELECT 1 FROM company_sheet_threads_parts lp
          WHERE lp.job_id=j.id AND lp.state='PENDING' AND lp.attempts<3
            AND NOT EXISTS (SELECT 1 FROM company_sheet_threads_parts earlier
              WHERE earlier.job_id=j.id AND earlier.part_no<lp.part_no AND earlier.state<>'PUBLISHED'))
        AND NOT EXISTS (SELECT 1 FROM company_sheet_threads_parts lp WHERE lp.job_id=j.id
          AND lp.state IN ('PROCESSING','REVIEW'))
        AND EXISTS (SELECT 1 FROM publishing_attempts pa JOIN company_sheet_threads_parts lp
          ON lp.job_id=pa.publishing_job_id AND lp.attempt_number=pa.attempt_number
          WHERE lp.job_id=j.id AND pa.attempt_number=j.attempt_count AND pa.finished_at IS NOT NULL
            AND ((pa.status='SUCCESS' AND lp.state='PUBLISHED')
              OR (pa.status='FAILED' AND lp.state='PENDING'
                AND pa.error_message='COMPANY_THREADS_LONG_PART_SAFE_V85'
                AND j.last_error='COMPANY_THREADS_LONG_PART_SAFE_V85')))
        """;
    public static final String GUARD = "(" + CLAIM + """
        ) OR (j.status='PROCESSING' AND EXISTS (
          SELECT 1 FROM company_sheet_threads_parts lp WHERE lp.job_id=j.id
          AND lp.state='PROCESSING' AND lp.attempt_number=j.attempt_count
          AND NOT EXISTS (SELECT 1 FROM company_sheet_threads_parts prev
              WHERE prev.job_id=j.id AND prev.part_no<lp.part_no AND prev.state<>'PUBLISHED')))
        """;

    public static boolean requiresParts(String body) {
        return body != null && body.codePointCount(0,body.length())>500;
    }

    /** Use conservative UTF-8 size for long captions; keep legacy short captions unchanged.
     * Prefer whitespace boundaries and keep grapheme clusters intact. No text is dropped. */
    public static List<String> split(String body) {
        if (body==null || body.isBlank() || body.length()>32767) throw new IllegalArgumentException("Invalid long Threads text length");
        if (!requiresParts(body)) return List.of(body);
        List<String> parts=new ArrayList<>();
        BreakIterator clusters=BreakIterator.getCharacterInstance(Locale.ROOT);
        clusters.setText(body);
        int start=0;
        while(start<body.length()) {
            int end=start, preferred=-1, bytes=0;
            for(int next=clusters.following(start);next!=BreakIterator.DONE;next=clusters.next()) {
                int size=body.substring(end,next).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if(bytes+size>500) break;
                bytes+=size;end=next;
                if(Character.isWhitespace(body.codePointBefore(end)) && !body.substring(start,end).isBlank()) preferred=end;
            }
            if(end==start) throw new IllegalArgumentException("Unsupported grapheme");
            if(end<body.length() && preferred>start) end=preferred;
            // Pure whitespace cannot be published by Meta; fail closed instead of losing it.
            String chunk=body.substring(start,end);
            if(chunk.isBlank()) throw new IllegalArgumentException("Unsupported whitespace-only part");
            parts.add(chunk);start=end;
        }
        if(parts.size()<2 || !String.join("",parts).equals(body)) throw new IllegalStateException("Invalid long text plan");
        return List.copyOf(parts);
    }

    public static boolean supported(String body) {
        try { split(body); return true; }
        catch(IllegalArgumentException | IllegalStateException ex) { return false; }
    }
    public static boolean exists(JdbcTemplate db,UUID job) {
        return Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM company_sheet_threads_parts WHERE job_id=?)",Boolean.class,job));
    }
    private record Saved(int no,String body,String state,int tries,String id) {}
    record Part(int no,int total,String body,int tries,String rootId,String previousId) {
        boolean last(){ return no==total; }
    }

    static Part claim(JdbcTemplate db,UUID job,int attempt,String body) {
        if(!requiresParts(body)) {
            if(exists(db,job)) throw new IllegalStateException("Long text plan changed");
            return null;
        }
        List<String> plan=split(body);
        if(!exists(db,job)) {
            // A legacy uncertain or previously sent job cannot be converted into a new root.
            if(attempt!=1) throw new IllegalStateException("Cannot start multipart after existing attempt");
            for(int i=0;i<plan.size();i++) db.update("INSERT INTO company_sheet_threads_parts(job_id,part_no,body) VALUES(?,?,?)",job,i+1,plan.get(i));
        }
        var saved=db.query("""
            SELECT part_no,body,state,attempts,external_post_id FROM company_sheet_threads_parts
            WHERE job_id=? ORDER BY part_no FOR UPDATE
            """,(rs,n)->new Saved(rs.getInt(1),rs.getString(2),rs.getString(3),rs.getInt(4),rs.getString(5)),job);
        if(saved.size()!=plan.size()) throw new IllegalStateException("Long text plan size changed");
        Saved pending=null;
        String root=null,previous=null;
        for(int i=0;i<saved.size();i++){
            Saved p=saved.get(i);
            if(p.no()!=i+1 || !p.body().equals(plan.get(i))) throw new IllegalStateException("Long text plan changed");
            if(pending==null && "PUBLISHED".equals(p.state())){
                if(p.id()==null || !p.id().matches("[0-9]+")) throw new IllegalStateException("Missing part receipt");
                if(i==0)root=p.id();
                previous=p.id();
            }else if("PENDING".equals(p.state()) && p.id()==null){
                if(pending==null)pending=p;
                else if(p.tries()!=0)throw new IllegalStateException("Future part has attempts");
            } else throw new IllegalStateException("Unsettled part must be reviewed");
        }
        if(pending==null || pending.tries()>=3)throw new IllegalStateException("No safe part to claim");
        if(db.update("""
           UPDATE company_sheet_threads_parts SET state='PROCESSING',attempts=attempts+1,attempt_number=?
           WHERE job_id=? AND part_no=? AND state='PENDING' AND attempts=?
           """,attempt,job,pending.no(),pending.tries())!=1)throw new IllegalStateException("Part claim conflict");
        return new Part(pending.no(),saved.size(),pending.body(),pending.tries()+1,root,previous);
    }

    static void confirm(JdbcTemplate db,UUID job,int attempt,Part part,String externalId) {
        if(db.update("""
           UPDATE company_sheet_threads_parts SET state='PUBLISHED',external_post_id=?,published_at=now()
           WHERE job_id=? AND part_no=? AND state='PROCESSING' AND attempt_number=?
           """,externalId,job,part.no(),attempt)!=1)throw new IllegalStateException("Part receipt conflict");
    }

    static void failure(JdbcTemplate db,UUID job,int attempt,Part part,boolean safeRetry) {
        if(db.update("""
           UPDATE company_sheet_threads_parts SET state=?
           WHERE job_id=? AND part_no=? AND state='PROCESSING' AND attempt_number=?
           """,safeRetry?"PENDING":"REVIEW",job,part.no(),attempt)!=1)throw new IllegalStateException("Part failure conflict");
    }
}
