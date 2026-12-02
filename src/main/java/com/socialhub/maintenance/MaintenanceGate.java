package com.socialhub.maintenance;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Process-local admission gate. The request file is owned by the VPS operator.
 * A lease covers the whole operation, not merely its database claim.
 * Do not remove the request file until deployment/rollback has finished.
 */
public final class MaintenanceGate {
    static final Path REQUEST = Path.of(System.getProperty("java.io.tmpdir"), "socialhub-maintenance.request");
    static final Path STATUS = REQUEST.resolveSibling("socialhub-maintenance.status");
    private static final Object MONITOR = new Object();
    private static long active;
    private static final String INVALID = "INVALID";

    private MaintenanceGate() {}

    // Null means OPEN. Any unreadable or malformed request fails closed.
    private static String request() {
        try {
            BasicFileAttributes a = Files.readAttributes(REQUEST, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile() || a.size() > 128) return INVALID;
            String token = Files.readString(REQUEST, StandardCharsets.US_ASCII).strip();
            return token.matches("[a-f0-9]{32,64}") ? token : INVALID;
        } catch (NoSuchFileException absent) {
            // The operator publishes requests using atomic rename in the same directory.
            return null;
        } catch (IOException | SecurityException failure) {
            return INVALID;
        }
    }

    public static Lease tryEnter() {
        synchronized (MONITOR) {
            if (request() != null) return null;
            active++;
            return new Lease();
        }
    }

    static Snapshot snapshot() {
        synchronized (MONITOR) {
            String token = request();
            String state = token == null ? "OPEN" : INVALID.equals(token) ? "BLOCKED_INVALID" : active == 0 ? "DRAINED" : "DRAINING";
            return new Snapshot(state, token == null ? "-" : token, active);
        }
    }

    record Snapshot(String state, String token, long active) {}

    public static final class Lease implements AutoCloseable {
        private boolean closed;
        private Lease() {}
        @Override public void close() {
            synchronized (MONITOR) {
                if (!closed) { closed = true; active--; }
            }
        }
    }
}
