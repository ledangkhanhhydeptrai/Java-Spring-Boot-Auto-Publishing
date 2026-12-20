package com.socialhub.googlesheets.company;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;

class CompanySheetStateLabelsTest {
    @Test void knownAndUnknownStatesAreVietnamese() {
        assertEquals("Nội dung trùng — cần đối soát", CompanySheetStateLabels.label("REVIEW_DUPLICATE_CONTENT"));
        assertEquals("Bài chưa đăng bị giữ — tài khoản đã xóa", CompanySheetStateLabels.label("REVIEW_ACCOUNT_DELETED_PENDING"));
        assertEquals("Có bài từng được ghi nhận đã đăng — tài khoản đã xóa", CompanySheetStateLabels.label("SHEET_ACCOUNT_DELETED_PUBLISHED"));
        assertEquals("Có bài đang giữ — cần kiểm tra lý do", CompanySheetStateLabels.label("REVIEW_HELD_CONTENT"));
        assertEquals("Chờ quét bảng tính", CompanySheetStateLabels.label("WAIT_SCAN"));
        assertEquals("Đang xử lý", CompanySheetStateLabels.label("REVIEW_PROCESSING"));
        assertEquals("Cần đối soát", CompanySheetStateLabels.label("REVIEW_NEEDS_REVIEW"));
        assertEquals("Tạm dừng", CompanySheetStateLabels.label("PAUSED"));
        assertEquals("Sai tiêu đề cột G — kiểm tra bảng tính", CompanySheetStateLabels.label("WAIT_HEADER_MISMATCH_G"));
        assertEquals("Cần đối soát", CompanySheetStateLabels.label("REVIEW_NEW_CODE"));
        assertEquals("Đang chờ xử lý", CompanySheetStateLabels.label("WAIT_NEW_CODE"));
        assertEquals("Chưa xác định trạng thái", CompanySheetStateLabels.label(null));
        assertEquals("Chưa xác định trạng thái", CompanySheetStateLabels.label("OTHER"));
    }
    @Test void dispatchResponseKeepsCodeAndIncludesVietnameseLabel() throws Exception {
        var status = new CompanySheetDispatchService.SourceStatus(UUID.randomUUID(), "Nguồn thử nghiệm",
            true, true, "REVIEW_DUPLICATE_CONTENT", null, null, "THREADS");
        var json = new ObjectMapper().valueToTree(status);
        assertEquals("REVIEW_DUPLICATE_CONTENT", json.get("state").asText());
        assertEquals("Nội dung trùng — cần đối soát", json.get("stateLabel").asText());
        assertEquals("THREADS", json.get("targetPlatform").asText());
        assertTrue(json.get("desiredEnabled").asBoolean());
    }
}
