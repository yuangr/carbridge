// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.os.Build;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import dev.carbridge.probe.Version;
import dev.carbridge.probe.domain.DiagnosticLogPolicy;

/**
 * Bounded, payload-free diagnostics persisted atomically in app-private storage,
 * mirrored atomically to Download/carbridge for local log collection, and exportable
 * through Android's document picker.
 */
public final class ReportStore {
    public static final int MAX_EVENTS = DiagnosticLogPolicy.DEFAULT_MAX_EVENTS;
    public static final int HEAD_RESERVED_EVENTS = DiagnosticLogPolicy.DEFAULT_HEAD_RESERVED;
    private static final int MAX_VISIBLE_EVENT_CHARS = 262_144;
    private static final class Snapshot {
        final File targetFile;
        final byte[] payload;
        final long seq;
        Snapshot(File targetFile,byte[] payload,long seq){
            this.targetFile=targetFile;this.payload=payload;this.seq=seq;
        }
    }
    private final Context appContext;
    private final File directory;
    private final ScheduledExecutorService ioExecutor=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"CarBridge-Report-IO");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean flushScheduled=new AtomicBoolean(false);
    private final Object ioLock=new Object();
    private final StringBuilder visibleEvents=new StringBuilder();
    private final DiagnosticLogPolicy.BoundedEventBuffer<JSONObject> eventBuffer=
        new DiagnosticLogPolicy.BoundedEventBuffer<>(HEAD_RESERVED_EVENTS, MAX_EVENTS - HEAD_RESERVED_EVENTS);
    private File current;
    private JSONObject report;
    private long started;
    private long snapshotSeq;
    private long lastWrittenSeq;
    private String persistenceError;
    private dev.carbridge.probe.domain.SessionHealthSummary health = new dev.carbridge.probe.domain.SessionHealthSummary();
    public ReportStore(Context context){
        this.appContext=context!=null?(context.getApplicationContext()!=null?context.getApplicationContext():context):null;
        directory=new File(context.getFilesDir(),"reports");directory.mkdirs();
        File[] existing=files();
        if(existing.length>0)try{
            current=existing[existing.length-1];
            report=new JSONObject(new String(new AtomicFile(current).readFully(),StandardCharsets.UTF_8));
            JSONArray loadedEvents=report.optJSONArray("events");
            if(loadedEvents!=null){
                for(int i=0;i<loadedEvents.length();i++){
                    JSONObject ev=loadedEvents.optJSONObject(i);
                    if(ev!=null){
                        eventBuffer.add(ev);
                        appendVisibleEvent(ev);
                    }
                }
            }
        }catch(Exception ignored){report=null;current=null;eventBuffer.clear();visibleEvents.setLength(0);}
    }
    private File[] files(){
        File[] all=directory.listFiles((d,name)->name.matches("session-[0-9]+\\.json"));
        if(all==null)return new File[0];Arrays.sort(all,(a,b)->a.getName().compareTo(b.getName()));return all;
    }
    public void start(String mode,String peerSuffix,boolean proactive){
        synchronized(this){
            started=android.os.SystemClock.elapsedRealtime();
            persistenceError=null;
            eventBuffer.clear();
            health = new dev.carbridge.probe.domain.SessionHealthSummary();
            visibleEvents.setLength(0);
            flushScheduled.set(false);
            current=new File(directory,"session-"+System.currentTimeMillis()+".json");
            report=new JSONObject();
            try{
                SimpleDateFormat date=new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",Locale.ROOT);
                date.setTimeZone(TimeZone.getTimeZone("UTC"));
                report.put("schema_version",1).put("tool_version",Version.NAME).put("started_utc",date.format(new Date()))
                    .put("mode",mode).put("model",Build.MODEL).put("android_sdk",Build.VERSION.SDK_INT)
                    .put("system_build",Build.DISPLAY).put("peer_address_suffix",peerSuffix)
                    .put("proactive_detection",proactive).put("result","RUNNING")
                    .put("scope",mode.equals("WIFI_RTSP_PROBE")
                        ?"Wi-Fi RTSP/AirPlay control negotiation, HAP pairing/verify, and experimental H.264 test-pattern streaming; not a verified CarPlay sender"
                        :mode.equals("IAP2_ASSISTED_INCOMING_IDENTITY")
                        ?"Selected-peer inbound RFCOMM listener plus bounded channel-4 wakeup (130s); synchronized session runs experimental iAP2 identity/auth-declaration/Wi-Fi handoff probe; not a verified CarPlay sender"
                        :mode.equals("IAP2_INCOMING_IDENTITY")
                        ?"Selected-peer inbound RFCOMM on system-assigned phone channel (130s); synchronized session runs experimental iAP2 identity/auth-declaration/Wi-Fi handoff probe; not a verified CarPlay sender"
                        :mode.equals("IAP2_IDENTITY_PROBE")
                        ?"RFCOMM, bounded SYN/ACK, one identity request and bounded data ACKs; structural metadata only; no identification acceptance, certificate, authentication, WiFi or media"
                        :mode.equals("IAP2_CERTIFICATE_PROBE")
                        ?"RFCOMM, bounded SYN/ACK and at most one certificate request; response headers only; no certificate validation, challenge, auth-success, WiFi or media session"
                        :mode.equals("IAP2_POST_SYNC_OBSERVE")
                        ?"RFCOMM, bounded iAP2 SYN/ACK and passive post-sync metadata; no authentication request, WiFi or media session"
                        :mode.equals("IAP2_LINK_NEGOTIATION")
                        ?"RFCOMM and bounded iAP2 SYN/ACK diagnostic; no authentication, WiFi or media session"
                        :"RFCOMM and iAP2 initial framing only; no authentication, WiFi or media session")
                    .put("payload_logging",false).put("dropped_middle_events",0).put("events",new JSONArray());
            }catch(Exception e){throw new IllegalStateException(e);}
        }
        flushNow();
        File[] all=files();
        for(int i=0;i<all.length-10;i++){
            new AtomicFile(all[i]).delete();
        }
        try{
            File extDir=new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),"carbridge");
            File[] extAll=extDir.listFiles((d,name)->name.matches("carbridge-session-[0-9]+\\.json"));
            if(extAll!=null && extAll.length>10){
                Arrays.sort(extAll,(a,b)->a.getName().compareTo(b.getName()));
                for(int i=0;i<extAll.length-10;i++)extAll[i].delete();
            }
        }catch(Exception ignored){}
    }
    public synchronized void event(String stage,String detail){
        if(report==null)return;
        try{
            JSONObject item=new JSONObject().put("elapsed_ms",Math.max(0,android.os.SystemClock.elapsedRealtime()-started))
                .put("stage",stage).put("detail",detail);
            eventBuffer.add(item);
            health.record(stage,detail);
            appendVisibleEvent(item);
            if(eventBuffer.isLimitReached()){
                report.put("event_limit_reached",true);
                report.put("dropped_middle_events",eventBuffer.getDroppedMiddleEvents());
            }
        }catch(Exception e){throw new IllegalStateException(e);}
        scheduleAsyncSave();
    }
    public void finish(String result){
        synchronized(this){
            if(report==null)return;
            try{
                long durationMs=Math.max(0,android.os.SystemClock.elapsedRealtime()-started);
                String summaryText=health.formatSummary(durationMs);
                JSONObject summaryEv=new JSONObject()
                    .put("elapsed_ms",durationMs)
                    .put("stage","SESSION_HEALTH_SUMMARY")
                    .put("detail",summaryText);
                eventBuffer.add(summaryEv);
                appendVisibleEvent(summaryEv);
                report.put("health_summary",summaryText)
                    .put("result",result)
                    .put("duration_ms",durationMs);
                if(appContext!=null){
                    AppPreferences.saveLastSessionHealthSummary(appContext,summaryText,System.currentTimeMillis());
                }
            }
            catch(Exception e){throw new IllegalStateException(e);}
        }
        flushNow();
    }
    public void shutdown(){
        ioExecutor.shutdownNow();
        flushNow();
    }
    private void appendVisibleEvent(JSONObject event){
        visibleEvents.append(event.optLong("elapsed_ms")).append(" ms  ").append(event.optString("stage"))
            .append('\n').append(event.optString("detail")).append("\n\n");
        if(visibleEvents.length()>MAX_VISIBLE_EVENT_CHARS){
            visibleEvents.delete(0, visibleEvents.length() - (MAX_VISIBLE_EVENT_CHARS / 2));
        }
    }
    private void scheduleAsyncSave(){
        if(ioExecutor.isShutdown())return;
        if(flushScheduled.compareAndSet(false,true)){
            try{
                ioExecutor.schedule(()->{
                    flushScheduled.set(false);
                    flushNow();
                },400L,TimeUnit.MILLISECONDS);
            }catch(RejectedExecutionException ignored){
                flushScheduled.set(false);
            }
        }
    }
    private synchronized Snapshot takeSnapshot(){
        if(report==null || current==null)return null;
        try{
            JSONArray snapshotEvents=new JSONArray();
            List<JSONObject> retained=eventBuffer.snapshot();
            for(JSONObject ev:retained){
                snapshotEvents.put(ev);
            }
            report.put("events",snapshotEvents);
            report.put("dropped_middle_events",eventBuffer.getDroppedMiddleEvents());
            if(eventBuffer.isLimitReached()){
                report.put("event_limit_reached",true);
            }
            byte[] payload=report.toString(2).getBytes(StandardCharsets.UTF_8);
            return new Snapshot(current,payload,++snapshotSeq);
        }catch(Exception e){
            persistenceError=e.getClass().getSimpleName();
            return null;
        }
    }
    private void flushNow(){
        Snapshot snap=takeSnapshot();
        if(snap==null)return;
        synchronized(ioLock){
            if(snap.seq<lastWrittenSeq)return;
            lastWrittenSeq=snap.seq;
            AtomicFile atomic=new AtomicFile(snap.targetFile);FileOutputStream stream=null;
            try{stream=atomic.startWrite();stream.write(snap.payload);atomic.finishWrite(stream);}
            catch(Exception e){
                if(stream!=null)atomic.failWrite(stream);
                synchronized(this){persistenceError=e.getClass().getSimpleName();}
            }
            try{
                File extDir=new File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),"carbridge");
                if(!extDir.exists())extDir.mkdirs();
                File extFile=new File(extDir,"carbridge-"+snap.targetFile.getName());
                AtomicFile extAtomic=new AtomicFile(extFile);FileOutputStream fos=null;
                try{fos=extAtomic.startWrite();fos.write(snap.payload);extAtomic.finishWrite(fos);}
                catch(Exception extEx){if(fos!=null)extAtomic.failWrite(fos);}
            }catch(Exception ignored){}
        }
    }
    public synchronized String json(){return report==null?"{}":report.toString();}
    public synchronized String visible(){
        if(report==null)return "日志会在本机检查或连接测试开始后自动保存。";
        StringBuilder text=new StringBuilder("结果：").append(report.optString("result")).append('\n').append(visibleEvents);
        if(persistenceError!=null)text.append("日志保存异常：").append(persistenceError);
        return text.toString();
    }
    public synchronized boolean exists(){return report!=null;}
    public synchronized String fileName(){return current==null?"carbridge-report.json":current.getName();}
}
