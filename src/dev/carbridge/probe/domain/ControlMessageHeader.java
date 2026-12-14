// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/** A possible control-message prefix only; never stores parameter bytes or interprets authentication. */
public final class ControlMessageHeader {
    public final int messageId,declaredLength;
    public final boolean completeInFrame;
    private ControlMessageHeader(int id,int length,boolean complete){
        messageId=id;declaredLength=length;completeInFrame=complete;
    }
    public static ControlMessageHeader inspect(byte[] bytes,int offset,int size){
        if(size<6 || offset<0 || offset+size>bytes.length || (bytes[offset]&255)!=0x40
                || (bytes[offset+1]&255)!=0x40)return null;
        int length=(bytes[offset+2]&255)*256+(bytes[offset+3]&255);
        if(length<6)return null;
        int id=(bytes[offset+4]&255)*256+(bytes[offset+5]&255);
        return new ControlMessageHeader(id,length,length<=size);
    }
    public String summary(){
        return String.format(java.util.Locale.ROOT,"message_id=0x%04X declared_length=%d complete_in_frame=%s；只识别首个消息头，不解析参数或认证结果",
            messageId,declaredLength,completeInFrame);
    }
}
