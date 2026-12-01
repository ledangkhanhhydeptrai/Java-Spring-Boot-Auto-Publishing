package com.socialhub.grouppublishingtask.excel;

import java.time.*;
import java.time.format.*;
import java.util.*;

/**
 * Schedule preparation only. Sheet F is the earliest desired time; never sends posts.
 */
final class GroupSheetSchedulePolicy {
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private final ZonedDateTime start;
    private final int gap, limit;
    private final NavigableSet<Instant> occupied = new TreeSet<>();
    private final Map<LocalDate, Integer> daily = new HashMap<>();

    GroupSheetSchedulePolicy(OffsetDateTime start, int gap, int limit, Collection<OffsetDateTime> existing) {
        if (gap < 5 || limit < 1 || limit > 10) throw new IllegalArgumentException("Invalid Group plan limits");
        this.start = start.atZoneSameInstant(VN);
        this.gap = gap;
        this.limit = limit;
        for (var time : existing) if (time != null) reserve(time.atZoneSameInstant(VN));
    }

    static OffsetDateTime parse(String text) {
        if (text == null || text.isBlank()) return null;
        String[] parts = text.trim().split("[ T]+", 2);
        for (String format : List.of("d/M/uuuu", "d-M-uuuu", "uuuu-MM-dd"))
            try {
                var d = LocalDate.parse(parts[0], DateTimeFormatter.ofPattern(format).withResolverStyle(ResolverStyle.STRICT));
                var t = parts.length == 1 ? LocalTime.of(9, 0) : LocalTime.parse(parts[1].trim(), DateTimeFormatter.ofPattern("H:mm[:ss]").withResolverStyle(ResolverStyle.STRICT));
                return d.atTime(t).atZone(VN).toOffsetDateTime();
            } catch (DateTimeException ignored) {
            }
        return null;
    }

    private void reserve(ZonedDateTime time) {
        occupied.add(time.toInstant());
        daily.merge(time.toLocalDate(), 1, Integer::sum);
    }

    OffsetDateTime next(OffsetDateTime preferred) {
        ZonedDateTime cursor = preferred.atZoneSameInstant(VN);
        if (cursor.isBefore(start)) cursor = start;
        LocalDate end = cursor.toLocalDate().plusYears(5);
        while (!cursor.toLocalDate().isAfter(end)) {
            if (daily.getOrDefault(cursor.toLocalDate(), 0) >= limit) {
                cursor = cursor.toLocalDate().plusDays(1).atTime(9, 0).atZone(VN);
                continue;
            }
            Instant now = cursor.toInstant();
            Instant floor = occupied.floor(now), ceil = occupied.ceiling(now);
            if (floor != null && floor.plusSeconds(gap * 60L).isAfter(now)) {
                cursor = floor.plusSeconds(gap * 60L).atZone(VN);
                continue;
            }
            if (ceil != null && now.plusSeconds(gap * 60L).isAfter(ceil)) {
                cursor = ceil.plusSeconds(gap * 60L).atZone(VN);
                continue;
            }
            reserve(cursor);
            return cursor.toOffsetDateTime();
        }
        throw new IllegalStateException("No available Group schedule slot; reduce selected scope");
    }
}
