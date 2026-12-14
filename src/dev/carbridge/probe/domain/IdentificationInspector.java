// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.Arrays;

/** Streaming structural validation only. Parameter values are skipped, never retained. */
public final class IdentificationInspector {
    public static final int MAX_MESSAGE=8192,MAX_PARAMETERS=64;
    private final byte[] header=new byte[6],tlv=new byte[4],subTlv=new byte[4];
    private int received,declared=-1,messageId=-1,tlvBytes,remaining,parameters;
    private int currentParamId=-1,subTlvBytes,subRemaining,locationSelectorMask;
    private String error;
    public int received(){return received;}
    public int declared(){return declared;}
    public int messageId(){return messageId;}
    public int parameters(){return parameters;}
    public int locationSelectorMask(){return locationSelectorMask;}
    public String error(){return error;}
    public boolean complete(){return error==null && declared>=6 && received==declared && remaining==0 && tlvBytes==0;}
    public void accept(byte[] bytes,int offset,int size,ProbeSession.Log log){
        if(offset<0 || size<0 || offset>bytes.length-size)throw new IllegalArgumentException("chunk bounds");
        for(int i=offset;i<offset+size && error==null;i++){
            if(declared>=0 && received>=declared){error="TRAILING_DATA";break;}
            int value=bytes[i]&255;
            if(received<6){
                header[received]=(byte)value;received++;
                if(received==6){
                    declared=(header[2]&255)*256+(header[3]&255);
                    messageId=(header[4]&255)*256+(header[5]&255);
                    boolean marker=header[0]==0x40 && header[1]==0x40;
                    Arrays.fill(header,(byte)0);
                    log.event("IDENTITY_MESSAGE_HEADER",String.format(java.util.Locale.ROOT,"message_id=0x%04X declared_length=%d",messageId,declared));
                    if(!marker)error="MESSAGE_MARKER";
                    else if(declared<6 || declared>MAX_MESSAGE)error="MESSAGE_LENGTH";
                    else if(messageId!=0x1d01)error="OTHER_MESSAGE";
                }
            }else{
                received++;
                if(remaining>0){
                    if(currentParamId==Iap2VehicleLocationHelper.IDENT_PARAM_LOCATION_COMPONENT){
                        if(subRemaining>0){
                            subRemaining--;
                        }else{
                            subTlv[subTlvBytes++]=(byte)value;
                            if(subTlvBytes==4){
                                int subLen=(subTlv[0]&255)*256+(subTlv[1]&255);
                                int subId=(subTlv[2]&255)*256+(subTlv[3]&255);
                                Arrays.fill(subTlv,(byte)0);subTlvBytes=0;
                                if(subLen>=4 && subLen-4<=remaining-1){
                                    subRemaining=subLen-4;
                                    if(subLen==4){
                                        if(subId==Iap2VehicleLocationHelper.COMPONENT_FLAG_GGA)locationSelectorMask|=Iap2VehicleLocationHelper.MASK_GGA;
                                        else if(subId==Iap2VehicleLocationHelper.COMPONENT_FLAG_RMC)locationSelectorMask|=Iap2VehicleLocationHelper.MASK_RMC;
                                        else if(subId==Iap2VehicleLocationHelper.COMPONENT_FLAG_PASCD)locationSelectorMask|=Iap2VehicleLocationHelper.MASK_PASCD;
                                    }
                                }else{
                                    currentParamId=-1;
                                }
                            }
                        }
                    }
                    remaining--;
                    if(remaining==0){currentParamId=-1;subTlvBytes=0;subRemaining=0;Arrays.fill(subTlv,(byte)0);}
                }else{
                    tlv[tlvBytes++]=(byte)value;
                    if(tlvBytes==4){
                        int length=(tlv[0]&255)*256+(tlv[1]&255),id=(tlv[2]&255)*256+(tlv[3]&255);
                        Arrays.fill(tlv,(byte)0);tlvBytes=0;
                        if(length<4 || length-4>declared-received)error="TLV_LENGTH";
                        else if(++parameters>MAX_PARAMETERS)error="PARAMETER_LIMIT";
                        else{
                            remaining=length-4;
                            currentParamId=remaining>0?id:-1;
                            subTlvBytes=0;subRemaining=0;Arrays.fill(subTlv,(byte)0);
                            log.event("IDENTITY_PARAMETER",String.format(java.util.Locale.ROOT,"id=0x%04X length=%d；不记录参数值",id,length));
                        }
                    }
                }
                if(received==declared && (remaining!=0 || tlvBytes!=0))error="INCOMPLETE_TLV";
            }
        }
    }
    public void clear(){Arrays.fill(header,(byte)0);Arrays.fill(tlv,(byte)0);Arrays.fill(subTlv,(byte)0);currentParamId=-1;subTlvBytes=0;subRemaining=0;locationSelectorMask=0;}
}
