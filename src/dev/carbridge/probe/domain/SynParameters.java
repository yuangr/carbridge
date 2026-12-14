// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/** Only synchronization parameters survive parsing; no raw or control-session payload is retained. */
public final class SynParameters {
    public final int version,maxOutstanding,maxPacket,retransmitMs,ackMs,maxRetries,maxAck;
    private final int[] sessions;
    private SynParameters(byte[] b,int p,int size){
        version=u(b[p]);maxOutstanding=u(b[p+1]);maxPacket=word(b,p+2);
        retransmitMs=word(b,p+4);ackMs=word(b,p+6);maxRetries=u(b[p+8]);maxAck=u(b[p+9]);
        sessions=new int[size-10];for(int i=0;i<sessions.length;i++)sessions[i]=u(b[p+10+i]);
    }
    public static SynParameters parse(byte[] b,int p,int size){
        return parse(b,p,size,false);
    }
    public static SynParameters parse(byte[] b,int p,int size,boolean allowZeroTimers){
        if(size<13 || size>58 || (size-10)%3!=0 || p<0 || p+size>b.length)return null;
        SynParameters result=new SynParameters(b,p,size);
        if(result.version!=1 || result.maxOutstanding==0 || result.maxPacket<23)return null;
        if(!allowZeroTimers && (result.retransmitMs==0 || result.ackMs==0 || result.maxAck==0))return null;
        boolean[] used=new boolean[256];
        for(int i=0;i<result.sessions.length;i+=3){
            int id=result.sessions[i];if(id==0 || used[id])return null;used[id]=true;
        }
        return result;
    }
    public int controlVersionForProbe(){
        for(int i=0;i<sessions.length;i+=3){
            int version=sessions[i+2];
            if(sessions[i+1]==0 && (version==1 || version==2))return version;
        }
        return 0;
    }
    public int controlSessionForProbe(){
        for(int i=0;i<sessions.length;i+=3){
            if(sessions[i+1]==0 && (sessions[i+2]==1 || sessions[i+2]==2))return sessions[i];
        }
        return 0;
    }
    public int fileTransferSessionForProbe(){
        for(int i=0;i<sessions.length;i+=3){
            if(sessions[i+1]==1)return sessions[i];
        }
        return 0;
    }
    public boolean hasMultipleSessions(){return sessions.length>=9;}
    public int sessionsLength(){return sessions.length;}
    public boolean sameAs(SynParameters other){
        return other!=null && version==other.version && maxOutstanding==other.maxOutstanding
            && maxPacket==other.maxPacket && retransmitMs==other.retransmitMs && ackMs==other.ackMs
            && maxRetries==other.maxRetries && maxAck==other.maxAck
            && java.util.Arrays.equals(sessions,other.sessions);
    }
    public String summary(){
        StringBuilder result=new StringBuilder("version="+version+" max_outstanding="+maxOutstanding
            +" max_packet="+maxPacket+" retransmit_ms="+retransmitMs+" ack_ms="+ackMs
            +" max_retries="+maxRetries+" max_ack="+maxAck+" sessions=");
        for(int i=0;i<sessions.length;i+=3){
            if(i>0)result.append(',');result.append(sessions[i]).append(':').append(sessions[i+1]).append(':').append(sessions[i+2]);
        }
        return result.toString();
    }
    private static int word(byte[] b,int p){return u(b[p])*256+u(b[p+1]);}
    private static int u(byte b){return b&255;}
}
