package com.socialhub.googlesheets.company;

import java.text.Normalizer;
import java.util.*;

/** Physical -> logical company columns. Never infer roles from position or cell contents. */
record CompanySheetColumnLayout(List<Integer> columns) {
    static final int MAX_COLUMNS = 128;
    private static final int UNUSED = 13;
    // The approval and result contract must always exist. Explicit post type
    // remains necessary for text-only rows; the row parser infers media types
    // when the type column is absent. Sheet-mapped accounts still require a key.
    private static final Set<Integer> REQUIRED = Set.of(2,6,11,12);
    private static final Map<String,Integer> ROLES = roles();

    CompanySheetColumnLayout {
        columns = List.copyOf(columns);
        if (columns.size() != CompanySheetRows.COLUMN_COUNT || columns.get(UNUSED) != -1)
            throw new IllegalArgumentException("Invalid layout");
        var used = new HashSet<Integer>();
        for (int i=0;i<columns.size();i++) {
            int col = columns.get(i);
            if (col == -1 && !REQUIRED.contains(i)) continue;
            if (col<0 || col>=MAX_COLUMNS || !used.add(col))
                throw new IllegalArgumentException("Invalid layout");
        }
    }
    private static Map<String,Integer> roles() {
        Map<String,Integer> roles = new HashMap<>();
        for (int i=0;i<CompanySheetRows.HEADER.size();i++)
            if(i!=UNUSED) alias(roles,i,CompanySheetRows.HEADER.get(i));
        // Explicit semantic equivalents only. Normalization handles case,
        // accents, Unicode whitespace and common punctuation/underscores.
        alias(roles,0,"Số thứ tự","No","Index","Serial number");
        alias(roles,1,"Tiêu đề","Chủ đề bài viết","Subject","Title");
        alias(roles,2,"Nội dung","Nội dung bài viết","Nội dung đăng","Nội dung chính bài viết",
                "Caption","Post content","Main content","Content","Post text");
        alias(roles,3,"CTA","Cuối bài đăng","Cuối bài đăng CTA","Lời kêu gọi hành động","Call to action");
        alias(roles,4,"Link media tổng","Link tổng media","Tổng hợp link media","Gộp link ảnh video",
                "Media links","Media URLs","Aggregate media");
        alias(roles,5,"Threads topic","Topic Threads","Chủ đề Threads","Post topic");
        alias(roles,6,"Duyệt bài","Duyệt bài đăng","Trạng thái duyệt","Trạng thái duyệt đăng",
                "Approval status","Publish approval","Posting approval","Approval");
        alias(roles,7,"ID check","Check ID");
        alias(roles,8,"Page ID","Threads User ID","ID trang");
        alias(roles,9,"Account key","Mã tài khoản","Khóa tài khoản","Account code");
        alias(roles,10,"Loại bài","Định dạng bài viết","Post type","Media type","Post format");
        alias(roles,11,"Link bài đã đăng","Link bài đăng","URL bài đã đăng","URL bài đăng",
                "Link Threads đã đăng","Link bài viết Threads","Published URL","Published post URL",
                "Post permalink","Permalink");
        alias(roles,12,"Thời gian đã đăng","Ngày giờ đã đăng","Ngày đã đăng","Giờ đã đăng",
                "Thời điểm đăng","Published at","Published time","Publication time");
        alias(roles,14,"Video","Video URL","Video link","Link video 1","Video 1","URL video");
        for(int n=1;n<=10;n++) {
            int i=14+n;
            alias(roles,i,"Ảnh "+n,"Ảnh"+n,"Link ảnh "+n,"URL ảnh "+n,
                    "Image "+n,"Image"+n,"Photo "+n,"Photo"+n,
                    "Image URL "+n,"Image link "+n,"Photo URL "+n,"Photo link "+n);
        }
        alias(roles,15,"Ảnh","Link ảnh","Image","Photo","Image URL","Photo URL",
                "Image 1 (cover)","Photo 1 (cover)");
        return Map.copyOf(roles);
    }
    private static void alias(Map<String,Integer> roles,int logical,String... labels) {
        for(String label:labels){
            Integer old=roles.putIfAbsent(key(label),logical);
            if(old!=null && old!=logical) throw new IllegalStateException("Ambiguous header alias: "+label);
        }
    }
    static String key(String value) {
        return Normalizer.normalize(Objects.toString(value,""),Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+","").toLowerCase(Locale.ROOT).replace('đ','d')
                .replaceAll("[^\\p{L}\\p{N}]+"," ").strip();
    }
    static Integer role(String header) { return ROLES.get(key(header)); }
    // Don't silently discard likely attachment columns or unknown account/CTA
    // fields. Explicit auxiliary labels are non-publishing metadata.
    private static boolean suspicious(String header) {
        String k=key(header);
        if(Set.of("anh dai dien","thumbnail","preview image","media preview",
                "noi dung phu","noi dung tham khao","secondary content","reference content").contains(k)) return false;
        return k.matches("(?:(?:link|url) )?(?:anh|image|photo|video|media|attachment)(?: *[0-9]+.*| .*)?")
                || k.matches("(?:(?:threads|social) )?(?:account|page id|account key|tai khoan|ma tai khoan)(?: .*)?")
                || k.matches("(?:cta|cuoi bai dang|loi keu goi)(?: .*)?");
    }
    static CompanySheetColumnLayout resolve(List<String> header) {
        if(header.size()>MAX_COLUMNS) throw new IllegalArgumentException("Company sheet exceeds 128 columns");
        List<Integer> result=new ArrayList<>(Collections.nCopies(CompanySheetRows.COLUMN_COUNT,-1));
        for(int physical=0;physical<header.size();physical++){
            Integer logical=role(header.get(physical));
            if(logical==null) {
                if(suspicious(header.get(physical)))
                    throw new IllegalArgumentException("Không nhận diện được cột media/tài khoản/CTA: "+letter(physical));
                continue;
            }
            if(result.get(logical)!=-1) throw invalid(logical);
            result.set(logical,physical);
        }
        for(int logical:REQUIRED)
            if(result.get(logical)<0) throw invalid(logical);
        return new CompanySheetColumnLayout(result);
    }
    private static IllegalArgumentException invalid(int logical) {
        return new IllegalArgumentException("Sai header cột "+(char)('A'+logical)
                +"; cần "+CompanySheetRows.HEADER.get(logical)+" (thiếu hoặc trùng)");
    }
    static CompanySheetColumnLayout legacy() { return resolve(CompanySheetRows.HEADER); }
    int physical(int logical) { return columns.get(logical); }
    List<String> project(List<String> raw) {
        if(raw.size()>MAX_COLUMNS) throw new IllegalArgumentException("Unexpected cells");
        List<String> canonical=new ArrayList<>(columns.size());
        for(int physical:columns)
            canonical.add(physical>=0&&physical<raw.size()?Objects.toString(raw.get(physical),""):"");
        return List.copyOf(canonical);
    }
    static String letter(int col) {
        if(col<0||col>=MAX_COLUMNS) throw new IllegalArgumentException("Invalid column");
        StringBuilder b=new StringBuilder();
        for(int n=col+1;n>0;n=(n-1)/26) b.insert(0,(char)('A'+(n-1)%26));
        return b.toString();
    }
    Map<String,String> physicalCells(int row,Map<String,String> logical) {
        Map<String,String> result=new LinkedHashMap<>();
        for(var e:logical.entrySet()){
            String k=e.getKey();
            if(k==null||k.length()<2||!k.substring(1).equals(Integer.toString(row))||"GLM".indexOf(k.charAt(0))<0)
                throw new IllegalArgumentException("Unsafe result cell");
            result.put(letter(physical(k.charAt(0)-'A'))+row,e.getValue());
        }
        return Map.copyOf(result);
    }
}
