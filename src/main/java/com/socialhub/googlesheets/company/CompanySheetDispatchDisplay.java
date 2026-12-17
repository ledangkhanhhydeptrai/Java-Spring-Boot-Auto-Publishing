package com.socialhub.googlesheets.company;

import java.time.OffsetDateTime;

/** Read-only projection for a source without unsettled dispatch work. Never schedules jobs. */
final class CompanySheetDispatchDisplay {
    private CompanySheetDispatchDisplay() {}
    record View(String state, OffsetDateTime nextCheckAt, OffsetDateTime updatedAt) {}

    static View resolve(String dispatch, OffsetDateTime dispatchDue, OffsetDateTime dispatchUpdated,
                        String discovery, boolean scanning, OffsetDateTime discoveryDue, OffsetDateTime discoveryUpdated) {
        // The SQL projection emits this marker only for authorized, healthy discovery
        // and sources whose existing drafts all have proven written receipts.
        if (!"DISCOVERY_IDLE".equals(dispatch)) return new View(dispatch, dispatchDue, dispatchUpdated);
        if (scanning) return new View("SCANNING", null, discoveryUpdated);
        String state = switch (discovery == null ? "" : discovery) {
            case "WAIT_NEXT_CYCLE" -> "WAIT_NEW_CONTENT";
            case "" -> "WAIT_SCAN";
            default -> discovery;
        };
        return new View(state, discoveryDue, discoveryUpdated);
    }
}
