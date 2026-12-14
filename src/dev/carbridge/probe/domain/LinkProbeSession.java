// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;

/** Bounded SYN/ACK experiment with optional receive-only post-sync metadata observation. */
public final class LinkProbeSession {
    public static final int LOCAL_SEQUENCE=1;
    // Version 1; one outstanding packet; 1024-byte receive limit; 2000/500ms timers;
    // Advertised retry limit 1 and ACK count 1; local session 1, type 0, peer-offered version 1 or 2.
    // One SYN+ACK and at most one final ACK; no retransmission/flow-control implementation.
    private static final byte[] OFFER={1,1,4,0,7,(byte)0xd0,1,(byte)0xf4,1,1,1,0,2};
    public static byte[] response(int peerSequence,int controlVersion){
        if(peerSequence<0 || peerSequence>255)throw new IllegalArgumentException("sequence bounds");
        if(controlVersion!=1 && controlVersion!=2)throw new IllegalArgumentException("control version bounds");
        byte[] packet=new byte[23];packet[0]=(byte)0xff;packet[1]=0x5a;packet[3]=23;
        packet[4]=(byte)0xc0;packet[5]=LOCAL_SEQUENCE;packet[6]=(byte)peerSequence;
        int sum=0;for(int i=0;i<8;i++)sum+=packet[i]&255;packet[8]=(byte)-sum;
        System.arraycopy(OFFER,0,packet,9,OFFER.length);packet[21]=(byte)controlVersion;
        sum=0;for(int i=9;i<22;i++)sum+=packet[i]&255;packet[22]=(byte)-sum;
        return packet;
    }
    public static byte[] response(int peerSequence,SynParameters peerParams,int controlVersion){
        if(peerParams==null || !peerParams.hasMultipleSessions())return response(peerSequence,controlVersion);
        byte[] packet=new byte[29];packet[0]=(byte)0xff;packet[1]=0x5a;packet[2]=0;packet[3]=29;
        packet[4]=(byte)0xc0;packet[5]=LOCAL_SEQUENCE;packet[6]=(byte)peerSequence;packet[7]=0;
        int sum=0;for(int i=0;i<8;i++)sum+=packet[i]&255;packet[8]=(byte)-sum;
        packet[9]=1;
        packet[10]=(byte)peerParams.maxOutstanding;
        packet[11]=(byte)(peerParams.maxPacket>>8);packet[12]=(byte)(peerParams.maxPacket&255);
        packet[13]=(byte)(peerParams.retransmitMs>>8);packet[14]=(byte)(peerParams.retransmitMs&255);
        packet[15]=(byte)(peerParams.ackMs>>8);packet[16]=(byte)(peerParams.ackMs&255);
        packet[17]=(byte)peerParams.maxRetries;
        packet[18]=(byte)peerParams.maxAck;
        packet[19]=1;packet[20]=0;packet[21]=(byte)controlVersion;
        packet[22]=2;packet[23]=1;packet[24]=2;
        packet[25]=3;packet[26]=2;packet[27]=1;
        sum=0;for(int i=9;i<28;i++)sum+=packet[i]&255;packet[28]=(byte)-sum;
        return packet;
    }
    /** Builds an iAP2-over-TCP SYN+ACK preserving zero-timer WLAN parameters per 085004.log L1414-1430. */
    public static byte[] wlanSynAckResponse(int peerSequence,SynParameters peerParams,int controlVersion){
        if(peerSequence<0 || peerSequence>255)throw new IllegalArgumentException("sequence bounds");
        if(peerParams==null)throw new IllegalArgumentException("peerParams required");
        if(controlVersion!=1 && controlVersion!=2)throw new IllegalArgumentException("control version bounds");
        int maxOut=Math.min(255,Math.max(peerParams.maxOutstanding,32));
        int maxPkt=Math.min(65535,Math.max(peerParams.maxPacket,1024));
        if(peerParams.hasMultipleSessions()){
            byte[] packet=new byte[29];packet[0]=(byte)0xff;packet[1]=0x5a;packet[2]=0;packet[3]=29;
            packet[4]=(byte)0xc0;packet[5]=LOCAL_SEQUENCE;packet[6]=(byte)peerSequence;packet[7]=0;
            int sum=0;for(int i=0;i<8;i++)sum+=packet[i]&255;packet[8]=(byte)-sum;
            packet[9]=1;packet[10]=(byte)maxOut;
            packet[11]=(byte)(maxPkt>>8);packet[12]=(byte)(maxPkt&255);
            packet[13]=(byte)(peerParams.retransmitMs>>8);packet[14]=(byte)(peerParams.retransmitMs&255);
            packet[15]=(byte)(peerParams.ackMs>>8);packet[16]=(byte)(peerParams.ackMs&255);
            packet[17]=(byte)(peerParams.maxRetries&255);
            packet[18]=(byte)(peerParams.maxAck&255);
            packet[19]=1;packet[20]=0;packet[21]=(byte)controlVersion;
            packet[22]=2;packet[23]=1;packet[24]=2;
            packet[25]=3;packet[26]=2;packet[27]=1;
            sum=0;for(int i=9;i<28;i++)sum+=packet[i]&255;packet[28]=(byte)-sum;
            return packet;
        }
        byte[] packet=new byte[23];packet[0]=(byte)0xff;packet[1]=0x5a;packet[2]=0;packet[3]=23;
        packet[4]=(byte)0xc0;packet[5]=LOCAL_SEQUENCE;packet[6]=(byte)peerSequence;packet[7]=0;
        int sum=0;for(int i=0;i<8;i++)sum+=packet[i]&255;packet[8]=(byte)-sum;
        packet[9]=1;packet[10]=(byte)maxOut;
        packet[11]=(byte)(maxPkt>>8);packet[12]=(byte)(maxPkt&255);
        packet[13]=(byte)(peerParams.retransmitMs>>8);packet[14]=(byte)(peerParams.retransmitMs&255);
        packet[15]=(byte)(peerParams.ackMs>>8);packet[16]=(byte)(peerParams.ackMs&255);
        packet[17]=(byte)(peerParams.maxRetries&255);
        packet[18]=(byte)(peerParams.maxAck&255);
        packet[19]=1;packet[20]=0;packet[21]=(byte)controlVersion;
        sum=0;for(int i=9;i<22;i++)sum+=packet[i]&255;packet[22]=(byte)-sum;
        return packet;
    }
    public static byte[] acknowledgment(int peerSequence){
        if(peerSequence<0 || peerSequence>255)throw new IllegalArgumentException("sequence bounds");
        byte[] packet={(byte)0xff,0x5a,0,9,0x40,LOCAL_SEQUENCE,(byte)peerSequence,0,0};
        int sum=0;for(int i=0;i<8;i++)sum+=packet[i]&255;packet[8]=(byte)-sum;
        return packet;
    }
    public static String run(InputStream input,OutputStream output,boolean proactive,
                              BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,output,proactive,false,canceled,log);
    }
    public static String run(InputStream input,OutputStream output,boolean proactive,boolean observeAfterSync,
                              BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,output,proactive,observeAfterSync,false,canceled,log);
    }
    public static String run(InputStream input,OutputStream output,boolean proactive,boolean observeAfterSync,boolean requestCertificate,
                              BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,output,proactive,observeAfterSync,requestCertificate,false,canceled,log);
    }
    public static String run(InputStream input,OutputStream output,boolean proactive,boolean observeAfterSync,boolean requestCertificate,boolean requestIdentity,
                              BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,output,proactive,observeAfterSync,requestCertificate,requestIdentity,canceled,log,()->true);
    }
    public static String run(InputStream input,OutputStream output,boolean proactive,boolean observeAfterSync,boolean requestCertificate,boolean requestIdentity,
                              BooleanSupplier canceled,ProbeSession.Log log,BooleanSupplier claimSession)throws IOException{
        return run(input,output,proactive,observeAfterSync,requestCertificate,requestIdentity,false,10000L,canceled,log,claimSession);
    }
    public static String run(InputStream input,OutputStream output,boolean proactive,boolean observeAfterSync,boolean requestCertificate,boolean requestIdentity,
                              boolean autoAccept,long identityDurationMs,BooleanSupplier canceled,ProbeSession.Log log,BooleanSupplier claimSession)throws IOException{
        if(requestIdentity && (requestCertificate || observeAfterSync))throw new IllegalArgumentException("probe modes conflict");
        Iap2Inspector parser=new Iap2Inspector();ArrayDeque<Iap2Inspector.Frame> queue=new ArrayDeque<>();
        boolean[] marker={false},overflow={false};boolean detectionSent=false,synSent=false;
        int total=0,frames=0,peerSequence=-1,selectedControlVersion=0;byte[] chunk=new byte[4096];
        SynParameters peerParameters=null;
        if(canceled.getAsBoolean())return "CANCELED";
        log.event("LINK_SCOPE",requestIdentity?"同步后只发一次身份请求与有限数据 ACK；不发送身份接受、证书、挑战、认证成功或 Wi-Fi 请求":"仅发送一次 SYN+ACK 和必要的最终 ACK；"+(requestCertificate?"同步后只发一次证书请求，观察消息头":observeAfterSync?"随后被动观察 5 秒":"同步确认后结束")+"；不发送挑战、认证成功、身份或 Wi-Fi 请求");
        if(proactive){output.write(Iap2Inspector.DETECTION);output.flush();detectionSent=true;
            log.event("DETECTION_SENT","主动发送一次 iAP2 探测序列");}
        try{
            while(!canceled.getAsBoolean() && total<131072){
                int n=input.read(chunk,0,Math.min(chunk.length,131072-total));
                if(n<0){log.event("PEER_CLOSED","对端关闭字节通道");return synSent?"SYN_SENT_PEER_CLOSED":"NO_SYN_EVIDENCE";}
                if(n==0)continue;total+=n;
                parser.feed(chunk,n,new Iap2Inspector.Sink(){
                    public void marker(){if(!marker[0]){marker[0]=true;log.event("DETECTION_RECEIVED","收到完整 iAP2 探测序列");}}
                    public void frame(Iap2Inspector.Frame f){if(queue.size()<32)queue.add(f);else overflow[0]=true;}
                });
                if(canceled.getAsBoolean())return "CANCELED";
                if(marker[0] && !detectionSent){output.write(Iap2Inspector.DETECTION);output.flush();detectionSent=true;
                    log.event("DETECTION_SENT","回应一次 iAP2 探测序列");}
                if(overflow[0])return "FRAME_LIMIT";
                while(!queue.isEmpty()){
                    if(canceled.getAsBoolean())return "CANCELED";
                    if(++frames>32)return "FRAME_LIMIT";
                    Iap2Inspector.Frame f=queue.remove();log.event("VALID_IAP2_FRAME",f.summary());
                    if((f.control&0x10)!=0){log.event("LINK_RESET_RECEIVED","车机发送 RST，结束测试");return "LINK_RESET";}
                    if((f.control&0x80)!=0){
                        if(f.syn==null){log.event("SYN_REJECTED","同步参数不支持或不符合本工具边界");return "UNSUPPORTED_SYN";}
                        log.event("PEER_SYN_PARAMETERS",f.syn.summary());
                        int offeredVersion=f.syn.controlVersionForProbe();
                        if(offeredVersion==0)return "UNSUPPORTED_CONTROL_SESSION";
                        if(!synSent){
                            if(!marker[0])return "SYN_WITHOUT_DETECTION";
                            peerSequence=f.sequence;
                            peerParameters=f.syn;
                            selectedControlVersion=offeredVersion;
                            log.event("CONTROL_SESSION_SELECTED","type=0 version="+selectedControlVersion+" local_id=1；依据车机提供的版本，仅用于同步实验");
                            output.write(autoAccept?response(peerSequence,peerParameters,selectedControlVersion):response(peerSequence,selectedControlVersion));
                            output.flush();synSent=true;
                            log.event("SYN_ACK_SENT","seq=1 ack="+peerSequence+" local_control_session=1 control_version="+selectedControlVersion+(autoAccept && peerParameters.hasMultipleSessions()?" sessions=3 max_packet="+peerParameters.maxPacket:" max_packet=1024")+"；仅链接参数实验");
                            continue;
                        }
                        if(offeredVersion!=selectedControlVersion)return "CONTROL_VERSION_CHANGED";
                        if(!peerParameters.sameAs(f.syn))return "SYN_PARAMETERS_CHANGED";
                        boolean sameSequence=f.sequence==peerSequence;
                        boolean nextSequence=f.sequence==((peerSequence+1)&255);
                        if(f.control==0xc0 && f.acknowledgment==LOCAL_SEQUENCE && (sameSequence || nextSequence)){
                            log.event("LINK_ACK_RECEIVED","车机 SYN+ACK 确认本次 SYN：peer_seq="+f.sequence+" ack=1；不代表认证成功");
                            if(canceled.getAsBoolean())return "CANCELED";
                            output.write(acknowledgment(f.sequence));output.flush();
                            log.event("FINAL_ACK_SENT","seq=1 ack="+f.sequence+"；已写入最终确认，未证明认证或投屏");
                            if(canceled.getAsBoolean())return "CANCELED";
                            if(!claimSession.getAsBoolean())return "SESSION_SUPERSEDED";
                            if(requestIdentity)return IdentityProbe.run(input,output,parser,queue,f.sequence,
                                peerParameters.controlSessionForProbe(),autoAccept,identityDurationMs,canceled,log);
                            if(requestCertificate)return CertificateProbe.run(input,output,parser,queue,f.sequence,
                                peerParameters.controlSessionForProbe(),canceled,log);
                            return observeAfterSync?PostSyncObserver.run(input,parser,queue,canceled,log):"LINK_ACK_RECEIVED";
                        }
                        if(!sameSequence)return "SYN_SEQUENCE_CHANGED";
                    }
                    if(synSent && (f.control&0x40)!=0 && (f.control&~0xc0)==0
                            && f.session==0 && f.payloadLength==0 && f.acknowledgment==LOCAL_SEQUENCE){
                        log.event("LINK_ACK_RECEIVED","车机确认本次 SYN；不代表认证、CarPlay 或媒体会话成功");
                        if(requestIdentity){
                            if(f.control!=0x40 || f.sequence!=peerSequence)return "LINK_CONFIRMED_IDENTITY_SYNC_SEQUENCE_MISMATCH";
                            if(canceled.getAsBoolean())return "CANCELED";
                            if(!claimSession.getAsBoolean())return "SESSION_SUPERSEDED";
                            return IdentityProbe.run(input,output,parser,queue,f.sequence,peerParameters.controlSessionForProbe(),autoAccept,identityDurationMs,canceled,log);
                        }
                        if(requestCertificate){log.event("CERTIFICATE_PROBE_SKIPPED","仅收到纯 ACK，当前证书实验需匹配的车机 SYN+ACK；未发请求");return "LINK_ACK_RECEIVED";}
                        return observeAfterSync?PostSyncObserver.run(input,parser,queue,canceled,log):"LINK_ACK_RECEIVED";
                    }
                    if(f.payloadLength>0 && (f.control&0x80)==0){
                        log.event("POST_SYN_PAYLOAD_FRAME","只记录帧头，未解析或处理控制会话负载");return synSent?"POST_SYN_FRAME":"UNEXPECTED_DATA_BEFORE_SYN";
                    }
                }
            }
            return canceled.getAsBoolean()?"CANCELED":"INPUT_LIMIT";
        }finally{
            log.event("LINK_PARSER_SUMMARY","initial_bytes="+total+" initial_frames="+frames+" discarded="+parser.discardedBytes()
                +" invalid_headers="+parser.invalidHeaders()+" invalid_payloads="+parser.invalidPayloads()+" pending="+parser.pendingBytes());
        }
    }
    private LinkProbeSession(){}
}
