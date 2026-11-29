package com.socialhub.googlesheets.controller;

import com.socialhub.excelimport.service.implement.ExcelAutoPublishService.BatchPlanRequest;
import com.socialhub.excelimport.service.implement.ExcelAutoPublishService.BatchPlanResult;
import com.socialhub.googlesheets.dto.GoogleSheetsDto.SheetRow;

import java.time.*;
import java.util.*;

/**
 * Validation/parameter adapter for an opt-in one-row acceptance test. Allocation remains in ExcelAutoPublishService.
 */
final class FanpageTestAllocation {
    private FanpageTestAllocation() {
    }

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    record Source(UUID importId, UUID postId, String content, LocalDate date, LocalTime publishTime, String tab) {
    }

    record Media(String type, String source, String publicUrl) {
    }

    private static String cell(List<String> row, int index) {
        return row != null && row.size() > index && row.get(index) != null ? row.get(index).trim() : "";
    }

    static boolean matches(Source source, List<SheetRow> rows, List<Media> media) {
        if (source == null || source.date() == null || source.publishTime() == null || rows == null || media == null)
            return false;
        var nonempty = rows.stream().filter(r -> r.cells() != null && r.cells().stream().anyMatch(v -> v != null && !v.isBlank())).toList();
        if (nonempty.size() != 2 || nonempty.getFirst().rowNumber() != 1 || nonempty.getLast().rowNumber() != 2
                || !FanpageStartCheck.header(nonempty.getFirst().cells())) return false;
        var row = nonempty.getLast().cells();
        if (!"Chưa đăng".equals(cell(row, 6)) || !cell(row, 7).isEmpty() || !cell(row, 8).isEmpty() || !cell(row, 11).isEmpty())
            return false;
        if (media.stream().anyMatch(m -> !"IMAGE".equals(m.type()) || m.publicUrl() == null
                || !m.publicUrl().startsWith("https://res.cloudinary.com/") || !m.publicUrl().contains("/image/upload/")))
            return false;
        var refs = media.stream().map(m -> new FanpageStartCheck.Media(m.source(), m.publicUrl())).toList();
        return FanpageStartCheck.matches(row, source.content(), source.date().atTime(source.publishTime()).atZone(VN).toOffsetDateTime(), refs);
    }

    static BatchPlanRequest request(LocalTime time, int interval, int perDay, Instant now, boolean dry, String token) {
        LocalDate day = now.atZone(VN).toLocalDate();
        if (!day.atTime(time).atZone(VN).toInstant().isAfter(now.plusSeconds(300))) day = day.plusDays(1);
        return new BatchPlanRequest("KEEP_FUTURE_RESCHEDULE_EXPIRED", day, time, interval, perDay, VN.getId(), 1, dry, !dry, token);
    }

    static BatchPlanRequest confirm(BatchPlanRequest r, String token) {
        return new BatchPlanRequest(r.mode(), r.startDate(), r.startTime(), r.intervalMinutes(), r.maxPostsPerDay(), r.timezone(), r.maxRows(), false, true, token);
    }

    static boolean eligible(Source source, BatchPlanResult preview) {
        if (preview == null || !source.importId().equals(preview.importId()) || !preview.dryRun() || preview.rows() == null
                || preview.rows().size() != 1 || preview.selectedRows() != 1 || preview.blocked() != 0 || preview.alreadyPlanned() != 0
                || preview.previewToken() == null || preview.previewToken().isBlank()) return false;
        var row = preview.rows().getFirst();
        return row.sourceRowNumber() == 2 && source.postId().equals(row.postId()) && !row.automaticApprovalRequired()
                && row.mediaReady() && row.scheduledAt() != null && Set.of("KEEP_ORIGINAL", "RESCHEDULED").contains(row.action());
    }
}
