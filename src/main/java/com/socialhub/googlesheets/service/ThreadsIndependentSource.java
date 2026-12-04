package com.socialhub.googlesheets.service;

import java.util.ArrayList;
import java.util.List;

/** Source status columns are shared metadata, not this Workspace's publication ledger. */
public final class ThreadsIndependentSource {
    private ThreadsIndependentSource() {}
    public static List<String> importCells(List<String> original) {
        if (original.size() != 13) throw new IllegalArgumentException("Expected padded A:M cells");
        var cells = new ArrayList<>(original);
        cells.set(6, "Chưa đăng");
        cells.set(7, "");
        cells.set(8, "");
        cells.set(11, ""); // group permalink is not a Threads source input
        return List.copyOf(cells);
    }
    public static String hashInput(String content, String topic, String first, String second, String date) {
        var value=new StringBuilder("THREADS_ISOLATED_V1");
        for (String part : List.of(content,topic,first,second,date)) value.append('|').append(part.length()).append(':').append(part);
        return value.toString();
    }
}
