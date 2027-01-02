package com.socialhub.media.drive;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Actual local child processes, independent of FFmpeg, credentials or database. */
public final class CompanyThreadsLocalVideoBudgetSmoke {
    private static int checks;
    private static void check(boolean ok,String what){
        if(!ok)throw new AssertionError(what);
        checks++;
    }
    private static List<String> child(Path output,Path pid,int bytes,int sleep,int exit) throws Exception {
        String executable=System.getProperty("os.name").startsWith("Windows")?"java.exe":"java";
        Path java=Path.of(System.getProperty("java.home"),"bin",executable);
        String cp=Path.of(CompanyThreadsLocalVideoBudgetSmoke.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        return List.of(java.toString(),"-cp",cp,Child.class.getName(),
                output.toString(),pid.toString(),String.valueOf(bytes),String.valueOf(sleep),String.valueOf(exit));
    }
    private static void dead(Path pid) throws IOException {
        check(Files.exists(pid),"child started and recorded PID");
        long id=Long.parseLong(Files.readString(pid));
        check(!ProcessHandle.of(id).map(ProcessHandle::isAlive).orElse(false),"child was reaped");
    }
    private static CompanyThreadsLocalVideo.ProcessFailure fail(List<String> command,Path path,long cap,
                                                                  Duration timeout,CompanyThreadsLocalVideo.FailureCode code) throws Exception {
        try {
            CompanyThreadsLocalVideo.run(command,null,path,cap,timeout);
            throw new AssertionError("expected "+code);
        } catch(CompanyThreadsLocalVideo.ProcessFailure ex){
            check(ex.code==code,"unexpected classification: "+ex.code+" vs "+code);
            check(ex.metrics.capBytes()==cap && ex.metrics.timeoutMs()==timeout.toMillis(),"exact policy metrics");
            check(ex.metrics.elapsedMs()>=0,"elapsed monotonic time");
            return ex;
        }
    }
    private static void interruption(Path dir) throws Exception {
        Path file=dir.resolve("interrupt.bin"),pid=dir.resolve("interrupt.pid");
        var command=child(file,pid,8,20000,0);
        var failure=new AtomicReference<Throwable>();
        Thread worker=new Thread(()->{
            try{
                CompanyThreadsLocalVideo.run(command,null,file,32,Duration.ofSeconds(15));
                failure.set(new AssertionError("interruption ignored"));
            }catch(CompanyThreadsLocalVideo.ProcessFailure ex){
                if(ex.code!=CompanyThreadsLocalVideo.FailureCode.INTERRUPTED || !Thread.currentThread().isInterrupted())
                    failure.set(new AssertionError("interrupt flag or failure lost",ex));
            }catch(Throwable ex){failure.set(ex);}
        });
        worker.start();
        try{
            long start=System.nanoTime();
            while((!Files.exists(file)||!Files.exists(pid)) && worker.isAlive()
                    && System.nanoTime()-start<TimeUnit.SECONDS.toNanos(8))Thread.sleep(20);
            check(Files.exists(file)&&Files.exists(pid),"child started for interruption");
            worker.interrupt();
            worker.join(7000);
            check(!worker.isAlive()&&failure.get()==null,"interruption preserved");
            // Interrupted wait may return before OS reaps the force-killed child.
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            long id=Long.parseLong(Files.readString(pid));
            while(ProcessHandle.of(id).map(ProcessHandle::isAlive).orElse(false)&&System.nanoTime()<until)Thread.sleep(20);
            dead(pid);
        }finally{
            if(worker.isAlive()){worker.interrupt();worker.join(7000);}
        }
    }
    private static void springConfiguration(String value,int expected) throws Exception {
        try(var context=new AnnotationConfigApplicationContext()){
            // Explicit local property source; no production configuration/network.
            var properties=value==null?Map.<String,Object>of():Map.<String,Object>of(
                    "app.media.drive-center.threads-local-video-encode-timeout-seconds",value);
            context.getEnvironment().getPropertySources().remove("systemEnvironment");
            context.getEnvironment().getPropertySources().remove("systemProperties");
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("video-budget-test",properties));
            // V114.13+ requires this bean even when the provider is disabled.
            context.register(com.socialhub.media.selfhost.SelfHostedMedia.class);
            context.registerBean(DriveMediaCenterService.class,()->new DriveMediaCenterService(null,null,null,null,null,null,null));
            try{context.refresh();}
            catch(BeanCreationException ex){
                check(expected<0 && ex.getMostSpecificCause() instanceof IllegalArgumentException,"invalid Spring config fails closed");
                return;
            }
            var field=DriveMediaCenterService.class.getDeclaredField("localVideoEncodeTimeoutSeconds");
            field.setAccessible(true);
            check(expected>=0 && field.getInt(context.getBean(DriveMediaCenterService.class))==expected,"Spring config injection");
        }
    }

    // Separate main has no dependency on production classes: works with Maven's split
    // target/test-classes and target/classes as well as the standalone smoke harness.
    public static final class Child {
        public static void main(String[] args) throws Exception {
            Files.writeString(Path.of(args[1]),Long.toString(ProcessHandle.current().pid()));
            Files.write(Path.of(args[0]),new byte[Integer.parseInt(args[2])]);
            Thread.sleep(Integer.parseInt(args[3]));
            System.exit(Integer.parseInt(args[4]));
        }
    }
    public static void main(String[] args) throws Exception {
        springConfiguration(null,360);
        springConfiguration("120",120);
        springConfiguration("361",-1);
        check(CompanyThreadsLocalVideo.encodeTimeout(60).equals(Duration.ofSeconds(60)),"min seconds");
        check(CompanyThreadsLocalVideo.encodeTimeout(360).equals(Duration.ofSeconds(360)),"unchanged max seconds");
        var service=new DriveMediaCenterService(null,null,null,null,null,null,null);
        service.localVideoEncodeTimeoutSeconds(120);
        service.archivedVideoEncodeTimeoutSeconds(600);
        service.archivedVideoEncodeTimeoutSeconds(360);
        for(int invalid:new int[]{0,59,601,Integer.MAX_VALUE}){
            try{service.archivedVideoEncodeTimeoutSeconds(invalid);throw new AssertionError("invalid archived budget accepted");}
            catch(IllegalArgumentException ex){checks++;}
        }
        for(int invalid:new int[]{-1,0,59,361,Integer.MAX_VALUE}){
            try{service.localVideoEncodeTimeoutSeconds(invalid);throw new AssertionError("invalid budget accepted");}
            catch(IllegalArgumentException ex){checks++;}
        }
        Path dir=Files.createTempDirectory("socialhub-video-budget-test-");
        try{
            Path file=dir.resolve("timeout.bin"),pid=dir.resolve("timeout.pid");
            var timeout=fail(child(file,pid,8,20000,0),file,32,Duration.ofSeconds(3),CompanyThreadsLocalVideo.FailureCode.PROCESS_TIMEOUT);
            check(timeout.metrics.elapsedMs()>=2950 && timeout.metrics.elapsedMs()<10000,"deadline enforced");
            check(timeout.metrics.outputBytes()==8,"partial bytes reported");
            dead(pid);
            var wrapped=new CompanyThreadsLocalVideo.PreparationFailure(CompanyThreadsLocalVideo.Stage.ENCODE,timeout);
            check(wrapped.code==CompanyThreadsLocalVideo.FailureCode.ENCODE_TIMEOUT
                    && wrapped.metrics.equals(timeout.metrics),"encoding timeout specificity");
            check(new CompanyThreadsLocalVideo.PreparationFailure(CompanyThreadsLocalVideo.Stage.INPUT_PROBE,timeout).code
                    ==CompanyThreadsLocalVideo.FailureCode.PROCESS_TIMEOUT,"probe timeout stays separate");

            for(int sleep:new int[]{20000,0}){
                file=dir.resolve("big-"+sleep+".bin");pid=dir.resolve("big-"+sleep+".pid");
                var large=fail(child(file,pid,64,sleep,0),file,32,Duration.ofSeconds(10),CompanyThreadsLocalVideo.FailureCode.OUTPUT_SIZE_LIMIT);
                check(large.metrics.outputBytes()==64,"actual oversized output reported");
                check(large.metrics.elapsedMs()<10000,"size limit precedes deadline");
                dead(pid);
            }

            file=dir.resolve("exit.bin");pid=dir.resolve("exit.pid");
            fail(child(file,pid,8,0,7),file,32,Duration.ofSeconds(8),CompanyThreadsLocalVideo.FailureCode.PROCESS_EXIT);
            dead(pid);
            file=dir.resolve("start.bin");
            fail(List.of(dir.resolve("missing-executable").toString()),file,32,Duration.ofSeconds(8),CompanyThreadsLocalVideo.FailureCode.PROCESS_START);
            check(!Files.exists(file),"process-start failure produced no output");

            file=dir.resolve("ok.bin");pid=dir.resolve("ok.pid");
            CompanyThreadsLocalVideo.run(child(file,pid,32,0,0),null,file,32,Duration.ofSeconds(8));
            check(Files.size(file)==32,"exact byte cap succeeds");
            dead(pid);
            interruption(dir);
        }finally{
            try(var files=Files.list(dir)){for(var f:files.toList())Files.deleteIfExists(f);}
            Files.deleteIfExists(dir);
        }
        System.out.println("LOCAL VIDEO PROCESS BUDGET: "+checks+" checks PASS");
    }
}
