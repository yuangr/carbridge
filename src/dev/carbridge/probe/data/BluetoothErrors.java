// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.bluetooth.BluetoothSocketException;
import android.os.Build;
import dev.carbridge.probe.domain.ConnectionError;

public final class BluetoothErrors {
    public static String describe(String phase,Exception failure){
        Integer code=null;
        if(Build.VERSION.SDK_INT>=34)code=Api34.code(failure);
        return ConnectionError.summary(phase,failure.getClass().getSimpleName(),code);
    }
    public static String selfCheck(){
        if(Build.VERSION.SDK_INT<34)return "api_unavailable=true";
        return Api34.selfCheck();
    }
    private static final class Api34 {
        static String selfCheck(){
            return "synthetic=true "+describe("SELF_TEST",new BluetoothSocketException(BluetoothSocketException.SOCKET_CONNECTION_FAILURE));
        }
        static Integer code(Throwable failure){
            Throwable current=failure;
            for(int depth=0;depth<4 && current!=null;depth++,current=current.getCause()){
                if(current instanceof BluetoothSocketException)return ((BluetoothSocketException)current).getErrorCode();
            }
            return null;
        }
    }
    private BluetoothErrors(){}
}
