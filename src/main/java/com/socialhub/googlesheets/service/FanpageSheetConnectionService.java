package com.socialhub.googlesheets.service;

import com.socialhub.common.ApiException;
import com.socialhub.googlesheets.dto.GoogleSheetsSyncDto;
import com.socialhub.security.AccessService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.UUID;

/** Registers only a verified read connection. No import, approval, writeback or publishing. */
@Service
public class FanpageSheetConnectionService {
    private final AccessService access;
    private final GoogleSheetsPreviewService sheets;
    private final GoogleSheetsSyncService sync;
    public FanpageSheetConnectionService(AccessService access, GoogleSheetsPreviewService sheets, GoogleSheetsSyncService sync) {
        this.access=access; this.sheets=sheets; this.sync=sync;
    }
    // Persist the explicitly requested read connection independently of the subsequent LIVE admission transaction.
    @Transactional(propagation=Propagation.REQUIRES_NEW)
    public UUID connect(UUID workspace, String spreadsheetId, String gid) {
        access.admin(workspace);
        if (spreadsheetId==null || !spreadsheetId.matches("[A-Za-z0-9_-]{20,}"))
            throw new ApiException(HttpStatus.BAD_REQUEST,"Link Google Sheets không hợp lệ.");
        String url="https://docs.google.com/spreadsheets/d/"+spreadsheetId+"/edit?gid="+gid;
        String title=sheets.tabNameForGid(workspace, url,gid);
        var c=sync.connect(workspace,new GoogleSheetsSyncDto.ConnectRequest(url,title,false));
        if (c.threadsIsolated()) throw new ApiException(HttpStatus.CONFLICT,"Sheet connection is in independent Threads mode");
        if (!workspace.equals(c.workspaceId()) || !spreadsheetId.equals(c.spreadsheetId())
                || !gid.equals(c.tabGid()) || !title.equals(c.tabName()))
            throw new ApiException(HttpStatus.CONFLICT,"Kết nối tab đã lưu không khớp metadata; cần kiểm tra lại.");
        return c.id();
    }
}
