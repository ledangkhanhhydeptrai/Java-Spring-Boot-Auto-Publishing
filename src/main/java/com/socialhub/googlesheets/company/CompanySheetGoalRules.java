
package com.socialhub.googlesheets.company;

import java.time.LocalTime;
import java.time.ZoneId;

/**
 * Publishing estimates within the configured daily operating window.
 * Actual throughput depends on account quota and publishing conditions.
 */
final class CompanySheetGoalRules {

    static final int MIN_GAP_SECONDS = 600;
    static final long DAY_SECONDS = 86400;

    static final ZoneId DEFAULT_ZONE =
            ZoneId.of("Asia/Ho_Chi_Minh");

    static final LocalTime DEFAULT_START_TIME =
            LocalTime.of(8, 0);

    static final LocalTime DEFAULT_END_TIME =
            LocalTime.of(17, 0);

    private CompanySheetGoalRules() {
    }

    record Estimate(
            int remaining,
            int requestedGapSeconds,
            int gapSeconds,
            int maxPostsPerDay,
            long estimatedSeconds,
            long estimatedDays,
            boolean feasible,
            String reason
    ) {
    }

    static Estimate calculate(
            String mode,
            int target,
            int remaining
    ) {
        return calculate(
                mode,
                target,
                remaining,
                DEFAULT_START_TIME,
                DEFAULT_END_TIME
        );
    }

    static Estimate calculate(
            String mode,
            int target,
            int remaining,
            LocalTime startTime,
            LocalTime endTime
    ) {
        if (target < 1 || target > 1_000_000 || remaining < 0) {
            throw new IllegalArgumentException(
                    "Mục tiêu không hợp lệ"
            );
        }

        if (startTime == null
                || endTime == null
                || !endTime.isAfter(startTime)) {
            throw new IllegalArgumentException(
                    "Khung giờ đăng không hợp lệ"
            );
        }

        long windowSeconds =
                endTime.toSecondOfDay()
                        - startTime.toSecondOfDay();

        if (windowSeconds < MIN_GAP_SECONDS) {
            throw new IllegalArgumentException(
                    "Khung giờ đăng tối thiểu là 10 phút"
            );
        }

        int windowCapacity = Math.toIntExact(
                windowSeconds / MIN_GAP_SECONDS + 1
        );

        long dailyTarget;

        if ("POSTS_PER_DAY".equals(mode)) {

            dailyTarget = target;

        } else if ("FINISH_DAYS".equals(mode)) {

            if (target > 3650) {
                throw new IllegalArgumentException(
                        "Số ngày tối đa là 3650"
                );
            }

            if (remaining == 0) {
                return new Estimate(
                        0,
                        0,
                        MIN_GAP_SECONDS,
                        windowCapacity,
                        0,
                        0,
                        false,
                        "NO_ELIGIBLE"
                );
            }

            dailyTarget = ceil(remaining, target);

        } else {
            throw new IllegalArgumentException(
                    "Chọn số bài/ngày hoặc số ngày hoàn thành"
            );
        }

        boolean feasible = dailyTarget <= windowCapacity;

        long requestedGap = dailyTarget == 1
                ? DAY_SECONDS
                : ceil(windowSeconds, dailyTarget - 1);

        int gap = Math.toIntExact(
                Math.max(requestedGap, MIN_GAP_SECONDS)
        );

        int effectiveDailyTarget = Math.toIntExact(
                Math.min(dailyTarget, windowCapacity)
        );

        long estimatedDays = remaining == 0
                ? 0
                : ceil(remaining, effectiveDailyTarget);

        long estimatedSeconds = 0;

        if (remaining > 0) {
            long fullDays =
                    (remaining - 1L) / effectiveDailyTarget;

            long lastDayIndex =
                    (remaining - 1L) % effectiveDailyTarget;

            long lastDayOffset = effectiveDailyTarget == 1
                    ? 0
                    : lastDayIndex * windowSeconds
                    / (effectiveDailyTarget - 1L);

            estimatedSeconds =
                    fullDays * DAY_SECONDS + lastDayOffset;
        }

        return new Estimate(
                remaining,
                Math.toIntExact(requestedGap),
                gap,
                effectiveDailyTarget,
                estimatedSeconds,
                estimatedDays,
                feasible,
                feasible ? "OK" : "MINIMUM_COOLDOWN"
        );
    }

    private static long ceil(long n, long d) {
        return n == 0 ? 0 : 1 + (n - 1) / d;
    }
}
