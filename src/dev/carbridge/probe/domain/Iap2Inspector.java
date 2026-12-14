// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/** Bounded incremental inspector. It validates framing, not authentication or a CarPlay session. */
public final class Iap2Inspector {
    public static final byte[] DETECTION = {(byte)0xff,0x55,0x02,0x00,(byte)0xee,0x10};
    public interface Sink {
        void marker(); void frame(Frame frame);
        /** Validated bytes are borrowed only during this callback; never retain them. */
        default void payload(Frame frame,byte[] bytes,int offset,int size){}
    }
    public static final class Frame {
        public final int length, control, sequence, acknowledgment, session, payloadLength;
        public final SynParameters syn;
        public final ControlMessageHeader controlHeader;
        public Frame(byte[] bytes, int offset, int size) {
            this(bytes, offset, size, false);
        }
        public Frame(byte[] bytes, int offset, int size, boolean allowZeroTimerSyn) {
            length=size; control=u(bytes[offset+4]); sequence=u(bytes[offset+5]);
            acknowledgment=u(bytes[offset+6]); session=u(bytes[offset+7]);
            payloadLength=size==9?0:size-10;
            syn=(control==0x80 || control==0xc0) && session==0
                ?SynParameters.parse(bytes,offset+9,payloadLength,allowZeroTimerSyn):null;
            controlHeader=(control==0x40 && session!=0)
                ?ControlMessageHeader.inspect(bytes,offset+9,payloadLength):null;
        }
        public String summary() {
            return String.format(java.util.Locale.ROOT,
                "length=%d control=0x%02X seq=%d ack=%d session=%d payload_length=%d",
                length,control,sequence,acknowledgment,session,payloadLength);
        }
    }
    private final boolean allowZeroTimerSyn;
    private final byte[] pending = new byte[65535];
    private int count;
    private long discarded, invalidHeaders, invalidPayloads;
    public Iap2Inspector(){this(false);}
    public Iap2Inspector(boolean allowZeroTimerSyn){this.allowZeroTimerSyn=allowZeroTimerSyn;}
    public long discardedBytes(){return discarded;}
    public long invalidHeaders(){return invalidHeaders;}
    public long invalidPayloads(){return invalidPayloads;}
    public int pendingBytes(){return count;}

    public void feed(byte[] bytes, int size, Sink sink) {
        if(size<0 || size>bytes.length) throw new IllegalArgumentException("input bounds");
        int offset=0;
        while(offset<size) {
            int amount=Math.min(size-offset,pending.length-count);
            if(amount==0) throw new IllegalStateException("bounded parser made no progress");
            System.arraycopy(bytes,offset,pending,count,amount);
            count+=amount; offset+=amount;
            drain(sink);
        }
    }
    private void drain(Sink sink) {
        int start=0;
        while(count-start>0) {
            if(u(pending[start])!=0xff){start++;discarded++;continue;}
            if(count-start<2)break;
            int kind=u(pending[start+1]);
            if(kind==0x55){
                int available=Math.min(6,count-start);
                boolean match=true;
                for(int i=0;i<available;i++)if(pending[start+i]!=DETECTION[i]){match=false;break;}
                if(!match){start++;discarded++;continue;}
                if(available<6)break;
                start+=6;sink.marker();continue;
            }
            if(kind!=0x5a){start++;discarded++;continue;}
            if(count-start<9)break;
            int length=(u(pending[start+2])<<8)|u(pending[start+3]);
            if(length<9 || !checksum(pending,start,9)){
                start++;invalidHeaders++;discarded++;continue;
            }
            if(count-start<length)break;
            if(length>9 && !checksum(pending,start+9,length-9)){
                start+=length;invalidPayloads++;discarded+=length;continue;
            }
            Frame frame=new Frame(pending,start,length,allowZeroTimerSyn);
            sink.payload(frame,pending,start+9,frame.payloadLength);
            start+=length;sink.frame(frame);
        }
        if(start>0){System.arraycopy(pending,start,pending,0,count-start);count-=start;}
    }
    public static boolean checksum(byte[] bytes,int offset,int length){
        int sum=0;for(int i=offset;i<offset+length;i++)sum+=u(bytes[i]);return (sum&255)==0;
    }
    private static int u(byte value){return value&255;}
}
