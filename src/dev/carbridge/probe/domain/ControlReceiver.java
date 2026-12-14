// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** Offline receive adapter for checksum-validated frames; one outstanding request/window. */
public final class ControlReceiver implements AutoCloseable {
    public interface Sink {
        /** Borrowed CSM bytes; matched is correlation only, never semantic/authentication acceptance. */
        void message(int id,byte[] bytes,int length,int parameters,boolean matched);
    }
    private final ControlMessageStream stream=new ControlMessageStream();
    private final int localSession;
    private int peerSequence,localSequence,acknowledgedSequence,expected=-1,generation,messageGeneration=-1;
    private boolean pending,closed;
    private String error;
    private byte[] lastDigest;
    public ControlReceiver(int localSession,int peerSequence,int localSequence){
        if(localSession<1 || localSession>255 || peerSequence<0 || peerSequence>255 || localSequence<0 || localSequence>255)
            throw new IllegalArgumentException("session/sequence bounds");
        this.localSession=localSession;this.peerSequence=peerSequence;
        this.localSequence=this.acknowledgedSequence=localSequence;
    }
    public String error(){return error;}
    public boolean awaitingResponse(){return pending;}
    /** Reserve sequence before the caller writes; I/O failure requires closing this adapter. */
    public int requestSent(int expectedResponse){
        if(closed || error!=null)throw new IllegalStateException("receiver stopped");
        if(pending || stream.pendingBytes()!=0)throw new IllegalStateException("previous request/message pending");
        if(expectedResponse<0 || expectedResponse>65535)throw new IllegalArgumentException("response bounds");
        localSequence=(localSequence+1)&255;expected=expectedResponse;pending=true;generation++;
        return localSequence;
    }
    /** Returns peer sequence to ACK for valid data/duplicates, or -1 for pure ACK/error. */
    public int frame(Iap2Inspector.Frame frame,byte[] payload,int offset,int size,Sink sink){
        if(offset<0 || size<0 || offset>payload.length-size)throw new IllegalArgumentException("payload bounds");
        if(closed || error!=null)return -1;
        if(frame.control!=0x40 || frame.length>1024 || size!=frame.payloadLength){fail("UNSUPPORTED_FRAME");return -1;}
        boolean currentAck=frame.acknowledgment==localSequence;
        if(!currentAck && frame.acknowledgment!=acknowledgedSequence){fail("ACK_MISMATCH");return -1;}
        if(currentAck)acknowledgedSequence=localSequence;
        if(size==0){
            if(frame.session!=0 || frame.sequence!=peerSequence)fail("ACK_SEQUENCE_OR_SESSION");
            return -1; // Neither release the request nor reset a stage deadline.
        }
        if(frame.session!=localSession){fail("SESSION_MISMATCH");return -1;}
        byte[] digest=digest(payload,offset,size);
        if(frame.sequence==peerSequence && lastDigest!=null){
            boolean same=Arrays.equals(digest,lastDigest);Arrays.fill(digest,(byte)0);
            if(!same){fail("DUPLICATE_CHANGED");return -1;}
            return peerSequence;
        }
        if(frame.sequence!=((peerSequence+1)&255)){Arrays.fill(digest,(byte)0);fail("SEQUENCE_MISMATCH");return -1;}
        if(lastDigest!=null)Arrays.fill(lastDigest,(byte)0);
        lastDigest=digest;peerSequence=frame.sequence;
        if(stream.pendingBytes()==0)messageGeneration=pending && currentAck?generation:-1;
        else if(!currentAck)messageGeneration=-1;
        try{
            stream.accept(payload,offset,size,(id,bytes,length,parameters)->{
                boolean matched=pending && messageGeneration==generation && id==expected;
                if(matched)pending=false;
                sink.message(id,bytes,length,parameters,matched);
                messageGeneration=pending && currentAck?generation:-1;
            });
        }catch(RuntimeException e){fail("CONSUMER_ERROR");throw e;}
        if(closed)return -1;
        if(stream.error()!=null){fail(stream.error());return -1;}
        return peerSequence;
    }
    private static byte[] digest(byte[] bytes,int offset,int size){
        try{MessageDigest value=MessageDigest.getInstance("SHA-256");value.update(bytes,offset,size);return value.digest();}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException("SHA-256 unavailable");}
    }
    private void fail(String reason){if(error==null)error=reason;close();}
    @Override public void close(){
        closed=true;pending=false;stream.close();
        if(lastDigest!=null){Arrays.fill(lastDigest,(byte)0);lastDigest=null;}
    }
}
