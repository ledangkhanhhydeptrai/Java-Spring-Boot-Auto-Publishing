package com.socialhub.media.drive;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Non-blocking, bounded admission for one Media Center JVM. No provider I/O under monitor. */
final class DriveMediaAdmission {
    private final int maxActive, maxUploads;
    private final Set<UUID> active = new HashSet<>();
    private int uploads;

    DriveMediaAdmission(int maxActive, int maxUploads) {
        if (maxActive < 1 || maxUploads < 1 || maxUploads > maxActive)
            throw new IllegalArgumentException("Invalid media admission limits");
        this.maxActive = maxActive;
        this.maxUploads = maxUploads;
    }

    synchronized Lease tryEnter(UUID workspace, boolean upload) {
        Objects.requireNonNull(workspace);
        if (active.contains(workspace) || active.size() >= maxActive || (upload && uploads >= maxUploads))
            return null;
        active.add(workspace);
        if (upload) uploads++;
        return new Lease(workspace, upload);
    }

    final class Lease implements AutoCloseable {
        private final UUID workspace;
        private final boolean upload;
        private boolean closed;
        private Lease(UUID workspace, boolean upload) {
            this.workspace = workspace;
            this.upload = upload;
        }
        @Override public void close() {
            synchronized (DriveMediaAdmission.this) {
                if (closed) return;
                closed = true;
                active.remove(workspace);
                if (upload) uploads--;
            }
        }
    }
}
