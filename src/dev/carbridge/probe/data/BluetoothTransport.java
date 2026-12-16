// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import java.io.IOException;
import java.util.UUID;
import dev.carbridge.probe.domain.ProbeSession;
import dev.carbridge.probe.domain.ProbeMode;
import dev.carbridge.probe.domain.VerifiedChannel;
import java.lang.reflect.InvocationTargetException;

/** Close interrupts connect/read/accept. Explicit verified-channel experiment uses one non-SDK API. */
public final class BluetoothTransport implements AutoCloseable {
    public static final UUID ACCESSORY_UUID=UUID.fromString("00000000-deca-fade-deca-deafdecacaff");
    public static final UUID PHONE_UUID=UUID.fromString("00000000-deca-fade-deca-deafdecacafe");
    public static final UUID CARPLAY_MARKER_UUID=UUID.fromString("2d8d2466-e14d-451c-88bc-7301abea291a");
    public static final UUID CONTROL_UUID=UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    public static final String UNBONDED_PLACEHOLDER_ADDRESS="00:00:00:00:"+VerifiedChannel.PEER_SUFFIX;
    private BluetoothSocket socket;
    private BluetoothServerSocket server;
    private BluetoothServerSocket markerServer;
    private boolean closed;
    private final ProbeSession.Log progress;
    public BluetoothTransport(ProbeSession.Log progress){this.progress=progress;}
    private synchronized void ownSocket(BluetoothSocket value)throws IOException{
        if(closed){value.close();throw new IOException("canceled");}socket=value;
    }
    private synchronized void ownServer(BluetoothServerSocket value)throws IOException{
        if(closed){value.close();throw new IOException("canceled");}server=value;
    }
    private synchronized void ownMarkerServer(BluetoothServerSocket value)throws IOException{
        if(closed){value.close();throw new IOException("canceled");}markerServer=value;
    }
    private void prepare(BluetoothAdapter adapter,BluetoothDevice device){
        progress.event("BT_CONTEXT","adapter_state="+adapter.getState()+" bond_state="+(device!=null?device.getBondState():-1)
            +" discovering="+adapter.isDiscovering());
        boolean requested=adapter.cancelDiscovery();
        progress.event("DISCOVERY_CANCEL_REQUEST","accepted="+requested+"；仅说明请求返回值，不证明扫描已完全停止");
    }
    private BluetoothServerSocket registerPhone(BluetoothAdapter adapter)throws IOException{
        BluetoothServerSocket listener=adapter.listenUsingRfcommWithServiceRecord("CarBridge Probe",PHONE_UUID);
        ownServer(listener);progress.event("PHONE_SERVICE_REGISTERED","uuid="+PHONE_UUID);return listener;
    }
    private void registerCarPlayMarkerBestEffort(BluetoothAdapter adapter){
        try{
            BluetoothServerSocket ms=adapter.listenUsingRfcommWithServiceRecord("Wireless CarPlay",CARPLAY_MARKER_UUID);
            ownMarkerServer(ms);
            progress.event("CARPLAY_MARKER_SDP_REGISTERED","uuid="+CARPLAY_MARKER_UUID+" security=authenticated");
        }catch(Exception first){
            try{
                BluetoothServerSocket ms=adapter.listenUsingInsecureRfcommWithServiceRecord("Wireless CarPlay",CARPLAY_MARKER_UUID);
                ownMarkerServer(ms);
                progress.event("CARPLAY_MARKER_SDP_REGISTERED","uuid="+CARPLAY_MARKER_UUID+" security=insecure");
            }catch(Exception second){
                progress.event("CARPLAY_MARKER_SDP_SKIPPED","exception="+second.getClass().getSimpleName());
            }
        }
    }
    public BluetoothSocket connect(BluetoothAdapter adapter,BluetoothDevice device,ProbeMode mode)throws IOException{
        return connect(adapter,device,mode,true);
    }
    /** Called only after the assisted session has registered its separately owned listener. */
    public BluetoothSocket connectBootstrap(BluetoothAdapter adapter,BluetoothDevice device)throws IOException{
        return connectBootstrap(adapter,device,false);
    }
    /**
     * Outbound CarPlay iAP2 wakeup on the selected peer. For verified BMW {@code 62:36}, Attempt #1
     * uses verified channel 4 and {@code useSdpFallback=true} falls back to standard SDP lookup for
     * {@link #ACCESSORY_UUID}. For all other car brands/headunits, uses standard SDP lookup directly.
     */
    public BluetoothSocket connectBootstrap(BluetoothAdapter adapter,BluetoothDevice device,boolean useSdpFallback)throws IOException{
        boolean useStandardSdp=useSdpFallback || device==null || !VerifiedChannel.matches(device.getAddress());
        if(useStandardSdp){
            prepare(adapter,device);
            progress.event("RFCOMM_SOCKET_CREATE","uuid="+ACCESSORY_UUID+" security=authenticated fallback="+(useSdpFallback?"sdp_retry":"sdp_multi_brand"));
            BluetoothSocket value=device.createRfcommSocketToServiceRecord(ACCESSORY_UUID);
            ownSocket(value);progress.event("RFCOMM_CONNECT_BEGIN","正在通过标准 iAP2 SDP 通道请求车机 CarPlay 字节通道");
            try{
                value.connect();return value;
            }catch(IOException secureErr){
                if(!useSdpFallback && device!=null && !VerifiedChannel.matches(device.getAddress())){
                    resetSocket();
                    progress.event("RFCOMM_SOCKET_CREATE","uuid="+ACCESSORY_UUID+" security=insecure fallback=sdp_insecure");
                    BluetoothSocket insecure=device.createInsecureRfcommSocketToServiceRecord(ACCESSORY_UUID);
                    ownSocket(insecure);
                    insecure.connect();return insecure;
                }
                throw secureErr;
            }
        }
        return connect(adapter,device,ProbeMode.IAP2_LINK_NEGOTIATION,false);
    }
    private BluetoothSocket connect(BluetoothAdapter adapter,BluetoothDevice device,ProbeMode mode,boolean registerService)throws IOException{
        if(mode.incoming)throw new IllegalArgumentException("incoming mode requires listen");
        boolean useVerifiedCh4=mode.usesVerifiedChannel() && device!=null && VerifiedChannel.matches(device.getAddress());
        prepare(adapter,device);
        if(!mode.controlOnly && registerService)registerPhone(adapter);
        UUID target=mode.controlOnly?CONTROL_UUID:ACCESSORY_UUID;
        progress.event("RFCOMM_SOCKET_CREATE","uuid="+target+" security="+(mode.authenticate?"authenticated":"authentication_and_encryption_not_required")
            +(mode.usesVerifiedChannel() && !useVerifiedCh4?" fallback=sdp_multi_brand":""));
        BluetoothSocket value=useVerifiedCh4?verifiedSocket(device)
            :mode.authenticate?device.createRfcommSocketToServiceRecord(target)
            :device.createInsecureRfcommSocketToServiceRecord(target);
        ownSocket(value);progress.event("RFCOMM_CONNECT_BEGIN","正在请求字节通道");
        value.connect();return value;
    }
    private BluetoothSocket verifiedSocket(BluetoothDevice device)throws IOException{
        progress.event("VERIFIED_CHANNEL_SOURCE","channel=4 record=0x1000e capture_date=2026-10-13；仅适用于本次所选宝马；不会扫描其他通道");
        progress.event("NON_SDK_INTERFACE_BEGIN","BluetoothDevice.createRfcommSocket(int)；不修改系统或绕过隐藏接口限制");
        try{
            Object value=BluetoothDevice.class.getMethod("createRfcommSocket",int.class).invoke(device,VerifiedChannel.CHANNEL);
            if(!(value instanceof BluetoothSocket))throw new IOException("unexpected socket result");
            progress.event("NON_SDK_INTERFACE_AVAILABLE","已创建通道 4 socket；尚未连接车机");
            return (BluetoothSocket)value;
        }catch(InvocationTargetException e){
            progress.event("NON_SDK_INTERFACE_INVOKE_FAILED","exception="+e.getCause().getClass().getSimpleName());
            if(e.getCause() instanceof IOException)throw (IOException)e.getCause();
            throw new IOException("non-sdk invocation failed",e);
        }catch(ReflectiveOperationException|SecurityException e){
            progress.event("NON_SDK_INTERFACE_UNAVAILABLE","exception="+e.getClass().getSimpleName()+"；未发起通道连接");
            throw new IOException("non-sdk unavailable",e);
        }
    }
    public BluetoothSocket listen(BluetoothAdapter adapter,BluetoothDevice selected)throws IOException{
        return listen(adapter,selected,20000,false);
    }
    public BluetoothSocket listen(BluetoothAdapter adapter,BluetoothDevice selected,int timeoutMs,boolean keepListener)throws IOException{
        return listen(adapter,selected,timeoutMs,keepListener,()->{});
    }
    public BluetoothSocket listen(BluetoothAdapter adapter,BluetoothDevice selected,int timeoutMs,boolean keepListener,Runnable registered)throws IOException{
        return listen(adapter,selected,timeoutMs,keepListener,false,registered);
    }
    public BluetoothSocket listen(BluetoothAdapter adapter,BluetoothDevice selected,int timeoutMs,boolean keepListener,boolean registerCarPlayMarker,Runnable registered)throws IOException{
        if(timeoutMs!=20000 && timeoutMs!=30000 && timeoutMs!=120000)throw new IllegalArgumentException("accept timeout bounds");
        prepare(adapter,selected);
        BluetoothServerSocket listener=registerPhone(adapter);
        if(registerCarPlayMarker){
            registerCarPlayMarkerBestEffort(adapter);
        }
        registered.run();
        progress.event("RFCOMM_ACCEPT_BEGIN","等待"+(selected!=null?"所选设备":"新车机")+"发起连接 timeout_ms="+timeoutMs+"；手机通道由系统分配，不硬编码通道 13");
        BluetoothSocket value=listener.accept(timeoutMs);
        ownSocket(value);
        String remoteAddr=value.getRemoteDevice().getAddress();
        boolean peerMatched;
        if(selected==null){
            peerMatched=remoteAddr!=null && remoteAddr.matches("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")
                && !"00:00:00:00:00:00".equalsIgnoreCase(remoteAddr);
        }else{
            peerMatched=remoteAddr.equalsIgnoreCase(selected.getAddress())
                || (UNBONDED_PLACEHOLDER_ADDRESS.equalsIgnoreCase(selected.getAddress()) && VerifiedChannel.matches(remoteAddr));
        }
        if(!peerMatched){
            progress.event("UNEXPECTED_PEER","接入设备不是所选设备，已关闭连接");
            close();throw new IOException("unexpected peer");
        }
        progress.event("PEER_MATCHED",selected==null?"接入新车机，已接受配对广播连接":"接入设备与所选设备一致");
        progress.event("RFCOMM_ACCEPTED","direction=incoming peer_matched=true；尚无协议或认证结论");
        if(!keepListener)listener.close();return value;
    }
    public synchronized boolean isConnected(){
        return !closed && socket!=null && socket.isConnected();
    }
    public synchronized BluetoothSocket currentSocket(){
        return closed?null:socket;
    }
    /** Closes only the active RFCOMM socket so subsequent connection retries on this transport stay permitted. */
    public synchronized void resetSocket(){
        if(socket!=null)try{socket.close();}catch(IOException ignored){}
        socket=null;
    }
    /** Closes any pending RFCOMM server listener (unblocking accept) while retaining a connected socket. */
    public synchronized void closeServer(){
        if(server!=null)try{server.close();}catch(IOException ignored){}
        if(markerServer!=null)try{markerServer.close();}catch(IOException ignored){}
        server=null;markerServer=null;
    }
    @Override public synchronized void close(){
        closed=true;
        if(socket!=null)try{socket.close();}catch(IOException ignored){}
        if(server!=null)try{server.close();}catch(IOException ignored){}
        if(markerServer!=null)try{markerServer.close();}catch(IOException ignored){}
        socket=null;server=null;markerServer=null;
    }
}
