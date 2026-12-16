package com.socialhub.googlesheets.company;

/** Pacing estimates, not guaranteed throughput or calendar-day quotas. */
final class CompanySheetGoalRules {
    static final int MIN_GAP_SECONDS=600;
    static final long DAY_SECONDS=86400;
    private CompanySheetGoalRules(){}
    record Estimate(int remaining,int requestedGapSeconds,int gapSeconds,int maxPostsPerDay,
                    long estimatedSeconds,long estimatedDays,boolean feasible,String reason){}
    static Estimate calculate(String mode,int target,int remaining){
        if(target<1 || target>1000000 || remaining<0) throw new IllegalArgumentException("Mục tiêu không hợp lệ");
        long raw;
        if("POSTS_PER_DAY".equals(mode)){
            raw=ceil(DAY_SECONDS,target);
        }else if("FINISH_DAYS".equals(mode)){
            if(target>3650) throw new IllegalArgumentException("Số ngày tối đa là 3650");
            if(remaining==0) return new Estimate(0,0,MIN_GAP_SECONDS,144,0,0,false,"NO_ELIGIBLE");
            raw=ceil(DAY_SECONDS*target,remaining);
        }else throw new IllegalArgumentException("Chọn số bài/ngày hoặc số ngày hoàn thành");
        int gap=Math.toIntExact(Math.max(raw,MIN_GAP_SECONDS));
        long duration=(long)Math.max(0,remaining-1)*gap;
        return new Estimate(remaining,Math.toIntExact(raw),gap,(int)(DAY_SECONDS/gap),duration,
                remaining==0?0:Math.max(1,ceil(duration,DAY_SECONDS)),raw>=MIN_GAP_SECONDS,raw>=MIN_GAP_SECONDS?"OK":"MINIMUM_COOLDOWN");
    }
    private static long ceil(long n,long d){return n==0?0:1+(n-1)/d;}
}
