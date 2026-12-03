package com.socialhub.media.drive;
import java.util.*;
/** Legacy allowlists take precedence. Never expose roots reserved to another workspace. */
public final class DriveRootPolicy {
    private DriveRootPolicy() {}
    public static Set<String> effective(UUID workspace, Map<UUID,Set<String>> configured, Collection<String> approved) {
        var reserved=new HashSet<String>();
        configured.forEach((id,roots)->{ if(!id.equals(workspace)) reserved.addAll(roots); });
        var result=new HashSet<>(approved);
        result.removeAll(reserved);
        result.addAll(configured.getOrDefault(workspace,Set.of()));
        return Set.copyOf(result);
    }
}
