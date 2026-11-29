package com.socialhub.googlesheets.controller;

import com.socialhub.common.ApiException;
import com.socialhub.security.AccessService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.*;

/**
 * One action for whole-sheet import and schedule preview. Never starts a LIVE worker.
 */
@RestController
@RequestMapping("/api/workspaces/{workspaceId}/fanpage/sheet-preparation-flow")
public class FanpageSheetPreparationFlowController {
    private final AccessService access;
    private final FanpageSheetBatchPreparationController preparation;
    private final String time;
    private final int interval;
    private final int perDay;

    public FanpageSheetPreparationFlowController(AccessService access, FanpageSheetBatchPreparationController preparation,
                                                 @Value("${app.facebook.sheet-run.test-publish-time:09:00}") String time,
                                                 @Value("${app.facebook.sheet-run.allocation-interval-minutes:30}") int interval,
                                                 @Value("${app.facebook.sheet-run.allocation-max-posts-per-day:10}") int perDay) {
        this.access = access;
        this.preparation = preparation;
        this.time = time;
        this.interval = interval;
        this.perDay = perDay;
    }

    public record Request(String spreadsheetUrl) {
    }

    public record Plan(UUID importId, int selectedRows, int keepOriginal, int rescheduled, int blocked, int notSelected,
                       String error) {
    }

    public record Result(FanpageSheetBatchPreparationController.Result preparation, List<Plan> plans, String state) {
    }

    @PostMapping
    public Result prepare(@PathVariable UUID workspaceId, @RequestBody Request request) {
        access.admin(workspaceId);
        if (request == null) throw new ApiException(HttpStatus.BAD_REQUEST, "Thiếu link Sheet");
        LocalTime start;
        try {
            start = LocalTime.parse(time);
        } catch (DateTimeException ex) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Giờ phân lịch không hợp lệ");
        }
        if (interval < 1 || interval > 1440 || perDay < 1 || perDay > 100 || start.toSecondOfDay() / 60L + (long) (perDay - 1) * interval > 1439)
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cấu hình phân lịch hiện tại không hợp lệ");
        var zone = ZoneId.of("Asia/Ho_Chi_Minh");
        var now = ZonedDateTime.now(zone);
        LocalDate day = now.toLocalDate();
        if (!day.atTime(start).atZone(zone).isAfter(now.plusMinutes(6))) day = day.plusDays(1);
        // Import commits before the planner reads it. Existing import checks and source row identity remain intact.
        var imported = preparation.prepare(workspaceId, new FanpageSheetBatchPreparationController.Request(request.spreadsheetUrl(), day, start, interval, perDay, true));
        var plans = new ArrayList<Plan>();
        for (var item : imported.imports()) {
            try {
                var p = preparation.schedule(workspaceId, new FanpageSheetBatchPreparationController.ScheduleRequest(item.importId(), day, start, interval, perDay, Math.min(500, item.importedRows())));
                plans.add(new Plan(item.importId(), p.selectedRows(), p.keepOriginal(), p.rescheduled(), p.blocked(), p.notSelected(), null));
            } catch (RuntimeException ex) {
                plans.add(new Plan(item.importId(), 0, 0, 0, 0, item.importedRows(), "Chưa xem được lịch; import đã lưu, xem nhật ký Backend và trang Nhập Excel."));
            }
        }
        String state = plans.isEmpty() ? "NO_NEW_ROWS" : plans.stream().anyMatch(p -> p.error() != null || p.notSelected() > 0) ? "PARTIAL_PREVIEW" : "PREPARED_NOT_PUBLISHED";
        return new Result(imported, List.copyOf(plans), state);
    }
}
