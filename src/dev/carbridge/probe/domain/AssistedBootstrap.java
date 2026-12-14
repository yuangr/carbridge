// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** One bounded outbound candidate, while a separately owned inbound listener stays open. */
public final class AssistedBootstrap implements AutoCloseable {
    public interface Work {
        String run(BooleanSupplier canceled, ProbeSession.Log log) throws Exception;
        void close();
    }
    public static final int TIMEOUT_MS=25000;
    private final Work work;
    private final ProbeSession.Log log;
    private final ExecutorService executor=Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean started=new AtomicBoolean(),closed=new AtomicBoolean(),expired=new AtomicBoolean();
    private final CompletableFuture<String> completion=new CompletableFuture<>();
    public AssistedBootstrap(Work work,ProbeSession.Log log){this.work=work;this.log=log;}
    public synchronized void start(){
        if(closed.get() || !started.compareAndSet(false,true))return;
        timer.schedule(()->{
            expired.set(true);closed.set(true);work.close();
        },TIMEOUT_MS,TimeUnit.MILLISECONDS);
        executor.execute(()->{
            String result="CANCELED";
            try{
                if(!closed.get()){
                    log.event("ASSIST_BEGIN","one_attempt=true timeout_ms="+TIMEOUT_MS+" identity_after_selection=true");
                    result=work.run(closed::get,(stage,detail)->log.event("ASSIST_"+stage,detail));
                }
            }catch(Exception e){
                if(!closed.get())log.event("ASSIST_ERROR","exception="+e.getClass().getSimpleName());
                result="FAILED";
            }finally{
                work.close();timer.shutdownNow();executor.shutdown();
                String completed=expired.get()?"TIMEOUT":closed.get()?"CANCELED":result;
                log.event("ASSIST_END",completed);
                completion.complete(completed);
            }
        });
    }
    public boolean isStarted(){return started.get();}
    public boolean isClosed(){return closed.get();}
    @Override public synchronized void close(){
        closed.set(true);work.close();timer.shutdownNow();executor.shutdownNow();
        completion.complete(expired.get()?"TIMEOUT":"CANCELED");
    }
    public String awaitResult(long timeoutMs)throws InterruptedException{
        try{return completion.get(Math.max(1,timeoutMs),TimeUnit.MILLISECONDS);}
        catch(TimeoutException e){close();return "TIMEOUT";}
        catch(ExecutionException e){return "FAILED";}
    }
}
