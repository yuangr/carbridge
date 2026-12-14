// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;

/** Bounded receive-only window. Does not send packets or keep message parameters. */
public final class PostSyncObserver {
    public interface Timing { long nowMs(); void pause()throws InterruptedException; }
    private static final Timing SYSTEM=new Timing(){
        public long nowMs(){return System.nanoTime()/1000000;}
        public void pause()throws InterruptedException{Thread.sleep(10);}
    };
    public static String run(InputStream input,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                              BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,parser,queued,canceled,log,SYSTEM);
    }
    public static String run(InputStream input,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                              BooleanSupplier canceled,ProbeSession.Log log,Timing timing)throws IOException{
        return run(input,parser,queued,canceled,log,timing,false,-1);
    }
    public static String runCertificateResponse(InputStream input,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                              int peerSequence,BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,parser,queued,canceled,log,SYSTEM,true,peerSequence);
    }
    public static String run(InputStream input,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                              BooleanSupplier canceled,ProbeSession.Log log,Timing timing,boolean certificateProbe,int peerSequence)throws IOException{
        if(certificateProbe && (peerSequence<0 || peerSequence>255))throw new IllegalArgumentException("peer sequence bounds");
        long start=timing.nowMs();int bytes=0,frames=0;byte[] chunk=new byte[4096];
        boolean requestAck=false;int checkpoints=0;
        int durationMs=certificateProbe?15000:5000;
        boolean[] overflow={false},markerLogged={false};
        log.event("POST_SYNC_OBSERVE_BEGIN","duration_ms="+durationMs+" receive_only=true certificate_request="+certificateProbe+"；不发额外请求或数据 ACK");
        try{
            while(timing.nowMs()-start<durationMs){
                if(canceled.getAsBoolean())return "CANCELED";
                long elapsed=timing.nowMs()-start;
                if(certificateProbe && checkpoints<2 && elapsed>=(checkpoints+1)*5000L){
                    checkpoints++;
                    log.event("CERTIFICATE_OBSERVE_PROGRESS","elapsed_ms="+elapsed+" request_ack="+requestAck+" additional_bytes="+bytes+" frames="+frames+" pending="+parser.pendingBytes()+"；继续观察，不推断远端连接或认证状态");
                }
                while(!queued.isEmpty()){
                    if(canceled.getAsBoolean())return "CANCELED";
                    if(++frames>16)return "LINK_CONFIRMED_OBSERVER_FRAME_LIMIT";
                    Iap2Inspector.Frame frame=queued.remove();log.event("POST_SYNC_FRAME",frame.summary());
                    if(certificateProbe && (frame.control&0x40)!=0 && (frame.control&~0x40)==0
                            && frame.acknowledgment==CertificateProbe.REQUEST_SEQUENCE && !requestAck){
                        requestAck=true;log.event("CERTIFICATE_REQUEST_ACK_RECEIVED","ack=2；只证明链路确认请求，不证明证书有效或认证成功");
                    }
                    if((frame.control&0x10)!=0)return "LINK_CONFIRMED_PEER_RESET";
                    if((frame.control&0x80)!=0)return "LINK_CONFIRMED_PEER_RESYNC";
                    if(frame.payloadLength>0){
                        if(frame.session==1 && frame.control==0x40){
                            if(frame.controlHeader!=null){
                                log.event("CONTROL_MESSAGE_HEADER",frame.controlHeader.summary());
                                if(certificateProbe){
                                    boolean correlated=requestAck && frame.sequence==((peerSequence+1)&255);
                                    if(frame.controlHeader.messageId==0xaa01 && correlated){
                                        log.event("CERTIFICATE_RESPONSE_HEADER","message_id=0xAA01 correlated=true certificate_validated=false；仅响应头，不保存内容");
                                        return "LINK_CONFIRMED_CERTIFICATE_HEADER";
                                    }
                                    log.event("CERTIFICATE_PROBE_OTHER_HEADER","correlated="+correlated+"；不将其他或不相关消息视为证书认证成功");
                                }
                                return "LINK_CONFIRMED_CONTROL_HEADER";
                            }
                            log.event("CONTROL_HEADER_UNAVAILABLE","可能分片或格式不匹配；不将任意字节解释为消息 ID");
                        }
                        return "LINK_CONFIRMED_SESSION_FRAME";
                    }
                }
                if(overflow[0])return "LINK_CONFIRMED_OBSERVER_FRAME_LIMIT";
                if(bytes>=32768)return "LINK_CONFIRMED_OBSERVER_INPUT_LIMIT";
                int available=input.available();
                if(available>0){
                    int n=input.read(chunk,0,Math.min(Math.min(available,chunk.length),32768-bytes));
                    if(n<0)return "LINK_CONFIRMED_PEER_CLOSED";
                    if(n>0){
                        bytes+=n;
                        parser.feed(chunk,n,new Iap2Inspector.Sink(){
                            public void marker(){if(!markerLogged[0]){markerLogged[0]=true;log.event("POST_SYNC_DETECTION","同步后又收到探测；未主动回应");}}
                            public void frame(Iap2Inspector.Frame f){if(queued.size()<16)queued.add(f);else overflow[0]=true;}
                        });
                        continue;
                    }
                }
                // available()==0 is not proof the peer is still connected; never block on read.
                try{timing.pause();}catch(InterruptedException e){Thread.currentThread().interrupt();return "OBSERVER_INTERRUPTED";}
            }
            log.event("POST_SYNC_NO_SESSION_DATA","观察窗口内没有完整后续会话帧；不能据此判断远端仍连接或认证结果");
            if(certificateProbe)return requestAck?"LINK_CONFIRMED_CERT_REQUEST_ACK_ONLY":"LINK_CONFIRMED_CERT_REQUEST_NO_ACK";
            return "LINK_CONFIRMED_NO_SESSION_DATA";
        }catch(IOException e){
            log.event("POST_SYNC_IO_ERROR","exception="+e.getClass().getSimpleName()+"；此前同步确认仍已观察到");
            log.event("ERROR_ORIGIN",ConnectionError.origin(e));return "LINK_CONFIRMED_OBSERVER_IO_ERROR";
        }finally{
            log.event("POST_SYNC_OBSERVE_END","additional_bytes="+bytes+" frames="+frames+" elapsed_ms="+(timing.nowMs()-start)
                +" pending="+parser.pendingBytes()+" invalid_headers="+parser.invalidHeaders()+" invalid_payloads="+parser.invalidPayloads());
        }
    }
    private PostSyncObserver(){}
}
