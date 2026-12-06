package com.socialhub.media.drive;

import java.util.*;

/** Independent direct grants and explicitly delegated roots; no provider-readable URL is a grant. */
final class DriveGrantPolicy {
    record Entry(String root, boolean ownApproved, boolean otherApproved, boolean ownRevoked,
                 boolean sharedActive, boolean sharedRevoked) {}
    record Grants(Set<String> allowed, Set<String> denied) {}
    private DriveGrantPolicy() {}
    static Grants resolve(Collection<Entry> entries) {
        Set<String> allowed=new HashSet<>(), reserved=new HashSet<>(), revoked=new HashSet<>();
        for(var entry:entries) {
            if(entry.ownApproved() || entry.sharedActive()) allowed.add(entry.root());
            if(entry.otherApproved()) reserved.add(entry.root());
            if(entry.ownRevoked() || entry.sharedRevoked()) revoked.add(entry.root());
        }
        // Explicitly shared exact root is not a foreign reservation. Revocation still wins.
        reserved.removeAll(allowed);
        reserved.addAll(revoked);
        allowed.removeAll(reserved);
        return new Grants(Set.copyOf(allowed),Set.copyOf(reserved));
    }
}
