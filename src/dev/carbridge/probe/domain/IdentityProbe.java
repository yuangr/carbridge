// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.BooleanSupplier;

/** One StartIdentification request, bounded structural receive and data ACKs only. */
public final class IdentityProbe {
    public static final int REQUEST_SEQUENCE=2;
    public static final long WIFI_REQUEST_RETRANSMIT_MS=3000L;
    public static final int WIFI_REQUEST_MAX_RETRIES=2;
    public static final long WIFI_REQUEST_EXHAUSTED_MS=3000L;
    public static volatile String activeSessionDeviceUuid=PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
    private static volatile int lastOutSequence=REQUEST_SEQUENCE;
    public static int lastOutSequence(){return lastOutSequence;}
    private static final PostSyncObserver.Timing SYSTEM=new PostSyncObserver.Timing(){
        public long nowMs(){return System.nanoTime()/1000000;}
        public void pause()throws InterruptedException{Thread.sleep(10);}
    };
    public static byte[] request(int peerSequence,int session){
        byte[] b=CertificateProbe.request(peerSequence,session);
        b[13]=0x1d;b[15]=0x5d;return b;
    }
    public static byte[] acknowledgment(int peerSequence){
        return acknowledgment(peerSequence,REQUEST_SEQUENCE);
    }
    public static byte[] acknowledgment(int peerSequence,int outSequence){
        byte[] b=LinkProbeSession.acknowledgment(peerSequence);b[5]=(byte)outSequence;
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;return b;
    }
    public static byte[] accept(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,16,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,6,(byte)0x1d,2,(byte)0x5b};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static byte[] certificateRequest(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,16,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,6,(byte)0xaa,0,(byte)0xd0};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static byte[] challenge(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b=new byte[52];
        b[0]=(byte)0xff;b[1]=0x5a;b[2]=0;b[3]=52;b[4]=0x40;
        b[5]=(byte)outSequence;b[6]=(byte)peerSequence;b[7]=(byte)remoteControlSession;
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        b[9]=0x40;b[10]=0x40;b[11]=0;b[12]=0x2a;b[13]=(byte)0xaa;b[14]=2;b[15]=0;b[16]=0x24;b[17]=0;b[18]=0;
        for(int i=0;i<32;i++)b[19+i]=(byte)(i+1);
        sum=0;for(int i=9;i<51;i++)sum+=b[i]&255;b[51]=(byte)-sum;
        return b;
    }
    public static byte[] authSuccess(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,16,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,6,(byte)0xaa,5,(byte)0xcb};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static byte[] deviceUuid(int outSequence,int peerSequence,int remoteControlSession,String uuid){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] raw=(uuid==null||uuid.isEmpty()?"73F2B678-908E-4D8D-9DED-94B1696E9193":uuid).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int pLen=4+raw.length+1;int mLen=6+pLen;int total=9+mLen+1;
        byte[] b=new byte[total];
        b[0]=(byte)0xff;b[1]=0x5a;b[2]=(byte)(total>>8);b[3]=(byte)(total&255);b[4]=0x40;
        b[5]=(byte)outSequence;b[6]=(byte)peerSequence;b[7]=(byte)remoteControlSession;
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        b[9]=0x40;b[10]=0x40;b[11]=(byte)(mLen>>8);b[12]=(byte)(mLen&255);b[13]=0x4e;b[14]=0x0c;
        b[15]=(byte)(pLen>>8);b[16]=(byte)(pLen&255);b[17]=0;b[18]=0;
        System.arraycopy(raw,0,b,19,raw.length);b[19+raw.length]=0;
        sum=0;for(int i=9;i<total-1;i++)sum+=b[i]&255;b[total-1]=(byte)-sum;
        return b;
    }
    public static byte[] deviceTransportType(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,21,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,0x0b,0x4e,0x0d,0,5,0,0,1,0x14};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static byte[] deviceLanguage(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,23,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,0x0d,0x4e,0x0a,0,7,0,0,0x65,0x6e,0,0x41};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static byte[] deviceName(int outSequence,int peerSequence,int remoteControlSession,String name){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] raw=(name==null||name.isEmpty()?"iPhone":name).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int pLen=4+raw.length+1;int mLen=6+pLen;int total=9+mLen+1;
        byte[] b=new byte[total];
        b[0]=(byte)0xff;b[1]=0x5a;b[2]=(byte)(total>>8);b[3]=(byte)(total&255);b[4]=0x40;
        b[5]=(byte)outSequence;b[6]=(byte)peerSequence;b[7]=(byte)remoteControlSession;
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        b[9]=0x40;b[10]=0x40;b[11]=(byte)(mLen>>8);b[12]=(byte)(mLen&255);b[13]=0x4e;b[14]=9;
        b[15]=(byte)(pLen>>8);b[16]=(byte)(pLen&255);b[17]=0;b[18]=0;
        System.arraycopy(raw,0,b,19,raw.length);b[19+raw.length]=0;
        sum=0;for(int i=9;i<total-1;i++)sum+=b[i]&255;b[total-1]=(byte)-sum;
        return b;
    }
    public static byte[] deviceAppInfo(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,39,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,0x1d,0x4e,0x0b,0,0x0c,0,0,0,0,0,0,0x65,(byte)0x92,0,(byte)0x80,0,6,0,1,0,0,0,5,0,2,0,0x79};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    public static byte[] vehicleInfoUpdate(int outSequence,int peerSequence,int remoteControlSession,int paramId,int val,int valBytes){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255 || valBytes<1 || valBytes>4)
            throw new IllegalArgumentException("request bounds");
        int pLen=4+valBytes;int mLen=6+pLen;int total=9+mLen+1;
        byte[] b=new byte[total];
        b[0]=(byte)0xff;b[1]=0x5a;b[2]=(byte)(total>>8);b[3]=(byte)(total&255);b[4]=0x40;
        b[5]=(byte)outSequence;b[6]=(byte)peerSequence;b[7]=(byte)remoteControlSession;
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        b[9]=0x40;b[10]=0x40;b[11]=(byte)(mLen>>8);b[12]=(byte)(mLen&255);b[13]=(byte)0xae;b[14]=1;
        b[15]=(byte)(pLen>>8);b[16]=(byte)(pLen&255);b[17]=(byte)(paramId>>8);b[18]=(byte)(paramId&255);
        for(int i=0;i<valBytes;i++)b[19+i]=(byte)((val>>((valBytes-1-i)*8))&255);
        sum=0;for(int i=9;i<total-1;i++)sum+=b[i]&255;b[total-1]=(byte)-sum;
        return b;
    }
    public static byte[] wifiRequest(int outSequence,int peerSequence,int remoteControlSession){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255 || remoteControlSession<1 || remoteControlSession>255)
            throw new IllegalArgumentException("request bounds");
        byte[] b={(byte)0xff,0x5a,0,16,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,6,0x57,2,0x21};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        return b;
    }
    /** Builds an iAP2 data frame wrapping a 6-byte empty-parameter control message ({@code messageId}). */
    public static byte[] emptyControlMessage(int outSequence,int peerSequence,int remoteControlSession,int messageId){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255
                || remoteControlSession<1 || remoteControlSession>255
                || messageId<0 || messageId>0xFFFF)
            throw new IllegalArgumentException("request bounds");
        byte hi=(byte)((messageId>>>8)&0xFF);
        byte lo=(byte)(messageId&0xFF);
        byte[] b={(byte)0xff,0x5a,0,16,0x40,(byte)outSequence,(byte)peerSequence,(byte)remoteControlSession,0,
            0x40,0x40,0,6,hi,lo,0};
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&255;b[8]=(byte)-sum;
        int pSum=0;for(int i=9;i<15;i++)pSum+=b[i]&255;b[15]=(byte)-pSum;
        return b;
    }
    /** Wraps an arbitrary iAP2 Control Session payload ({@code 40 40 ...}) inside an iAP2 Link data frame ({@code FF 5A ...}). */
    public static byte[] wrapControlPayload(int outSequence,int peerSequence,int remoteControlSession,byte[] controlPayload){
        if(controlPayload==null || controlPayload.length<6)
            throw new IllegalArgumentException("request bounds");
        return wrapSessionPayload(outSequence,peerSequence,remoteControlSession,controlPayload);
    }
    /** Wraps an iAP2 session payload (Control, FileTransfer, or EA) inside an iAP2 Link data frame ({@code FF 5A ...}). */
    public static byte[] wrapSessionPayload(int outSequence,int peerSequence,int sessionId,byte[] payload){
        if(outSequence<0 || outSequence>255 || peerSequence<0 || peerSequence>255
                || sessionId<1 || sessionId>255
                || payload==null || payload.length<2 || payload.length>65500)
            throw new IllegalArgumentException("request bounds");
        int total=9+payload.length+1;
        byte[] b=new byte[total];
        b[0]=(byte)0xff;b[1]=0x5a;b[2]=(byte)(total>>>8);b[3]=(byte)(total&0xFF);b[4]=0x40;
        b[5]=(byte)outSequence;b[6]=(byte)peerSequence;b[7]=(byte)sessionId;
        int sum=0;for(int i=0;i<8;i++)sum+=b[i]&0xFF;b[8]=(byte)-sum;
        System.arraycopy(payload,0,b,9,payload.length);
        int pSum=0;for(int i=9;i<total-1;i++)pSum+=b[i]&0xFF;b[total-1]=(byte)-pSum;
        return b;
    }
    public interface WifiListener {
        void onWifiCredentials(String ssid, String passphrase, int security, int channel);
    }
    public static volatile WifiListener wifiListener;

    public static void parseWifiConfig(byte[] data,int offset,int size,ProbeSession.Log log){
        if(size<6)return;
        int idx=offset+6;int end=offset+size-1;
        String ssid=null,pass=null;int sec=-1,chan=-1;
        while(idx+4<=end){
            int pLen=((data[idx]&255)<<8)|(data[idx+1]&255);
            int pId=((data[idx+2]&255)<<8)|(data[idx+3]&255);
            if(pLen<4 || idx+pLen>end)break;
            int vLen=pLen-4;
            if(pId==1){
                int sLen=vLen;if(sLen>0 && data[idx+4+sLen-1]==0)sLen--;
                ssid=new String(data,idx+4,sLen,java.nio.charset.StandardCharsets.UTF_8);
            }else if(pId==2){
                int sLen=vLen;if(sLen>0 && data[idx+4+sLen-1]==0)sLen--;
                pass=new String(data,idx+4,sLen,java.nio.charset.StandardCharsets.UTF_8);
            }else if(pId==3 && vLen>=1){
                sec=data[idx+4]&255;
            }else if(pId==4 && vLen>=1){
                chan=data[idx+4]&255;
            }
            idx+=pLen;
        }
        log.event("WIFI_CONFIG_PARSED","ssid="+(ssid!=null?ssid:"unknown")+" pass="+(pass!=null?"***":"none")+" security="+sec+" channel="+chan+"；车机无线热点凭证就绪");
        if(wifiListener!=null && ssid!=null && pass!=null){
            try{wifiListener.onWifiCredentials(ssid,pass,sec,chan);}catch(Throwable ignored){}
        }
    }
    public static String run(InputStream input,OutputStream output,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                             int peerSequence,int remoteSession,BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,output,parser,queued,peerSequence,remoteSession,false,10000L,canceled,log,SYSTEM);
    }
    public static String run(InputStream input,OutputStream output,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                             int peerSequence,int remoteSession,BooleanSupplier canceled,ProbeSession.Log log,PostSyncObserver.Timing timing)throws IOException{
        return run(input,output,parser,queued,peerSequence,remoteSession,false,10000L,canceled,log,timing);
    }
    public static String run(InputStream input,OutputStream output,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                             int peerSequence,int remoteSession,boolean autoAccept,long durationMs,BooleanSupplier canceled,ProbeSession.Log log)throws IOException{
        return run(input,output,parser,queued,peerSequence,remoteSession,autoAccept,durationMs,canceled,log,SYSTEM);
    }
    public static String run(InputStream input,OutputStream output,Iap2Inspector parser,ArrayDeque<Iap2Inspector.Frame> queued,
                             int peerSequence,int remoteSession,boolean autoAccept,long durationMs,BooleanSupplier canceled,ProbeSession.Log log,PostSyncObserver.Timing timing)throws IOException{
        if(canceled.getAsBoolean())return "CANCELED";
        byte[] request=request(peerSequence,remoteSession);
        if(!queued.isEmpty() || parser.pendingBytes()!=0){log.event("IDENTITY_REQUEST_SKIPPED","同步后已有完整或部分数据，未发送身份请求");return "LINK_CONFIRMED_IDENTITY_SKIPPED";}
        ControlStartupConversation control=new ControlStartupConversation(ControlStartup.Order.IDENTITY_FIRST,1,peerSequence,1);
        if(!control.start(timing.nowMs()).equals(java.util.List.of(ControlStartup.Action.REQUEST_IDENTITY)))
            throw new IllegalStateException("unexpected control startup action");
        log.event("IDENTITY_REQUEST_BEGIN", autoAccept
            ? "message_id=0x1D00 parameters=0；双向辅助身份与无线交接实验序列（不含 MFi 密码学验签）"
            : "message_id=0x1D00 parameters=0；仅身份结构实验，不发送身份接受或认证消息");
        if(canceled.getAsBoolean()){control.close();return "CANCELED";}
        output.write(request);output.flush();
        int reservedSequence=control.requestWritten(ControlStartup.Action.REQUEST_IDENTITY);
        if(reservedSequence!=REQUEST_SEQUENCE)throw new IllegalStateException("unexpected control request sequence");
        log.event("IDENTITY_REQUEST_SENT","seq=2 ack="+peerSequence+" remote_control_session="+remoteSession);
        IdentificationInspector message=new IdentificationInspector();
        final int[] last={peerSequence},frames={0},nextOutSeq={3};final boolean[] ack={false},acceptedSent={false},authDone={false},wifiRequested={false},wifiReceived={false};final long[] authDoneTime={0L};final byte[][] lastDigest={null};
        final byte[][] lastChallengeFrame={null};final long[] challengeSentAtMs={0L};final int[] challengeRetries={0};final boolean[] challengeResponded={false};
        final long[] wifiRequestSentAtMs={-1L};final int[] wifiRequestRetries={0};final boolean[] wifiRequestExhausted={false};
        final String[] result={null};ArrayDeque<Integer> confirmations=new ArrayDeque<>();
        ArrayDeque<byte[]> outQueue=new ArrayDeque<>();
        long start=timing.nowMs();int bytes=0;byte[] chunk=new byte[4096];
        int maxFrames=autoAccept?512:32;
        log.event("IDENTITY_RECEIVE_BEGIN","duration_ms="+durationMs+" max_message=8192 max_input=32768 max_frames="+maxFrames+" max_frame=1024 auto_accept="+autoAccept+"；只校验结构，不记录参数值");
        try{
            while(timing.nowMs()-start<durationMs && result[0]==null){
                if(canceled.getAsBoolean())return "CANCELED";
                if(bytes>=32768)return "LINK_CONFIRMED_IDENTITY_INPUT_LIMIT";
                int available=input.available();
                if(available<=0){
                    if(autoAccept && lastChallengeFrame[0]!=null && !challengeResponded[0] && challengeRetries[0]<2
                            && (timing.nowMs()-challengeSentAtMs[0])>=1800L){
                        output.write(lastChallengeFrame[0]);output.flush();
                        challengeRetries[0]++;
                        challengeSentAtMs[0]=timing.nowMs();
                        log.event("CHALLENGE_REQUEST_RETRANSMIT","retry="+challengeRetries[0]+" ack="+last[0]);
                    }
                    if(autoAccept && wifiRequested[0] && !wifiReceived[0] && wifiRequestSentAtMs[0]>=0L){
                        long sinceWifiReq=timing.nowMs()-wifiRequestSentAtMs[0];
                        if(wifiRequestRetries[0]<WIFI_REQUEST_MAX_RETRIES && sinceWifiReq>=WIFI_REQUEST_RETRANSMIT_MS){
                            int retrySeq=nextOutSeq[0]++;
                            byte[] retryFrame=wifiRequest(retrySeq&0xFF,last[0],remoteSession);
                            output.write(retryFrame);output.flush();
                            wifiRequestRetries[0]++;
                            wifiRequestSentAtMs[0]=timing.nowMs();
                            log.event("WIFI_REQUEST_RETRANSMIT","message_id=0x5702 retry="+wifiRequestRetries[0]+" seq="+(retrySeq&0xFF)+" ack="+last[0]);
                        }else if(wifiRequestRetries[0]>=WIFI_REQUEST_MAX_RETRIES && !wifiRequestExhausted[0] && sinceWifiReq>=WIFI_REQUEST_EXHAUSTED_MS){
                            wifiRequestExhausted[0]=true;
                            log.event("WIFI_REQUEST_NO_RESPONSE","retries="+wifiRequestRetries[0]+" elapsed_ms="+(timing.nowMs()-start));
                        }
                    }
                    try{timing.pause();}catch(InterruptedException e){Thread.currentThread().interrupt();return "LINK_CONFIRMED_IDENTITY_INTERRUPTED";}
                    continue;
                }
                int n=input.read(chunk,0,Math.min(Math.min(available,chunk.length),32768-bytes));
                if(n<0)return "LINK_CONFIRMED_IDENTITY_PEER_CLOSED";
                if(n==0)continue;bytes+=n;
                long invalidHeaders=parser.invalidHeaders(),invalidPayloads=parser.invalidPayloads(),discarded=parser.discardedBytes();
                parser.feed(chunk,n,new Iap2Inspector.Sink(){
                    public void marker(){result[0]="LINK_CONFIRMED_IDENTITY_PEER_RESYNC";}
                    public void frame(Iap2Inspector.Frame frame){}
                    public void payload(Iap2Inspector.Frame f,byte[] data,int offset,int size){
                        if(result[0]!=null)return;
                        if(++frames[0]>maxFrames){result[0]="LINK_CONFIRMED_IDENTITY_FRAME_LIMIT";return;}
                        log.event("IDENTITY_FRAME",f.summary());
                        if((f.control&0x10)!=0){result[0]="LINK_CONFIRMED_IDENTITY_PEER_RESET";return;}
                        if((f.control&0x80)!=0){result[0]="LINK_CONFIRMED_IDENTITY_PEER_RESYNC";return;}
                        if(f.control!=0x40 || f.length>1024){result[0]="LINK_CONFIRMED_IDENTITY_UNSUPPORTED_FRAME";return;}
                        if(!autoAccept && f.acknowledgment!=REQUEST_SEQUENCE){result[0]="LINK_CONFIRMED_IDENTITY_ACK_MISMATCH";return;}
                        if(autoAccept && (f.acknowledgment<REQUEST_SEQUENCE || f.acknowledgment>nextOutSeq[0])){result[0]="LINK_CONFIRMED_IDENTITY_ACK_MISMATCH";return;}
                        if(size==0){
                            if(f.session!=0 || f.sequence!=last[0]){result[0]="LINK_CONFIRMED_IDENTITY_SEQUENCE_MISMATCH";return;}
                            if(!ack[0]){ack[0]=true;log.event("IDENTITY_REQUEST_ACK","ack=2；仅链路确认，不证明身份已接受");}
                            if(authDone[0] && !wifiRequested[0] && (timing.nowMs()-authDoneTime[0]>1000L)){
                                wifiRequested[0]=true;
                                wifiRequestSentAtMs[0]=timing.nowMs();
                                wifiRequestRetries[0]=0;
                                outQueue.add(wifiRequest((nextOutSeq[0]++)&0xFF,last[0],remoteSession));
                                log.event("WIFI_REQUEST_SENT","message_id=0x5702 seq="+((nextOutSeq[0]-1)&0xFF)+" ack="+last[0]+"；超时主动请求车载Wi-Fi信息");
                            }
                            return;
                        }
                        if(f.session!=1){result[0]="LINK_CONFIRMED_IDENTITY_SESSION_MISMATCH";return;}
                        byte[] digest;
                        try{MessageDigest hash=MessageDigest.getInstance("SHA-256");hash.update(data,offset,size);digest=hash.digest();}
                        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable");}
                        if(f.sequence==last[0] && lastDigest[0]!=null){
                            if(!Arrays.equals(digest,lastDigest[0])){result[0]="LINK_CONFIRMED_IDENTITY_DUPLICATE_CHANGED";return;}
                            confirmations.add(last[0]);log.event("IDENTITY_DUPLICATE","相同序号与数据摘要，未重复计入消息");return;
                        }
                        if(f.sequence!=((last[0]+1)&255)){result[0]="LINK_CONFIRMED_IDENTITY_SEQUENCE_MISMATCH";return;}
                        ack[0]=true;last[0]=f.sequence;lastDigest[0]=digest;
                        if(!autoAccept || !acceptedSent[0]){
                            int controlAck=control.frame(f,data,offset,size,timing.nowMs(),(id,parameters,matched)->{
                                if(matched)log.event("CONTROL_RESPONSE_MATCHED","message_id=0x"+String.format(java.util.Locale.ROOT,"%04X",id)+" parameters="+parameters+"；仅请求/响应关联，不证明身份语义或认证");
                                else log.event("CONTROL_MESSAGE_UNMATCHED","message_id=0x"+String.format(java.util.Locale.ROOT,"%04X",id)+"；未推进启动状态");
                            });
                            if(control.receiveError()!=null || controlAck!=f.sequence){result[0]="LINK_CONFIRMED_IDENTITY_CONTROL_CORRELATION_ERROR";return;}
                            message.accept(data,offset,size,log);
                            if(message.error()!=null){result[0]="LINK_CONFIRMED_IDENTITY_"+message.error();return;}
                            confirmations.add(last[0]);
                            if(message.complete()){
                                if(!autoAccept)result[0]="LINK_CONFIRMED_IDENTITY_STRUCTURE";
                                else if(!acceptedSent[0]){
                                    acceptedSent[0]=true;
                                    log.event("IDENTITY_STRUCTURE_COMPLETE","message_id=0x1D01 length="+message.declared()+" parameters="+message.parameters()+"；结构完整，自动推进身份接受与证书请求");
                                    if(message.parameters()<=25 && message.declared()<600){
                                        log.event("CARPLAY_MODE_HINT","检测到车机 0x1D01 精简特征 (length="+message.declared()+" parameters="+message.parameters()+")，车机可能处于 BMW iDrive 非 CarPlay 模式；请在宝马中控【移动设备】将该手机切换为 Apple CarPlay");
                                    }
                                    outQueue.add(accept(nextOutSeq[0]++,last[0],remoteSession));
                                    log.event("IDENTITY_ACCEPTED_SENT","message_id=0x1D02 seq="+(nextOutSeq[0]-1)+" ack="+last[0]+" remote_control_session="+remoteSession+"；已发送 0x1D02 接受车机身份");
                                    outQueue.add(certificateRequest(nextOutSeq[0]++,last[0],remoteSession));
                                    log.event("CERTIFICATE_REQUEST_SENT","message_id=0xAA00 seq="+(nextOutSeq[0]-1)+" ack="+last[0]+" remote_control_session="+remoteSession+"；已发送 0xAA00 请求车机证书，守候 CarPlay 弹窗");
                                }
                            }
                        }else{
                            confirmations.add(last[0]);
                            if(size>=6 && data[offset]==0x40 && data[offset+1]==0x40){
                                int msgId=((data[offset+4]&255)<<8)|(data[offset+5]&255);
                                if(msgId==0xaa01){
                                    log.event("CERTIFICATE_DATA_RECEIVED","message_id=0xAA01 length="+size+"；收到宝马车机证书，发送认证挑战");
                                    byte[] chal=challenge(nextOutSeq[0]++,last[0],remoteSession);
                                    outQueue.add(chal);
                                    lastChallengeFrame[0]=chal;
                                    challengeSentAtMs[0]=timing.nowMs();
                                    challengeRetries[0]=0;
                                    challengeResponded[0]=false;
                                    log.event("CHALLENGE_REQUEST_SENT","message_id=0xAA02 seq="+(nextOutSeq[0]-1)+" ack="+last[0]+"；已发送认证挑战");
                                }else if(msgId==0xaa03){
                                    challengeResponded[0]=true;
                                    log.event("CHALLENGE_RESPONSE_RECEIVED","message_id=0xAA03 length="+size+"；宝马MFi硬件芯片已签名，发送认证成功与无线CarPlay设备声明");
                                    outQueue.add(authSuccess(nextOutSeq[0]++,last[0],remoteSession));
                                    String effUuid=(activeSessionDeviceUuid!=null&&!activeSessionDeviceUuid.trim().isEmpty())
                                        ?activeSessionDeviceUuid.trim():PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
                                    outQueue.add(deviceUuid(nextOutSeq[0]++,last[0],remoteSession,effUuid));
                                    outQueue.add(deviceTransportType(nextOutSeq[0]++,last[0],remoteSession));
                                    outQueue.add(deviceLanguage(nextOutSeq[0]++,last[0],remoteSession));
                                    outQueue.add(deviceName(nextOutSeq[0]++,last[0],remoteSession,"iPhone"));
                                    outQueue.add(deviceAppInfo(nextOutSeq[0]++,last[0],remoteSession));
                                    authDone[0]=true;authDoneTime[0]=timing.nowMs();
                                    log.event("AUTH_SUCCEEDED_SENT","message_id=0xAA05 seq_start="+(nextOutSeq[0]-6)+" seq_end="+(nextOutSeq[0]-1)+" ack="+last[0]+"；已声明认证成功并提供无线CarPlay设备信息与传输属性(0x4E0D)");
                                }else if(msgId==0xae00 || msgId==0x4c00){
                                    log.event("CARPLAY_EVENT_RECEIVED","message_id=0x"+String.format(java.util.Locale.ROOT,"%04X",msgId)+"；收到车机CarPlay状态查询，回应AE01并索取车机Wi-Fi配置(0x5702)");
                                    if(msgId==0x4c00){
                                        log.event("CARPLAY_MODE_HINT","收到 0x4C00 (非 CarPlay 模式特征事件)；若未收到 0x5703 Wi-Fi 凭证，请在宝马中控【移动设备】将本机切换为 Apple CarPlay 模式");
                                    }
                                    outQueue.add(vehicleInfoUpdate(nextOutSeq[0]++,last[0],remoteSession,4,1,1));
                                    outQueue.add(vehicleInfoUpdate(nextOutSeq[0]++,last[0],remoteSession,5,1,1));
                                    outQueue.add(vehicleInfoUpdate(nextOutSeq[0]++,last[0],remoteSession,6,0x0062,2));
                                    outQueue.add(wifiRequest((nextOutSeq[0]++)&0xFF,last[0],remoteSession));
                                    wifiRequested[0]=true;
                                    wifiRequestSentAtMs[0]=timing.nowMs();
                                    wifiRequestRetries[0]=0;
                                    log.event("WIFI_REQUEST_SENT","message_id=0x5702 seq="+((nextOutSeq[0]-1)&0xFF)+" ack="+last[0]+"；已请求车载Wi-Fi信息");
                                }else if(msgId==0x5703){
                                    log.event("WIFI_CONFIG_RECEIVED","message_id=0x5703 length="+size+"；收到宝马车机Wi-Fi配置参数！");
                                    parseWifiConfig(data,offset,size,log);
                                    wifiReceived[0]=true;
                                }else{
                                    log.event("CARPLAY_DATA_FRAME","message_id=0x"+String.format(java.util.Locale.ROOT,"%04X",msgId)+" length="+size+"；保持会话活跃");
                                    if(authDone[0] && !wifiRequested[0] && (timing.nowMs()-authDoneTime[0]>1000L)){
                                        wifiRequested[0]=true;
                                        wifiRequestSentAtMs[0]=timing.nowMs();
                                        wifiRequestRetries[0]=0;
                                        outQueue.add(wifiRequest((nextOutSeq[0]++)&0xFF,last[0],remoteSession));
                                        log.event("WIFI_REQUEST_SENT","message_id=0x5702 seq="+((nextOutSeq[0]-1)&0xFF)+" ack="+last[0]+"；兜底主动请求车载Wi-Fi信息");
                                    }
                                }
                            }
                        }
                    }
                });
                Arrays.fill(chunk,(byte)0);
                if(parser.invalidHeaders()!=invalidHeaders || parser.invalidPayloads()!=invalidPayloads || parser.discardedBytes()!=discarded){
                    result[0]="LINK_CONFIRMED_IDENTITY_INVALID_FRAMING";confirmations.clear();
                }
                if(canceled.getAsBoolean())return "CANCELED";
                if(result[0]!=null && !result[0].equals("LINK_CONFIRMED_IDENTITY_STRUCTURE"))confirmations.clear();
                while(!outQueue.isEmpty()){
                    if(canceled.getAsBoolean())return "CANCELED";
                    byte[] packet=outQueue.remove();
                    output.write(packet);output.flush();
                }
                while(!confirmations.isEmpty()){
                    if(canceled.getAsBoolean())return "CANCELED";
                    int sequence=confirmations.remove();
                    int outSeq=autoAccept?((nextOutSeq[0]-1)&0xFF):REQUEST_SEQUENCE;
                    output.write(acknowledgment(sequence,outSeq));output.flush();
                    log.event("IDENTITY_DATA_ACK_SENT","seq="+outSeq+" ack="+sequence+(autoAccept?"；已确认数据":"；只确认数据，不发送 0x1D02"));
                }
                if(wifiReceived[0] && confirmations.isEmpty() && outQueue.isEmpty()){
                    log.event("PHASE1_EARLY_COMPLETE","已确认收到宝马车载 Wi-Fi 凭证并发送 ACK；Phase 1 蓝牙对接已完成，立即释放就绪态！");
                    break;
                }
            }
            if(result[0]!=null){
                if(result[0].equals("LINK_CONFIRMED_IDENTITY_STRUCTURE"))log.event("IDENTITY_STRUCTURE_COMPLETE","message_id=0x1D01 length="+message.declared()+" parameters="+message.parameters()+"；结构完整，不证明语义支持、身份接受或认证成功");
                return result[0];
            }
            if(autoAccept && acceptedSent[0]){
                if(wifiReceived[0])return "CARPLAY_WIFI_CONFIG_RECEIVED";
                return "CARPLAY_PROMPT_PENDING_OR_ACCEPTED";
            }
            return message.received()>0?"LINK_CONFIRMED_IDENTITY_PARTIAL":ack[0]?"LINK_CONFIRMED_IDENTITY_ACK_ONLY":"LINK_CONFIRMED_IDENTITY_NO_ACK";
        }catch(IOException e){log.event("IDENTITY_IO_ERROR","exception="+e.getClass().getSimpleName());log.event("ERROR_ORIGIN",ConnectionError.origin(e));return "LINK_CONFIRMED_IDENTITY_IO_ERROR";}
        finally{
            lastOutSequence=Math.max(1,(nextOutSeq[0]-1)&255);
            Arrays.fill(chunk,(byte)0);message.clear();control.close();if(lastDigest[0]!=null)Arrays.fill(lastDigest[0],(byte)0);
            log.event("IDENTITY_RECEIVE_END","additional_bytes="+bytes+" frames="+frames[0]+" received_message_bytes="+message.received()+" declared_length="+message.declared()+" parameters="+message.parameters()+" request_ack="+ack[0]+" elapsed_ms="+(timing.nowMs()-start)+" pending="+parser.pendingBytes()+" invalid_headers="+parser.invalidHeaders()+" invalid_payloads="+parser.invalidPayloads());
        }
    }
    /**
     * Keeps a handed-off Bluetooth iAP2 RFCOMM channel responsive during Phase 2 setup by draining
     * and ACKing inbound control frames without logging payload contents.
     */
    public static Thread startStandbyAckLoop(
            final InputStream input,
            final OutputStream output,
            final java.util.concurrent.CountDownLatch priorReaderDone,
            final BooleanSupplier stopSignal,
            final ProbeSession.Log log) {
        return startStandbyAckLoop(input, output, priorReaderDone, -1, stopSignal, log);
    }

    /**
     * Keeps a handed-off Bluetooth iAP2 RFCOMM channel responsive during Phase 2 setup by draining
     * and ACKing inbound control frames without logging payload contents, using an explicit outgoing sequence.
     */
    public static Thread startStandbyAckLoop(
            final InputStream input,
            final OutputStream output,
            final java.util.concurrent.CountDownLatch priorReaderDone,
            final int initialOutSequence,
            final BooleanSupplier stopSignal,
            final ProbeSession.Log log) {
        if (input == null || output == null) return null;
        final BooleanSupplier stop = stopSignal != null ? stopSignal : () -> false;
        final ProbeSession.Log safeLog = log != null ? log : (s, d) -> {};
        Thread t = new Thread(() -> {
            if (priorReaderDone != null) {
                try {
                    if (!priorReaderDone.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                        safeLog.event("BT_STANDBY_HANDOFF_TIMEOUT", "prior_reader_busy；放弃启动并发蓝牙后台 ACK 监听");
                        return;
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            int resolvedSeq = (initialOutSequence >= 1 && initialOutSequence <= 255) ? initialOutSequence : lastOutSequence;
            final int outSeq = (resolvedSeq >= 1 && resolvedSeq <= 255) ? resolvedSeq : 1;
            Iap2Inspector parser = new Iap2Inspector();
            byte[] buf = new byte[1024];
            long started = System.nanoTime() / 1_000_000L;
            int totalBytes = 0;
            final int[] ackLogs = { 0 };
            try {
                while (!stop.getAsBoolean() && totalBytes < 65_536
                        && ((System.nanoTime() / 1_000_000L) - started) < 300_000L) {
                    int avail = input.available();
                    if (avail <= 0) {
                        try {
                            Thread.sleep(25L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                    int toRead = Math.min(Math.min(avail, buf.length), 65_536 - totalBytes);
                    int n = input.read(buf, 0, toRead);
                    if (n < 0) break;
                    if (n == 0) continue;
                    totalBytes += n;
                    parser.feed(buf, n, new Iap2Inspector.Sink() {
                        @Override public void marker() {}
                        @Override public void frame(Iap2Inspector.Frame frame) {}
                        @Override public void payload(Iap2Inspector.Frame f, byte[] data, int offset, int size) {
                            if (f.control == 0x40 && size > 0) {
                                try {
                                    output.write(acknowledgment(f.sequence, outSeq));
                                    output.flush();
                                    if (ackLogs[0] < 10) {
                                        ackLogs[0]++;
                                        String msgTag = "";
                                        if (size >= 6 && (data[offset] & 0xFF) == 0x40 && (data[offset + 1] & 0xFF) == 0x40) {
                                            int mid = ((data[offset + 4] & 0xFF) << 8) | (data[offset + 5] & 0xFF);
                                            msgTag = String.format(java.util.Locale.ROOT, " msg_id=0x%04X", mid);
                                        }
                                        safeLog.event("BT_STANDBY_FRAME_ACKED",
                                            "seq=" + f.sequence + " out_seq=" + outSeq + " session=" + f.session + " len=" + size + msgTag);
                                    }
                                } catch (IOException ignored) {}
                            }
                        }
                    });
                    Arrays.fill(buf, (byte) 0);
                }
            } catch (IOException ignored) {
            } finally {
                Arrays.fill(buf, (byte) 0);
            }
        }, "CarPlay-BT-Standby-Ack");
        t.setDaemon(true);
        t.start();
        return t;
    }
    private IdentityProbe(){}
}
