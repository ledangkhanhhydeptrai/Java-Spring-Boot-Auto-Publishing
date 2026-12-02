package com.socialhub.maintenance;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Local status only: no public maintenance-control endpoint or database mutation. */
@Component
public class MaintenanceStatus {
    private static final Logger log = LoggerFactory.getLogger(MaintenanceStatus.class);
    private volatile boolean ready;
    private boolean writeFailed;

    @EventListener(ApplicationReadyEvent.class)
    public void ready() { ready = true; }

    @Scheduled(initialDelay = 1000, fixedDelay = 1000)
    public void publish() {
        if (!ready) return;
        var s = MaintenanceGate.snapshot();
        Path temp = null;
        try {
            // Do not write status files continuously when not in maintenance.
            if ("OPEN".equals(s.state())) {
                Files.deleteIfExists(MaintenanceGate.STATUS);
                return;
            }
            temp = Files.createTempFile(MaintenanceGate.STATUS.getParent(), "socialhub-maintenance-", ".tmp");
            Files.writeString(temp, s.state() + " " + s.token() + " " + ProcessHandle.current().pid() + " "
                    + System.currentTimeMillis() + " " + s.active() + "\n", StandardCharsets.US_ASCII);
            Files.move(temp, MaintenanceGate.STATUS, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            writeFailed = false;
        } catch (IOException | SecurityException failure) {
            if (!writeFailed) log.warn("Maintenance status unavailable; deployment must remain blocked", failure);
            writeFailed = true;
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
        }
    }
}
