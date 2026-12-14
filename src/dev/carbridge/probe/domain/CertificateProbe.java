// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;

/** One no-parameter certificate request. No challenge, success message or certificate validation. */
public final class CertificateProbe {
    public static final int REQUEST_SEQUENCE=2;
    public static byte[] request(int peerSequence,int remoteControlSession){
        if(peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,16,0x40,REQUEST_SEQUENCE,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,6,(byte)0xaa,0,(byte)0xd0};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static String run(InputStream input,OutputStream output,Iap2Inspector parser,
                              ArrayDeque<Iap2Inspector.Frame> queued,int peerSequence,int remoteControlSession,
                              BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        if(canceled.getAsBoolean())return "CANCELED";
        if(!queued.isEmpty()){
            log.event("CERTIFICATE_PROBE_SKIPPED","已有排队数据，先观察，不发送证书请求");
            return PostSyncObserver.run(input,parser,queued,canceled,log);
        }
        byte[] packet=request(peerSequence,remoteControlSession);
        log.event("CERTIFICATE_REQUEST_BEGIN","message_id=0xAA00 parameters=0；仅请求响应消息头，不推进挑战或身份流程");
        if(canceled.getAsBoolean())return "CANCELED";
        output.write(packet);output.flush();
        log.event("CERTIFICATE_REQUEST_SENT","message_id=0xAA00 seq=2 ack="+peerSequence+" remote_control_session="+remoteControlSession);
        return PostSyncObserver.runCertificateResponse(input,parser,queued,peerSequence,canceled,log);
    }
    private CertificateProbe(){}
}
