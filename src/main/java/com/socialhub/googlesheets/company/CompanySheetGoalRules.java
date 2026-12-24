package com.socialhub.googlesheets.company;

import java.time.LocalTime;
import java.time.ZoneId;

/** Daily operating window, with one nominal publishing slot per target post. */
final class CompanySheetGoalRules {
    static final int MIN_GAP_SECONDS = 600;
    static final long DAY_SECONDS = 86400;
    static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    static final LocalTime DEFAULT_START_TIME = LocalTime.of(8, 0);
    static final LocalTime DEFAULT_END_TIME = LocalTime.of(17, 0);
    private CompanySheetGoalRules() {}

    record Estimate(int remaining, int requestedGapSeconds, int gapSeconds,
                    int maxPostsPerDay, long estimatedSeconds, long estimatedDays,
                    boolean feasible, String reason) {}

    static Estimate calculate(String mode, int target, int remaining) {
        return calculate(mode, target, remaining, DEFAULT_START_TIME, DEFAULT_END_TIME);
    }

    static Estimate calculate(String mode, int target, int remaining,
                              LocalTime startTime, LocalTime endTime) {
        if (target < 1 || target > 1_000_000 || remaining < 0)
            throw new IllegalArgumentException("Mục tiêu không hợp lệ");
        if (startTime == null || endTime == null || !endTime.isAfter(startTime))
            throw new IllegalArgumentException("Khung giờ đăng không hợp lệ");
        long window = endTime.toSecondOfDay() - startTime.toSecondOfDay();
        if (window < MIN_GAP_SECONDS)
            throw new IllegalArgumentException("Khung giờ đăng tối thiểu là 10 phút");
        int capacity = Math.toIntExact(window / MIN_GAP_SECONDS);
        long daily;
        if ("POSTS_PER_DAY".equals(mode)) {
            daily = target;
        } else if ("FINISH_DAYS".equals(mode)) {
            if (target > 3650) throw new IllegalArgumentException("Số ngày tối đa là 3650");
            if (remaining == 0)
                return new Estimate(0, 0, MIN_GAP_SECONDS, capacity, 0, 0, false, "NO_ELIGIBLE");
            daily = ceil(remaining, target);
        } else {
            throw new IllegalArgumentException("Chọn số bài/ngày hoặc số ngày hoàn thành");
        }
        boolean feasible = daily <= capacity;
        int effective = Math.toIntExact(Math.min(daily, capacity));
        int requested = Math.toIntExact(ceil(window, daily));
        int gap = Math.toIntExact(ceil(window, effective));
        long days = ceil(remaining, effective);
        long duration = remaining == 0 ? 0 : ((remaining - 1L) / effective) * DAY_SECONDS
                + ((remaining - 1L) % effective) * window / effective;
        return new Estimate(remaining, requested, gap, effective, duration, days,
                feasible, feasible ? "OK" : "MINIMUM_COOLDOWN");
    }

    private static long ceil(long n, long d) { return n == 0 ? 0 : 1 + (n - 1) / d; }
}
