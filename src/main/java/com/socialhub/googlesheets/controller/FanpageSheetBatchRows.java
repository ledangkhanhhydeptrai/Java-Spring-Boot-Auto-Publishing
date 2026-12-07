package com.socialhub.googlesheets.controller;

import com.socialhub.excelimport.service.implement.ExcelMediaList;
import com.socialhub.googlesheets.service.SheetPlatformStatus;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.regex.Pattern;
import java.text.Normalizer;

/** Pure Sheet selection. No provider calls, no source rewrites. */
public final class FanpageSheetBatchRows {
    private FanpageSheetBatchRows() {}
    public record Page(UUID id,String name) {}
    public record Row(int number,List<String> cells) {}
    public record Rejected(int row,String reason) {}
    public record Selection(Map<UUID,List<Row>> groups,List<Rejected> rejected,int total) {}
    private static final Pattern NAME=Pattern.compile("^\\[([^\\]]{2,100})\\]");
    public static String cell(List<String> cells,int index) {
        return cells!=null && index>=0 && cells.size()>index && cells.get(index)!=null ? cells.get(index).trim():"";
    }
    public static String norm(String s) {
        return Normalizer.normalize(s==null?"":s.trim(),Normalizer.Form.NFD).replaceAll("\\p{M}","")
                .replace('đ','d').replace('Đ','D').toLowerCase(Locale.ROOT).replaceAll("\\s+"," ").trim();
    }
    static String topic(String value) {
        var matcher=NAME.matcher(value.trim());
        return value.startsWith("[")?(matcher.find()?norm(matcher.group(1)):""):norm(value);
    }
    /** Optional admin-configured default for exactly one workspace and Sheet connection. */
    static UUID configuredTarget(String config, UUID workspace, UUID connection) {
        if (config == null || config.isBlank()) return null;
        String[] parts = config.trim().split("/", -1);
        if (parts.length != 3) throw new IllegalArgumentException("Invalid Fanpage source target scope");
        UUID w = UUID.fromString(parts[0]);
        UUID c = UUID.fromString(parts[1]);
        UUID p = UUID.fromString(parts[2]);
        return w.equals(workspace) && c.equals(connection) ? p : null;
    }
    static List<Page> matchingPages(List<Page> pages, String rawTopic, UUID target) {
        String raw = Objects.toString(rawTopic, "").trim();
        String key = topic(raw);
        var named = pages.stream().filter(p -> norm(p.name()).equals(key)).toList();
        if (target == null) return named;
        var selected = pages.stream().filter(p -> p.id().equals(target)).toList();
        if (selected.size() != 1 || raw.isBlank()) return List.of();
        // Explicit row-level routing or a recognized page name must not conflict with the configured target.
        if (raw.startsWith("[") || !named.isEmpty()) {
            return named.size() == 1 && named.getFirst().id().equals(target) ? selected : List.of();
        }
        return selected;
    }
    public static boolean header(List<String> c) {
        String first=norm(cell(c,0));
        if (!first.isEmpty() && !"stt".equals(first)) return false;
        String[] expected={"noi dung","topic","anh 1","anh 2","ngay dang","trang thai","link bai da dang","link facebook"};
        for(int i=0;i<expected.length;i++) if(!expected[i].equals(norm(cell(c,i+1))))return false;
        return true;
    }
    static boolean dateValid(String value) {
        if(value==null||value.isBlank())return false;
        for(String format:List.of("dd-MM-uuuu","d-M-uuuu","d/M/uuuu","uuuu-MM-dd")) {
            try { LocalDate.parse(value.trim(),DateTimeFormatter.ofPattern(format).withResolverStyle(ResolverStyle.STRICT));return true; }
            catch(java.time.DateTimeException ignored) {}
        }
        return false;
    }
    // M is optional. Never interpret unrelated user data in J/K/L as a media type.
    static int mediaColumn(List<String> header) { return "loai media".equals(norm(cell(header,12)))?12:-1; }
    static String explicitType(List<String> cells,int column) { return cell(cells,column).toUpperCase(Locale.ROOT); }
    static List<ExcelMediaList.Item> media(List<String> cells,int column) {
        String type=explicitType(cells,column);
        if (!type.isEmpty() && !Set.of("TEXT","IMAGE","VIDEO","REEL").contains(type))
            throw new IllegalArgumentException("Loại media phải là TEXT, IMAGE, VIDEO hoặc REEL");
        var parsed=ExcelMediaList.parse(cell(cells,3),cell(cells,4),"TEXT".equals(type)?"":type);
        boolean images=parsed.stream().allMatch(m->"IMAGE".equals(m.mediaType()));
        if (!images && (parsed.size()!=1 || !Set.of("VIDEO","REEL").contains(parsed.getFirst().mediaType())))
            throw new IllegalArgumentException("Chỉ chấp nhận ảnh hoặc một VIDEO/REEL, không trộn loại");
        if ("TEXT".equals(type) && !parsed.isEmpty() || !type.isEmpty() && !"TEXT".equals(type) &&
            (parsed.isEmpty() || parsed.stream().anyMatch(m->!type.equals(m.mediaType()))))
            throw new IllegalArgumentException("Link và loại media không khớp");
        return parsed;
    }
    static boolean publicVideo(String raw) {
        if(raw==null||raw.isBlank())return false;
        try {var u=java.net.URI.create(raw);return "https".equalsIgnoreCase(u.getScheme())
                && "res.cloudinary.com".equalsIgnoreCase(u.getHost()) && u.getUserInfo()==null
                && u.getPort()==-1 && u.getFragment()==null && u.getPath()!=null && u.getPath().contains("/video/upload/");}
        catch(IllegalArgumentException ex){return false;}
    }
    static boolean matchesMedia(List<String> header,List<String> source,List<String[]> refs) {
        if(source==null)return false;
        try {
            var items=media(source,mediaColumn(header));
            if(items.size()!=refs.size())return false;
            for(int i=0;i<items.size();i++) {
                var m=items.get(i);var r=refs.get(i);
                String url=Objects.toString(m.sourceUrl(),"");
                String pub=Objects.toString(m.publicUrl(),"");
                if(!Objects.equals(m.mediaType(),r[2]) || !( (!url.isBlank() && (url.equals(r[0])||url.equals(r[1]))) || (!pub.isBlank() && (pub.equals(r[0])||pub.equals(r[1]))))) return false;
            }
            return true;
        }catch(IllegalArgumentException ex){return false;}
    }
    private static boolean multiImportable(List<String> cells,int column) {
        try {
            String type=explicitType(cells,column);
            if(!Set.of("","IMAGE","VIDEO","REEL").contains(type)) return false;
            var items=ExcelMediaList.parse(cell(cells,3),cell(cells,4),type);
            return !items.isEmpty() && (type.isBlank() || items.stream().allMatch(x->type.equals(x.mediaType()) || (x.sourceUrl()!=null && x.sourceUrl().contains("drive.google.com/"))));
        }catch(IllegalArgumentException e){return false;}
    }
    public static Selection select(List<Row> all,List<Page> pages,Set<String> existing) {return select(all,pages,existing,-1);}
    public static Selection select(List<Row> all,List<Page> pages,Set<String> existing,int typeColumn) {return select(all,pages,existing,typeColumn,false);}
    public static Selection select(List<Row> all,List<Page> pages,Set<String> existing,int typeColumn,boolean multi) {
        return select(all,pages,existing,typeColumn,multi,null);
    }
    static Selection select(List<Row> all,List<Page> pages,Set<String> existing,int typeColumn,boolean multi,UUID target) {
        Map<String,Integer> count=new HashMap<>();
        for(Row r:all){String content=cell(r.cells(),1);if(!content.isEmpty())count.merge(content,1,Integer::sum);}
        Map<UUID,List<Row>> groups=new LinkedHashMap<>();List<Rejected> rejected=new ArrayList<>();
        for(Row r:all){
            var c=r.cells();String content=cell(c,1),reason=null;var matches=matchingPages(pages,cell(c,2),target);
            if(content.isEmpty())reason="Thiếu nội dung";
            else if(!SheetPlatformStatus.fanpageEligible(cell(c,6),cell(c,7),cell(c,8),cell(c,11)))reason="Đã đăng hoặc chưa rõ lịch sử";
            else if(count.getOrDefault(content,0)!=1||existing.contains(content))reason="Nội dung đã tồn tại hoặc trùng nguồn";
            else if(matches.size()!=1)reason=target==null?"Topic không khớp duy nhất một Fanpage CONNECTED":"Fanpage đích không CONNECTED hoặc Topic xung đột/để trống";
            else if(!dateValid(cell(c,5)))reason="Ngày F không hợp lệ";
            if(reason==null)try{media(c,typeColumn);}catch(IllegalArgumentException ex){
                if(!multi || !multiImportable(c,typeColumn)) reason="Media D/E không hợp lệ: "+ex.getMessage();
            }
            if(reason!=null)rejected.add(new Rejected(r.number(),reason));else groups.computeIfAbsent(matches.getFirst().id(),x->new ArrayList<>()).add(r);
        }
        Map<UUID,List<Row>> immutable=new LinkedHashMap<>();groups.forEach((k,v)->immutable.put(k,List.copyOf(v)));
        return new Selection(Collections.unmodifiableMap(immutable),List.copyOf(rejected),all.size());
    }
}
