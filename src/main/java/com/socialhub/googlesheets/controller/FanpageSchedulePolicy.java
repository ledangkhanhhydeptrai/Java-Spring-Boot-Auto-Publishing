package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;

/** Policy belongs to one authorized Sheet connection, not to deployment or a run ID. */
public record FanpageSchedulePolicy(int intervalMinutes, int maxPostsPerDay) {
    public void validate() {
        if (intervalMinutes < 1 || intervalMinutes > 1440 || maxPostsPerDay < 1 || maxPostsPerDay > 100)
            throw new ApiException(HttpStatus.BAD_REQUEST, "intervalMinutes=1..1440, maxPostsPerDay=1..100 required");
    }

    public static FanpageSchedulePolicy read(JdbcTemplate db, UUID workspace, UUID connection) {
        var rows = db.query("""
                SELECT fanpage_interval_minutes,fanpage_max_posts_per_day
                FROM google_sheet_connections WHERE workspace_id=? AND id=?
                """, (r,n) -> new FanpageSchedulePolicy(r.getInt(1),r.getInt(2)), workspace,connection);
        if (rows.size()!=1) throw new ApiException(HttpStatus.CONFLICT, "Không xác định được chính sách của tab Sheet.");
        var policy=rows.getFirst();
        policy.validate();
        return policy;
    }
}
