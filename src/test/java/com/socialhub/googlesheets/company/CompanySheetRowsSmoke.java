package com.socialhub.googlesheets.company;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static com.socialhub.googlesheets.company.CompanySheetRows.Reason.*;

/** Standalone smoke test: run with JDK only, no credentials or external calls. */
public final class CompanySheetRowsSmoke {
    private static int checks;
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
    private static List<String> row() {
        List<String> r = new ArrayList<>(Collections.nCopies(25, ""));
        r.set(2, "Nội dung"); r.set(6, "Đăng"); r.set(10, "Single Photo");
        r.set(15, image(1)); return r;
    }
    private static String image(int i) { return "https://res.cloudinary.com/demo/image/upload/" + i + ".jpg"; }
    private static CompanySheetRows.Row parse(List<String> r) { return CompanySheetRows.parse(2, r); }
    public static void main(String[] args) throws Exception {
        checks = 0;
        CompanySheetRows.validateHeader(CompanySheetRows.HEADER); check(true, "header");
        var header = new ArrayList<>(CompanySheetRows.HEADER); header.set(13, "ignored");
        CompanySheetRows.validateHeader(header); check(true, "ignore N");
        header.set(6, "Other");
        try { CompanySheetRows.validateHeader(header); throw new AssertionError("bad header accepted"); }
        catch (IllegalArgumentException expected) { check(true, "reject wrong header"); }
        var r = row(); check(parse(r).reason()==ELIGIBLE && parse(r).content().equals("Nội dung"), "CTA optional");
        r.set(3, "CTA"); check(parse(r).content().equals("Nội dung\n\nCTA"), "join content");
        String fingerprint = parse(r).fingerprint(); r.set(8, "ignored"); r.set(9, "ignored"); r.set(7, "ignored");
        check(fingerprint.equals(parse(r).fingerprint()), "ignore routing columns");
        r.set(4, image(1)); check(parse(r).media().size()==1, "E does not duplicate structured media");
        r.set(6,"Hoàn thành"); check(parse(r).reason()==COMPLETED,"completed");
        r.set(6,"Đăng"); r.set(11,"https://example.test/post"); check(parse(r).reason()==EXISTING_LINK,"link exists");
        r.set(11,""); r.set(12,"10/12/2026 11:27:26"); check(parse(r).reason()==EXISTING_PUBLISH_TIME,"ambiguous result");
        r.set(12,""); r.set(6,"Chờ duyệt"); check(parse(r).reason()==NOT_APPROVED,"approval");
        r.set(6,"Đăng"); r.set(2,""); check(parse(r).reason()==MISSING_CONTENT,"main content");
        r=row(); r.set(15,""); r.set(4,image(1)); check(parse(r).reason()==MISSING_MEDIA,"E only requires review");
        r=row(); r.set(15,""); r.set(14,"https://drive.google.com/file/d/1234567890123456/view"); r.set(10,"Video");
        check(parse(r).reason()==ELIGIBLE && parse(r).mediaType().equals("VIDEO"), "typed Drive video");
        r.set(15,image(1)); check(parse(r).reason()==TYPE_MISMATCH,"mixed media");
        r=row(); r.set(10,"Carousel"); for(int i=15;i<25;i++) r.set(i,image(i));
        check(parse(r).reason()==ELIGIBLE && parse(r).media().size()==10,"10 images");
        r.set(24,r.get(15)); check(parse(r).reason()==INVALID_MEDIA,"duplicates");
        r=row(); r.set(15,"https://evil.example/a.jpg"); check(parse(r).reason()==INVALID_MEDIA,"untrusted host");
        r=row(); r.set(15,"https://res.cloudinary.com/demo/video/upload/1.mp4"); check(parse(r).reason()==INVALID_MEDIA,"wrong column");
        r=row(); r.set(10,"unknown"); check(parse(r).reason()==TYPE_MISMATCH,"unknown type");
        check(parse(List.of("42")).reason()==EMPTY,"STT-only template row");
        r=row(); check(CompanySheetRows.parse(10001,r).rowNumber()==10001,"preserve physical row");
        System.out.println("PASS " + checks + " synthetic parser checks");
        if (args.length==1) {
            // Offline fixture encodes each cell separately; no customer data printed.
            Map<CompanySheetRows.Reason,Integer> counts = new EnumMap<>(CompanySheetRows.Reason.class);
            int number=1;
            for(String line:Files.readAllLines(Path.of(args[0]),StandardCharsets.UTF_8)) {
                var cells=Arrays.stream(line.split("\t",-1)).map(x->new String(Base64.getDecoder().decode(x),StandardCharsets.UTF_8)).toList();
                if(number==1) CompanySheetRows.validateHeader(cells);
                else counts.merge(CompanySheetRows.parse(number,cells).reason(),1,Integer::sum);
                number++;
            }
            System.out.println("ACTUAL SAMPLE: rows="+(number-2)+" "+counts);
            if(counts.getOrDefault(ELIGIBLE,0)!=22 || counts.getOrDefault(COMPLETED,0)!=34) throw new AssertionError("sample counts");
        }
    }
}
