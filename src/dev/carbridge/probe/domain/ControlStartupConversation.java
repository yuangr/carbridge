// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.List;

/**
 * Offline bridge between a bounded received control stream and startup policy.
 * It does not serialize actions, write a socket, or validate peer credentials.
 */
public final class ControlStartupConversation implements AutoCloseable {
    public interface Sink {
        /** A matched message is structurally framed and correlated only. */
        void message(int id,int parameters,boolean matched);
    }
    private final ControlStartup startup;
    private final ControlReceiver receiver;
    private boolean started,closed;

    public ControlStartupConversation(ControlStartup.Order order,int localSession,int peerSequence,int localSequence){
        startup=new ControlStartup(order);
        receiver=new ControlReceiver(localSession,peerSequence,localSequence);
    }
    public ControlStartup.State state(){return startup.state();}
    public String stopReason(){return startup.stopReason();}
    public String receiveError(){return receiver.error();}
    public boolean awaitingResponse(){return receiver.awaitingResponse();}
    public List<ControlStartup.Action> start(long now){
        if(started || closed)throw new IllegalStateException("conversation stopped");
        started=true;return startup.start(now);
    }
    /** Call only after the corresponding request bytes have been fully written and flushed. */
    public int requestWritten(ControlStartup.Action action){
        ensureOpen();
        if((action==ControlStartup.Action.REQUEST_IDENTITY && startup.state()!=ControlStartup.State.WAIT_IDENTITY)
            || (action==ControlStartup.Action.REQUEST_CERTIFICATE && startup.state()!=ControlStartup.State.WAIT_CERTIFICATE)
            || (action==ControlStartup.Action.REQUEST_FRESH_CHALLENGE_RESPONSE && startup.state()!=ControlStartup.State.WAIT_SIGNATURE))
            throw new IllegalStateException("request action is not current");
        return receiver.requestSent(expectedResponse(action));
    }
    public int frame(Iap2Inspector.Frame frame,byte[] bytes,int offset,int size,long now,Sink sink){
        ensureOpen();
        int acknowledgment=receiver.frame(frame,bytes,offset,size,(id,body,length,parameters,matched)->{
            sink.message(id,parameters,matched);
            if(matched)startup.message(id,now);
        });
        if(receiver.error()!=null)startup.cancel();
        return acknowledgment;
    }
    public List<ControlStartup.Action> identityValidated(boolean valid,long now){ensureOpen();return startup.identityValidated(valid,now);}
    public List<ControlStartup.Action> certificateValidated(boolean trusted,long now){ensureOpen();return startup.certificateValidated(trusted,now);}
    public List<ControlStartup.Action> signatureValidated(boolean verified,long now){ensureOpen();return startup.signatureValidated(verified,now);}
    public List<ControlStartup.Action> tick(long now){ensureOpen();return startup.tick(now);}
    private void ensureOpen(){if(!started || closed || startup.state()==ControlStartup.State.STOPPED)throw new IllegalStateException("conversation stopped");}
    private static int expectedResponse(ControlStartup.Action action){
        if(action==ControlStartup.Action.REQUEST_IDENTITY)return 0x1d01;
        if(action==ControlStartup.Action.REQUEST_CERTIFICATE)return 0xaa01;
        if(action==ControlStartup.Action.REQUEST_FRESH_CHALLENGE_RESPONSE)return 0xaa03;
        throw new IllegalArgumentException("action is not a request");
    }
    @Override public void close(){closed=true;receiver.close();startup.cancel();}
}
