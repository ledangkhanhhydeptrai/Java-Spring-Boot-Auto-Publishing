package com.socialhub.excelimport.service.implement;

import java.time.*;

/**
 * Partial first calendar day for Fanpage expired allocations only.
 */
final class FanpageImmediateSlots {
    private FanpageImmediateSlots() {
    }

    static ZonedDateTime at(LocalDate day, LocalTime start, int gap, int cap, long index, ZoneId zone) {
        int first = Math.min(cap, 1 + (1439 - start.toSecondOfDay() / 60) / gap);
        if (index < first) return day.atTime(start).atZone(zone).plusMinutes(index * gap);
        long rest = index - first;
        LocalTime later = first < cap ? LocalTime.MIDNIGHT : start;
        int daily = Math.min(cap, 1 + (1439 - later.toSecondOfDay() / 60) / gap);
        return day.plusDays(1 + rest / daily).atTime(later).atZone(zone).plusMinutes((rest % daily) * gap);
    }
}
