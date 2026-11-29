package com.socialhub.media;

import com.socialhub.excelimport.service.implement.ExcelMediaList;

import java.util.*;
import java.util.stream.*;

public class TestExcelMediaList {
    static int n;

    static void ok(boolean x, String name) {
        if (!x) throw new AssertionError(name);
        n++;
        System.out.println("PASS " + name);
    }

    static String img(int i) {
        return "https://res.cloudinary.com/demo/image/upload/" + i + ".jpg";
    }

    static String vid(int i) {
        return "https://res.cloudinary.com/demo/video/upload/" + i + ".mp4";
    }

    static void reject(String a, String b, String type, String name) {
        try {
            ExcelMediaList.parse(a, b, type);
        } catch (IllegalArgumentException e) {
            ok(true, name);
            return;
        }
        throw new AssertionError(name);
    }

    public static void main(String[] args) {
        ok(ExcelMediaList.parse("", null, "").isEmpty(), "text, blank media");
        var images = ExcelMediaList.parse(img(1) + "\n" + img(2), img(3) + "\r\n" + img(4), null);
        ok(images.size() == 4 && images.get(3).sourceUrl().equals(img(4)), "four ordered images D then E");
        var many = ExcelMediaList.parse(IntStream.range(0, 125).mapToObj(TestExcelMediaList::img).collect(Collectors.joining("\n")), "", null);
        ok(many.size() == 125, "125 images preserved at import, not a publish permission");
        ok(ExcelMediaList.parse(vid(1), vid(2), "").stream().allMatch(m -> m.mediaType().equals("VIDEO")), "multiple videos");
        var mixed = ExcelMediaList.parse(img(1) + "\n" + vid(1), img(2), "");
        ok(mixed.stream().map(ExcelMediaList.Item::mediaType).toList().equals(List.of("IMAGE", "VIDEO", "IMAGE")), "mixed media order");
        ok(mixed.get(1).publicUrl().equals(vid(1)), "direct video delivery URL reused");
        ok(ExcelMediaList.parse(vid(1), "", "REEL").getFirst().mediaType().equals("REEL"), "explicit single reel");
        reject(vid(1), vid(2), "REEL", "reject multi reel");
        reject(vid(1), img(1), "REEL", "reject reel with image");
        reject("", "", "REEL", "reject missing reel");
        var drive = ExcelMediaList.parse("https://drive.google.com/file/d/abcdef123456/view", "", null).getFirst();
        ok(drive.publicUrl() == null && drive.mediaType().equals("IMAGE"), "Drive stays unprepared for legacy image validation");
        reject(img(1), "https://example.com/video.mp4", "", "reject entire row with unsupported source");
        reject("https://res.cloudinary.com.evil.test/demo/video/upload/a.mp4", "", "", "reject spoofed host");
        reject("https://res.cloudinary.com/demo/video/upload/../a.mp4", "", "", "reject traversal");
        reject(img(1) + " " + img(2), "", "", "reject multiple URL on one line");
        ok(ExcelMediaList.parse("  " + img(1) + "\n\n", null, null).size() == 1, "ignore blank lines");
        System.out.println("TOTAL " + n + "/" + n + " actual parser checks");
    }
}
