package com.socialhub.googlesheets.company;

import java.util.List;
import java.util.UUID;
import java.util.function.Function;

/** Opt-in dispatch pilot for eligible workspaces. Each parallel batch stays within one workspace. */
final class CompanySheetScalePilot {
    private final boolean active;
    private final int workers;

    CompanySheetScalePilot(boolean requested, int workers, boolean strictMapping, boolean threadsEnabled) {
        this.active = requested && strictMapping && threadsEnabled && workers >= 2 && workers <= 4;
        this.workers = active ? workers : 1;
    }

    boolean active() { return active; }
    int selectionLimit() { return workers; }

    <T> List<T> batch(List<T> due, Function<T, UUID> workspaceOf, Function<T, String> platformOf) {
        if (due.isEmpty()) return List.of();
        T first = due.getFirst();
        UUID workspace = workspaceOf.apply(first);
        if (!active || workspace == null || !"THREADS".equals(platformOf.apply(first))) return List.of(first);
        // Preserve due order and avoid mixing tenants or platforms within a parallel batch.
        return due.stream().takeWhile(source -> workspace.equals(workspaceOf.apply(source)) && "THREADS".equals(platformOf.apply(source)))
                .limit(workers).toList();
    }
}
