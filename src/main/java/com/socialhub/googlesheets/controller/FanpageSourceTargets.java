package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** Stored on the existing durable auto-start request, not on the Threads connection. */
final class FanpageSourceTargets {
    private FanpageSourceTargets() {}
    static List<UUID> normalized(List<UUID> input) {
        if(input==null || input.isEmpty() || input.stream().anyMatch(Objects::isNull)
                || new HashSet<>(input).size()!=input.size())
            throw new ApiException(HttpStatus.BAD_REQUEST,"Danh sách Fanpage xác nhận phải hợp lệ và không trùng.");
        return input.stream().sorted(Comparator.comparing(UUID::toString)).toList();
    }
    static String encode(List<UUID> ids) {
        return String.join(",",ids.stream().map(UUID::toString).toList());
    }
    static List<UUID> decode(String value) {
        if(value==null || value.isBlank()) return List.of();
        return normalized(Arrays.stream(value.split(",",-1)).map(UUID::fromString).toList());
    }
    static List<UUID> forUrl(JdbcTemplate db,UUID workspace,String canonicalUrl) {
        var rows=db.query("SELECT selected_page_ids FROM fanpage_auto_start WHERE workspace_id=? AND sheet_url=?",
            (rs,n)->decode(rs.getString(1)),workspace,canonicalUrl);
        return rows.isEmpty()?List.of():rows.getFirst();
    }
    static List<UUID> forConnection(JdbcTemplate db,UUID workspace,UUID connection) {
        var rows=db.query("""
            SELECT t.selected_page_ids FROM google_sheet_connections c
            JOIN fanpage_auto_start t ON t.workspace_id=c.workspace_id AND t.sheet_url=
                'https://docs.google.com/spreadsheets/d/'||c.spreadsheet_id||'/edit?gid='||c.tab_gid
            WHERE c.workspace_id=? AND c.id=? AND NOT c.threads_isolated
            """,(rs,n)->decode(rs.getString(1)),workspace,connection);
        return rows.isEmpty()?List.of():rows.getFirst();
    }
    private static List<Map.Entry<UUID,String>> connected(JdbcTemplate db,UUID workspace) {
        return db.query("""
            SELECT id,external_account_id FROM social_accounts WHERE workspace_id=?
            AND platform='FACEBOOK_PAGE' AND status='CONNECTED'
            """,(rs,n)->Map.entry(rs.getObject(1,UUID.class),Objects.toString(rs.getString(2),"")),workspace);
    }
    /** Resolve the authoritative Workspace list on the server, never a client-selected subset. */
    static List<UUID> allConnected(JdbcTemplate db,UUID workspace) {
        var rows=connected(db,workspace);
        if(rows.isEmpty()) throw new ApiException(HttpStatus.CONFLICT,"Chưa có Fanpage CONNECTED trong Tài khoản MXH.");
        var ids=normalized(rows.stream().map(Map.Entry::getKey).toList());
        requireConnected(rows,ids);
        return ids;
    }
    static List<UUID> confirmSnapshot(List<UUID> authoritative,List<UUID> expected) {
        if(expected==null || expected.isEmpty() || !authoritative.equals(normalized(expected)))
            throw new ApiException(HttpStatus.CONFLICT,"Danh sách Fanpage đã thay đổi hoặc chưa được xác nhận. Làm mới Tài khoản MXH và xác nhận lại.");
        return authoritative;
    }
    static void requireConnected(JdbcTemplate db,UUID workspace,List<UUID> selected) {
        if(!selected.isEmpty()) requireConnected(connected(db,workspace),selected);
    }
    private static void requireConnected(List<Map.Entry<UUID,String>> rows,List<UUID> selected) {
        Map<UUID,String> available=new HashMap<>();
        rows.forEach(x->available.put(x.getKey(),x.getValue()));
        Set<String> identity=new HashSet<>();
        for(UUID id:selected) {
            String external=available.get(id);
            if(external==null || external.isBlank() || !identity.add(external))
                throw new ApiException(HttpStatus.CONFLICT,"Fanpage đích không còn CONNECTED, không thuộc Workspace hoặc trùng tài khoản Facebook.");
        }
    }
}
