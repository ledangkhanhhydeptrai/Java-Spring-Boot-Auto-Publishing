package com.socialhub.media.drive;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
public class DrivePersistentMappingCheck {
    static int count;
    static void check(boolean ok){if(!ok)throw new AssertionError("check "+(count+1));count++;}
    static void reject(Runnable r){try{r.run();throw new AssertionError("expected rejection");}catch(IllegalStateException e){count++;}}
    public static void main(String[] args){
        Map<String,String> rows=new HashMap<>();
        var store=new DrivePersistentMapping.Store(){public String find(UUID w,String k){return rows.get(w+"/"+k);}public void save(UUID w,String k,String u){rows.putIfAbsent(w+"/"+k,u);}};
        UUID a=UUID.randomUUID(), b=UUID.randomUUID(); AtomicInteger uploads=new AtomicInteger(), verifies=new AtomicInteger();
        Runnable verify=verifies::incrementAndGet; java.util.function.Supplier<String> upload=()->"url"+uploads.incrementAndGet();
        java.util.function.Predicate<String> valid=x->x!=null&&x.startsWith("url");
        var first=DrivePersistentMapping.resolve(store,a,"revision1",verify,upload,valid);
        check(!first.reused()&&uploads.get()==1&&verifies.get()==2);
        var second=DrivePersistentMapping.resolve(store,a,"revision1",verify,upload,valid);
        check(second.reused()&&second.url().equals(first.url())&&uploads.get()==1&&verifies.get()==3);
        check(!DrivePersistentMapping.resolve(store,b,"revision1",verify,upload,valid).reused()&&uploads.get()==2);
        check(!DrivePersistentMapping.resolve(store,a,"revision2",verify,upload,valid).reused()&&uploads.get()==3);
        reject(()->DrivePersistentMapping.resolve(store,a,"revision1",()->{throw new IllegalStateException();},upload,valid));
        check(uploads.get()==3);
        reject(()->DrivePersistentMapping.resolve(store,a,"invalid",verify,()->"bad",valid));
        check(store.find(a,"invalid")==null);
        AtomicInteger calls=new AtomicInteger();
        reject(()->DrivePersistentMapping.resolve(store,a,"changed",()->{if(calls.incrementAndGet()==2)throw new IllegalStateException();},upload,valid));
        check(store.find(a,"changed")==null);
        rows.put(a+"/corrupt","bad");
        reject(()->DrivePersistentMapping.resolve(store,a,"corrupt",verify,upload,valid));
        int prior=uploads.get();
        check(DrivePersistentMapping.lookup(store,a,"revision1",verify,valid).equals(first.url()));
        check(DrivePersistentMapping.lookup(store,a,"missing",verify,valid)==null);
        reject(()->DrivePersistentMapping.lookup(store,a,"corrupt",verify,valid));
        reject(()->DrivePersistentMapping.lookup(store,b,"revision1",()->{throw new IllegalStateException();},valid));
        check(uploads.get()==prior);
        var conflicting=new DrivePersistentMapping.Store(){public String find(UUID w,String k){return rows.get(w+"/"+k);}public void save(UUID w,String k,String u){rows.put(w+"/"+k,"url-other");}};
        reject(()->DrivePersistentMapping.resolve(conflicting,a,"conflict",verify,()->"url-new",valid));
        System.out.println(count+" mapping checks PASS");
    }
}
