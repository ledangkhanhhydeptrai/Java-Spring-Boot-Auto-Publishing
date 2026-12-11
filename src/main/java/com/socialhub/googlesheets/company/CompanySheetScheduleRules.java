package com.socialhub.googlesheets.company;

import java.time.Instant;
import java.util.*;
/** Read-only next-wave planning; no job reservation or Meta quota guarantee. */
public final class CompanySheetScheduleRules {
    private CompanySheetScheduleRules() {}
    public record Account(UUID id, String identity, List<Instant> usage, boolean blocked) {}
    public record Candidate(int row, UUID postId) {}
    public record Slot(UUID accountId, Instant at) {}
    public record Assignment(int row, UUID postId, UUID accountId, Instant proposedAt) {}

    public static Instant nextSlot(Instant now, List<Instant> usage, int cap) {
        if (cap < 1 || cap > 100) throw new IllegalArgumentException("Invalid local cap");
        List<Instant> sorted = usage.stream().sorted().toList();
        Instant due = now.plusSeconds(360);
        if (!sorted.isEmpty()) {
            Instant pace = sorted.get(sorted.size()-1).plusSeconds(300);
            if (pace.isAfter(due)) due = pace;
        }
        // Count all recorded attempts and fallback publications; release only after 24h.
        for (int i=0; i<sorted.size(); i++) {
            if (sorted.size()-i < cap) break;
            Instant release = sorted.get(i).plusSeconds(86401);
            if (release.isAfter(due)) due=release;
        }
        return due;
    }

    public static List<Assignment> nextWave(Instant now, int cap, List<Candidate> rows, List<Account> accounts) {
        // Accounts linked more than once must not multiply the available slots.
        Map<String,List<Account>> aliases = new TreeMap<>();
        for (Account a:accounts) {
            if (a.identity()==null || a.identity().isBlank()) continue;
            aliases.computeIfAbsent(a.identity(), k->new ArrayList<>()).add(a);
        }
        List<Slot> slots = new ArrayList<>();
        for (var group:aliases.values()) {
            if (group.stream().anyMatch(Account::blocked)) continue;
            Account a=group.stream().min(Comparator.comparing(x->x.id().toString())).orElseThrow();
            // The DB query supplies the same global usage for each alias; disagreement blocks.
            if (group.stream().anyMatch(x->!x.usage().equals(a.usage()))) continue;
            slots.add(new Slot(a.id(),nextSlot(now,a.usage(),cap)));
        }
        slots.sort(Comparator.comparing(Slot::at).thenComparing(x->x.accountId().toString()));
        List<Candidate> ordered=rows.stream().sorted(Comparator.comparingInt(Candidate::row)).toList();
        Set<UUID> seen=new HashSet<>();
        List<Assignment> result=new ArrayList<>();
        int i=0;
        for (Candidate row:ordered) {
            if (i>=slots.size()) break;
            if (!seen.add(row.postId())) continue;
            Slot slot=slots.get(i++);
            result.add(new Assignment(row.row(),row.postId(),slot.accountId(),slot.at()));
        }
        return List.copyOf(result);
    }
}
