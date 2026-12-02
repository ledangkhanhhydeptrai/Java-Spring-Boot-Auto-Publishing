package com.socialhub.maintenance;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class MaintenanceGateSmoke {
    private static final String TOKEN = "0123456789abcdef0123456789abcdef";
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    public static void main(String[] args) throws Exception {
        Files.deleteIfExists(MaintenanceGate.REQUEST);
        try {
            check(MaintenanceGate.snapshot().state().equals("OPEN"), "initial OPEN");
            var inFlight = MaintenanceGate.tryEnter();
            check(inFlight != null, "initial task admission");
            var temp = Files.createTempFile(MaintenanceGate.REQUEST.getParent(), "request-", ".tmp");
            Files.writeString(temp, TOKEN + "\n");
            Files.move(temp, MaintenanceGate.REQUEST, StandardCopyOption.ATOMIC_MOVE);
            check(MaintenanceGate.snapshot().state().equals("DRAINING"), "active task not drained");
            try (var pool = Executors.newFixedThreadPool(8)) {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 1000; i++) futures.add(pool.submit(() -> {
                    try (var lease = MaintenanceGate.tryEnter()) { return lease == null; }
                }));
                for (var f : futures) check(f.get(5, TimeUnit.SECONDS), "new admission during maintenance");
            }
            inFlight.close(); inFlight.close();
            var snapshot = MaintenanceGate.snapshot();
            check(snapshot.state().equals("DRAINED") && snapshot.active() == 0 && snapshot.token().equals(TOKEN), "drained after task completes");
            Files.writeString(MaintenanceGate.REQUEST, "bad request");
            check(MaintenanceGate.tryEnter() == null && MaintenanceGate.snapshot().state().equals("BLOCKED_INVALID"), "malformed request must fail closed");
            Files.delete(MaintenanceGate.REQUEST);
            Files.createDirectory(MaintenanceGate.REQUEST);
            check(MaintenanceGate.tryEnter() == null, "directory request must fail closed");
            Files.delete(MaintenanceGate.REQUEST);
            try (var resumed = MaintenanceGate.tryEnter()) { check(resumed != null, "resume admission"); }
            check(MaintenanceGate.snapshot().active() == 0, "no leaked leases");
            System.out.println("MAINTENANCE GATE SMOKE PASS (1000 blocked admissions, drain, invalid marker, resume)");
        } finally { Files.deleteIfExists(MaintenanceGate.REQUEST); }
    }
}
