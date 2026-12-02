package com.socialhub.googlesheets.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Stable exact B..F and optional M source fingerprint, independent of G/H/I/L. */
public final class FanpageMediaSource {
    private FanpageMediaSource() {}
    public static String hash(List<String> header,List<String> cells) {
        StringBuilder raw=new StringBuilder();
        for(int i=1;i<=5;i++) {
            String v=cells!=null&&i<cells.size()?Objects.toString(cells.get(i),"").trim():"";
            raw.append(v.length()).append(':').append(v).append(';');
        }
        for(List<String> source:List.of(header==null?List.<String>of():header,cells==null?List.<String>of():cells)) {
            String v=source.size()>12?Objects.toString(source.get(12),"").trim():"";
            raw.append(v.length()).append(':').append(v).append(';');
        }
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.toString().getBytes(StandardCharsets.UTF_8))); }
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
}
