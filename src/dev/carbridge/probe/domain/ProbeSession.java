// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.BooleanSupplier;

/** One bounded attempt; only the six-byte detection sequence may be transmitted. */
public final class ProbeSession {
    public interface Log { void event(String stage,String detail); }
    public static String run(InputStream input,OutputStream output,boolean proactive,
                             BooleanSupplier canceled,Log log) throws IOException {
        Iap2Inspector inspector=new Iap2Inspector();
        final boolean[] sent={false},marker={false},frame={false};
        if(canceled.getAsBoolean())return "CANCELED";
        if(proactive){output.write(Iap2Inspector.DETECTION);output.flush();sent[0]=true;
            log.event("DETECTION_SENT","主动发送一次 iAP2 探测序列");}
        byte[] chunk=new byte[4096];
        int total=0,lastByteLog=-4096;
        try {
            while(!canceled.getAsBoolean() && total<131072 && !frame[0]){
                int n=input.read(chunk,0,Math.min(chunk.length,131072-total));
                if(n<0){log.event("PEER_CLOSED","对端关闭字节通道");break;}
                if(n==0)continue;
                total+=n;
                if(total-lastByteLog>=4096){log.event("RX_BYTES","total="+total);lastByteLog=total;}
                inspector.feed(chunk,n,new Iap2Inspector.Sink(){
                    public void marker(){if(!marker[0]){marker[0]=true;log.event("DETECTION_RECEIVED","收到完整 iAP2 探测序列");}}
                    public void frame(Iap2Inspector.Frame f){
                        if(!frame[0]){frame[0]=true;log.event("VALID_IAP2_FRAME",f.summary());}
                    }
                });
                if(marker[0] && !sent[0] && !canceled.getAsBoolean()){
                    output.write(Iap2Inspector.DETECTION);output.flush();sent[0]=true;
                    log.event("DETECTION_SENT","回应一次 iAP2 探测序列");
                }
            }
            if(frame[0])return "FIRST_FRAME";
            if(canceled.getAsBoolean())return "CANCELED";
            if(total>=131072)return "INPUT_LIMIT";
            return marker[0]?"MARKER_ONLY":"NO_IAP2_EVIDENCE";
        } finally {
            log.event("PARSER_SUMMARY","bytes="+total+" discarded="+inspector.discardedBytes()
                +" invalid_headers="+inspector.invalidHeaders()+" invalid_payloads="
                +inspector.invalidPayloads()+" pending="+inspector.pendingBytes());
        }
    }
    private ProbeSession(){}
}
