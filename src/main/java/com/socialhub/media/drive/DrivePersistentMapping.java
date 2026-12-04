package com.socialhub.media.drive;

import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Only called after the existing authorized plan is resolved. No URL-based permission grants. */
final class DrivePersistentMapping {
    interface Store {
        String find(UUID workspace, String key);
        void save(UUID workspace, String key, String url);
    }
    record Result(String url, boolean reused) {}
    static String lookup(Store store, UUID workspace, String key, Runnable verify, Predicate<String> valid) {
        verify.run();
        String url=store.find(workspace,key);
        if(url!=null && !valid.test(url)) throw new IllegalStateException("Invalid stored media delivery URL");
        return url;
    }
    static Result resolve(Store store, UUID workspace, String key, Runnable verify,
                          Supplier<String> upload, Predicate<String> valid) {
        String previous = lookup(store,workspace,key,verify,valid);
        if (previous != null) {
            return new Result(previous, true);
        }
        String url = upload.get();
        if (!valid.test(url)) throw new IllegalStateException("Invalid media delivery URL");
        verify.run(); // do not persist a mapping if the source changed during upload
        store.save(workspace, key, url);
        if(!url.equals(store.find(workspace,key))) throw new IllegalStateException("Conflicting media delivery receipt");
        return new Result(url, false);
    }
}
