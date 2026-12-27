package com.socialhub.googlesheets.company;

import java.net.URI;
import java.text.Normalizer;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Pure receipt preflight; never changes a source or invokes a publisher. */
public final class CompanySheetReceiptRules {
    private CompanySheetReceiptRules() {}
    public enum State { READY, ALREADY_WRITTEN, REVIEW_SOURCE, REVIEW_RECEIPT, WAIT_FORMULA_TIME }
    public record Result(State state, Map<String,String> proposedCells) {}
    private static final DateTimeFormatter VN = DateTimeFormatter.ofPattern("dd/MM/uuuu HH:mm:ss")
            .withZone(ZoneId.of("Asia/Ho_Chi_Minh"));
    static boolean validReceipt(String externalId, String url, OffsetDateTime at) {
        return validReceipt("THREADS",externalId,url,at);
    }
    static boolean validReceipt(String platform,String externalId,String url,OffsetDateTime at) {
        if (externalId == null || externalId.isBlank() || url == null || at == null) return false;
        try {
            URI uri=URI.create(url);
            String host=uri.getHost();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo()!=null || uri.getPort()!=-1
                || host==null || uri.getRawPath()==null || uri.getRawFragment()!=null) return false;
            host=host.toLowerCase(Locale.ROOT);
            if ("THREADS".equals(platform)) return Set.of("threads.com","www.threads.com","threads.net","www.threads.net").contains(host)
                    && uri.getRawPath().matches("/@[^/]+/post/[^/]+/?");
            if (!"FACEBOOK_PAGE".equals(platform) || !externalId.matches("[0-9]+(?:_[0-9]+)?")
                    || !Set.of("facebook.com","www.facebook.com","m.facebook.com","web.facebook.com").contains(host)) return false;
            String path=uri.getRawPath(), query=Objects.toString(uri.getRawQuery(), "");
            // Accept only post/photo/video/reel permalink shapes, never a Page homepage or redirect endpoint.
            return path.matches("/[0-9]+_[0-9]+/?") || (externalId.matches("[0-9]+") && path.matches("/"+externalId+"/?"))
                || path.matches("/reel/[0-9]+/?") || path.matches("/(?:[^/]+/)?(?:posts|videos|photos)/[^/]+(?:/[^/]+)*/?")
                || (path.matches("/(?:photo(?:[.]php)?|watch|story[.]php|permalink[.]php)/?")
                    && Arrays.stream(query.split("&")).anyMatch(v->v.matches("(?:fbid|v|story_fbid)=[0-9]+(?:_[0-9]+)?")));
        } catch (IllegalArgumentException e) { return false; }
    }
    private static String cell(List<String> cells,int i) {
        return i<cells.size()?Objects.toString(cells.get(i),"").strip():"";
    }
    private static String norm(String s) {
        return Normalizer.normalize(s,Normalizer.Form.NFC).toLowerCase(Locale.ROOT).replaceAll("\\s+"," ");
    }
    public static Result plan(int row, String fingerprint, List<String> live, String externalId,
                              String url, OffsetDateTime at) {
        return plan("THREADS",row,fingerprint,live,externalId,url,at);
    }
    public static Result plan(String platform,int row,String fingerprint,List<String> live,String externalId,String url,OffsetDateTime at) {
        if (!validReceipt(platform,externalId,url,at)) return result(State.REVIEW_RECEIPT);
        return planCells(row,fingerprint,live,url,at,false,false,"THREADS".equals(platform));
    }
    public static Result planGroup(int row,String fingerprint,List<String> live,String groupId,String url,OffsetDateTime at){
        if(at==null || !com.socialhub.grouppublishingtask.dispatch.GroupPublicationLink.matches(groupId,url)) return result(State.REVIEW_RECEIPT);
        return planCells(row,fingerprint,live,url,at,false,false,false);
    }
    // Only called after the exact company M1 formula and row ownership are verified.
    static Result planFormulaTime(String platform,int row,String fingerprint,List<String> live,String externalId,String url,
                                  OffsetDateTime at,String groupId,boolean timeReady){
        if(groupId!=null ? at==null || !com.socialhub.grouppublishingtask.dispatch.GroupPublicationLink.matches(groupId,url)
                : !validReceipt(platform,externalId,url,at)) return result(State.REVIEW_RECEIPT);
        return planCells(row,fingerprint,live,url,at,true,timeReady,groupId==null && "THREADS".equals(platform));
    }
    private static Result planCells(int row,String fingerprint,List<String> live,String url,OffsetDateTime at,
                                    boolean formulaTime,boolean timeReady,boolean allowMixedThreads){
        if (row<2 || live==null || fingerprint==null) return result(State.REVIEW_SOURCE);
        String status=norm(cell(live,6)), link=cell(live,11), time=cell(live,12), expectedTime=VN.format(at);
        if (!Set.of("đăng","hoàn thành").contains(status)
                || (!link.isBlank()&&!link.equals(url))
                || (!formulaTime && !time.isBlank()&&!time.equals(expectedTime)))
            return result(State.REVIEW_SOURCE);
        // Remove ONLY result fields in a copy, to recover the original content fingerprint.
        List<String> copy=new ArrayList<>(live);
        while(copy.size()<25) copy.add("");
        copy.set(6,"Đăng"); copy.set(11,""); copy.set(12,"");
        var parsed=CompanySheetRows.parse(row,copy,allowMixedThreads);
        if(parsed.reason()!=CompanySheetRows.Reason.ELIGIBLE || !CompanySheetDraftRules.matchesFingerprint(parsed,fingerprint,allowMixedThreads))
            return result(State.REVIEW_SOURCE);
        if(status.equals("hoàn thành") && link.equals(url)) {
            if (formulaTime) return result(timeReady && !time.isBlank() ? State.ALREADY_WRITTEN : State.WAIT_FORMULA_TIME);
            if (time.equals(expectedTime)) return result(State.ALREADY_WRITTEN);
        }
        // A partial pre-existing receipt is ambiguous unless the link matches the job.
        if((status.equals("hoàn thành") || !time.isBlank()) && !link.equals(url))
            return result(State.REVIEW_SOURCE);
        Map<String,String> changes=new LinkedHashMap<>();
        if(!status.equals("hoàn thành")) changes.put("G"+row,"Hoàn thành");
        if(link.isBlank()) changes.put("L"+row,url);
        if(!formulaTime && time.isBlank()) changes.put("M"+row,expectedTime);
        return new Result(State.READY,Collections.unmodifiableMap(changes));
    }
    private static Result result(State state) { return new Result(state,Map.of()); }
}
