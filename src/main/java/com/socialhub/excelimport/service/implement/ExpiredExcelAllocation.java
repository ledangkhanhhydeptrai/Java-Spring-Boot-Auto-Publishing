package com.socialhub.excelimport.service.implement;

import java.time.*;
import java.time.format.*;
import java.util.List;

/**
 * Provenance for the existing batch planner, not a scheduler or a publisher.
 */
public final class ExpiredExcelAllocation {
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String PREFIX = "EXPIRED_BATCH_V1|";

    private ExpiredExcelAllocation() {
    }

    public static String marker(LocalDate date, LocalTime sourceTime, Instant assigned, Instant now) {
        if (date == null || sourceTime == null || assigned == null || now == null) return null;
        Instant original = LocalDateTime.of(date, sourceTime).atZone(VN).toInstant();
        if (original.isAfter(now) || !assigned.isAfter(now)) return null;
        return PREFIX + date + "|" + sourceTime + "|" + assigned;
    }

    /**
     * Requires the same original imported date/time and the exact allocated job time.
     */
    public static boolean matches(String reason, LocalDate date, LocalTime sourceTime, String sheetF, Instant assigned, Instant now) {
        String expected = marker(date, sourceTime, assigned, now);
        if (expected == null || !expected.equals(reason) || sheetF == null) return false;
        for (String pattern : List.of("d/M/uuuu H:mm", "d-M-uuuu H:mm", "uuuu-MM-dd H:mm", "d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd")) {
            try {
                var fmt = DateTimeFormatter.ofPattern(pattern).withResolverStyle(ResolverStyle.STRICT);
                if (pattern.contains("H")) {
                    var parsed = LocalDateTime.parse(sheetF.trim(), fmt);
                    return date.equals(parsed.toLocalDate()) && sourceTime.equals(parsed.toLocalTime());
                }
                return date.equals(LocalDate.parse(sheetF.trim(), fmt));
            } catch (DateTimeException ignored) {
            }
        }
        return false;
    }
}
