package com.socialhub.googlesheets.controller;

import com.socialhub.media.drive.DriveMediaPlan;
import com.socialhub.media.service.implement.CloudinaryImageUrl;
import java.net.URI;
import java.time.*;
import java.util.*;

/** Pure functions used by durable preparation; no scheduling or publishing side effects. */
public final class FanpageMediaPreparationRules {
    private FanpageMediaPreparationRules() {}
    public static String key(UUID workspace, DriveMediaPlan.Asset a) {
        return a.driveId()!=null ? DriveMediaPlan.assetKey(workspace,a) : "url_"+DriveMediaPlan.sha256(a.type()+"|"+a.publicUrl());
    }
    public static boolean validUrl(String type,String url) {
        return "IMAGE".equals(type)?CloudinaryImageUrl.isDirectImageUrl(url):"VIDEO".equals(type)&&DriveMediaPlan.videoUrl(url);
    }
    public record Receipt(int number,String status,String externalId,String url) {}
    /** Only a complete, ordered set of distinct confirmed Facebook results is eligible for writeback. */
    public static Optional<String> completedLinks(int expected,List<Receipt> receipts) {
        if(expected<1||receipts.size()!=expected) return Optional.empty();
        Set<String> ids=new HashSet<>(), urls=new HashSet<>();
        List<String> ordered=new ArrayList<>();
        int i=0;
        for(Receipt r:receipts.stream().sorted(Comparator.comparingInt(Receipt::number)).toList()) {
            if(r.number()!=++i||!"PUBLISHED".equals(r.status())||r.externalId()==null||r.externalId().isBlank()||!ids.add(r.externalId())||!facebook(r.url())||!urls.add(r.url())) return Optional.empty();
            ordered.add(r.url());
        }
        String value=String.join("\n",ordered);
        // Google Sheets has a per-cell size limit. Never truncate receipts.
        return value.length()<=50000?Optional.of(value):Optional.empty();
    }
    private static boolean facebook(String value) {
        try { URI u=URI.create(value); return "https".equals(u.getScheme())&&Set.of("facebook.com","www.facebook.com").contains(u.getHost())&&u.getUserInfo()==null&&u.getPort()==-1&&u.getPath()!=null&&u.getPath().length()>1&&!value.chars().anyMatch(Character::isWhitespace); }
        catch(RuntimeException e){return false;}
    }
    private static final ZoneId VN=ZoneId.of("Asia/Ho_Chi_Minh");
    /** Preview only. Actual scheduling must recheck all slots inside the account transaction. */
    public static List<Instant> slots(Instant start,int count,int gap,int daily,List<Instant> occupied) {
        if(count<1||count>5000||gap<1||gap>1440||daily<1||daily>100) throw new IllegalArgumentException("Invalid slot policy");
        TreeSet<Instant> times=new TreeSet<>(); Map<LocalDate,Integer> dayCounts=new HashMap<>();
        for(Instant t:occupied){times.add(t);dayCounts.merge(t.atZone(VN).toLocalDate(),1,Integer::sum);}
        List<Instant> out=new ArrayList<>(); Duration minGap=Duration.ofMinutes(gap);
        Instant cursor=start, deadline=start.atZone(VN).plusDays(30).toInstant();
        while(out.size()<count && cursor.isBefore(deadline)) {
            LocalDate day=cursor.atZone(VN).toLocalDate();
            if(dayCounts.getOrDefault(day,0)>=daily){cursor=day.plusDays(1).atStartOfDay(VN).toInstant();continue;}
            Instant before=times.floor(cursor),after=times.ceiling(cursor);
            if(before!=null&&Duration.between(before,cursor).compareTo(minGap)<0){cursor=before.plus(minGap);continue;}
            if(after!=null&&Duration.between(cursor,after).compareTo(minGap)<0){cursor=after.plus(minGap);continue;}
            out.add(cursor);times.add(cursor);dayCounts.merge(day,1,Integer::sum);cursor=cursor.plus(minGap);
        }
        if(out.size()!=count) throw new IllegalArgumentException("Insufficient slots in 30 day horizon");
        return List.copyOf(out);
    }
}
