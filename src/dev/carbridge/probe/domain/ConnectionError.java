// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/** Known Android error numbers only. Never includes an exception's free-text message. */
public final class ConnectionError {
    private static final String[] NAMES={
        "UNSPECIFIED","L2CAP_UNKNOWN","L2CAP_ACL_FAILURE","L2CAP_CLIENT_SECURITY_FAILURE",
        "L2CAP_INSUFFICIENT_AUTHENTICATION","L2CAP_INSUFFICIENT_AUTHORIZATION",
        "L2CAP_INSUFFICIENT_ENCRYPT_KEY_SIZE","L2CAP_INSUFFICIENT_ENCRYPTION",
        "L2CAP_INVALID_SOURCE_CID","L2CAP_SOURCE_CID_ALREADY_ALLOCATED",
        "L2CAP_UNACCEPTABLE_PARAMETERS","L2CAP_INVALID_PARAMETERS","L2CAP_NO_RESOURCES",
        "L2CAP_NO_PSM_AVAILABLE","L2CAP_TIMEOUT","BLUETOOTH_OFF_FAILURE",
        "SOCKET_MANAGER_FAILURE","SOCKET_CLOSED","SOCKET_CONNECTION_FAILURE",
        "NULL_DEVICE","RPC_FAILURE","UNIX_FILE_SOCKET_CREATION_FAILURE"
    };
    public static String name(int code){return code>=0 && code<NAMES.length?NAMES[code]:"UNKNOWN_CODE";}
    public static String summary(String phase,String exceptionClass,Integer code){
        return "phase="+phase+" exception="+exceptionClass+(code==null
            ?" framework_error=unavailable":" framework_error="+code+" reason="+name(code));
    }
    public static String origin(Throwable error){
        StringBuilder out=new StringBuilder();int kept=0;
        for(int depth=0;depth<4 && error!=null;depth++,error=error.getCause()){
            for(StackTraceElement frame:error.getStackTrace()){
                String name=frame.getClassName();
                if(!(name.startsWith("android.bluetooth.") || name.startsWith("android.net.LocalSocket")
                    || name.startsWith("java.io.")))continue;
                if(kept++>=8)return out.toString();
                if(out.length()>0)out.append(" | ");
                out.append(name).append('.').append(frame.getMethodName()).append(":").append(frame.getLineNumber());
            }
        }
        return out.length()==0?"framework_origin=unavailable":out.toString();
    }
    private ConnectionError(){}
}
