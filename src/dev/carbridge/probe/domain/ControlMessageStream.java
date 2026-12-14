// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.Arrays;

/** Bounded multi-message CSM reassembly. Never logs payloads; callbacks borrow bytes. */
public final class ControlMessageStream implements AutoCloseable {
    public interface Sink {
        /** Bytes include the 6-byte CSM header and are erased immediately after return. */
        void message(int id,byte[] bytes,int length,int parameters);
    }
    public static final int MAX_MESSAGE=8192,MAX_INPUT=32768,MAX_MESSAGES=64,MAX_PARAMETERS=64;
    private final byte[] buffer=new byte[MAX_MESSAGE];
    private int received,declared=-1,total,messages;
    private String error;
    private boolean closed;
    public int pendingBytes(){return received;}
    public int messageCount(){return messages;}
    public String error(){return error;}
    public void accept(byte[] bytes,int offset,int size,Sink sink){
        if(offset<0 || size<0 || offset>bytes.length-size)throw new IllegalArgumentException("chunk bounds");
        if(closed || error!=null)return;
        for(int i=offset;i<offset+size && error==null;i++){
            if(++total>MAX_INPUT){fail("INPUT_LIMIT");break;}
            buffer[received++]=bytes[i];
            if(received==6){
                declared=u16(2);
                if(buffer[0]!=0x40 || buffer[1]!=0x40){fail("MESSAGE_MARKER");break;}
                if(declared<6 || declared>MAX_MESSAGE){fail("MESSAGE_LENGTH");break;}
            }
            if(declared>=6 && received==declared){
                int parameters=validateParameters();
                if(error!=null)break;
                if(++messages>MAX_MESSAGES){fail("MESSAGE_LIMIT");break;}
                try{sink.message(u16(4),buffer,declared,parameters);}
                catch(RuntimeException e){fail("CONSUMER_ERROR");throw e;}
                finally{Arrays.fill(buffer,(byte)0);received=0;declared=-1;}
                if(closed)break;
            }
        }
    }
    private int validateParameters(){
        int count=0;
        for(int pos=6;pos<declared;){
            if(declared-pos<4){fail("INCOMPLETE_TLV");return 0;}
            int length=u16(pos);
            if(length<4 || length>declared-pos){fail("TLV_LENGTH");return 0;}
            if(++count>MAX_PARAMETERS){fail("PARAMETER_LIMIT");return 0;}
            pos+=length;
        }
        return count;
    }
    private int u16(int offset){return (buffer[offset]&255)*256+(buffer[offset+1]&255);}
    private void fail(String reason){if(error==null)error=reason;Arrays.fill(buffer,(byte)0);received=0;declared=-1;}
    @Override public void close(){closed=true;Arrays.fill(buffer,(byte)0);received=0;declared=-1;}
}
