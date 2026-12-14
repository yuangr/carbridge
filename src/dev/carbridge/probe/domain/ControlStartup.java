// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.List;

/**
 * Offline control-startup reducer. It owns neither transport nor cryptography.
 * Message input must already be reassembled/correlated by the link adapter.
 * Validation callbacks require external semantic/certificate/signature validation;
 * structural parsing or a Bluetooth ACK is never sufficient evidence.
 */
public final class ControlStartup {
    public enum Order { IDENTITY_FIRST, AUTHENTICATION_FIRST }
    public enum State {
        NEW, WAIT_IDENTITY, VALIDATE_IDENTITY, WAIT_CERTIFICATE, VALIDATE_CERTIFICATE,
        WAIT_SIGNATURE, VALIDATE_SIGNATURE, READY_FOR_CAPABILITIES, STOPPED
    }
    public enum Action {
        REQUEST_IDENTITY, CHECK_IDENTITY, ACCEPT_IDENTITY, REQUEST_CERTIFICATE,
        CHECK_CERTIFICATE, REQUEST_FRESH_CHALLENGE_RESPONSE, CHECK_SIGNATURE,
        REPORT_AUTHENTICATION_SUCCESS
    }
    private static final long PHASE_MS=10000, TOTAL_MS=60000;
    private static final int MAX_MESSAGES=64;
    private final Order order;
    private State state=State.NEW;
    private String stopReason;
    private long started,last,phaseStarted;
    private int messages;
    private boolean identityVerified,authenticationVerified;

    public ControlStartup(Order order){
        if(order==null)throw new IllegalArgumentException("explicit order required");
        this.order=order;
    }
    public State state(){return state;}
    public String stopReason(){return stopReason;}
    public boolean readyForCapabilities(){return state==State.READY_FOR_CAPABILITIES;}
    public List<Action> start(long now){
        if(state!=State.NEW)throw new IllegalStateException("already started");
        if(now<0)throw new IllegalArgumentException("monotonic time required");
        started=last=phaseStarted=now;
        if(order==Order.IDENTITY_FIRST){state=State.WAIT_IDENTITY;return actions(Action.REQUEST_IDENTITY);}
        state=State.WAIT_CERTIFICATE;return actions(Action.REQUEST_CERTIFICATE);
    }
    /** A link ACK only updates the clock check, never the phase or its deadline. */
    public List<Action> linkAcknowledged(long now){check(now);return actions();}
    public List<Action> tick(long now){check(now);return actions();}
    public List<Action> message(int id,long now){
        if(!check(now))return actions();
        if(id<0 || id>65535)throw new IllegalArgumentException("message id bounds");
        if(++messages>MAX_MESSAGES)return stop("MESSAGE_LIMIT");
        if(id==0xaa04 || id==0x1d03)return stop("PEER_REJECTED");
        if(state==State.WAIT_IDENTITY && id==0x1d01){
            move(State.VALIDATE_IDENTITY,now);return actions(Action.CHECK_IDENTITY);
        }
        if(state==State.WAIT_CERTIFICATE && id==0xaa01){
            move(State.VALIDATE_CERTIFICATE,now);return actions(Action.CHECK_CERTIFICATE);
        }
        if(state==State.WAIT_SIGNATURE && id==0xaa03){
            move(State.VALIDATE_SIGNATURE,now);return actions(Action.CHECK_SIGNATURE);
        }
        // These are phone-side decisions, not evidence the peer is trusted.
        if(id==0xaa05 || id==0x1d02)return stop("WRONG_DIRECTION_DECISION");
        if(id==0xaa01 || id==0xaa03 || id==0x1d01)return stop("UNEXPECTED_STARTUP_RESPONSE");
        // Capability/other notifications cannot skip validation or extend deadlines.
        return actions();
    }
    /** true means complete semantic validation, not IdentificationInspector.complete(). */
    public List<Action> identityValidated(boolean valid,long now){
        if(!check(now))return actions();
        if(state!=State.VALIDATE_IDENTITY)return stop("IDENTITY_VALIDATION_OUT_OF_ORDER");
        if(!valid)return stop("IDENTITY_NOT_VALIDATED");
        identityVerified=true;
        if(authenticationVerified){move(State.READY_FOR_CAPABILITIES,now);return actions(Action.ACCEPT_IDENTITY);}
        move(State.WAIT_CERTIFICATE,now);return actions(Action.ACCEPT_IDENTITY,Action.REQUEST_CERTIFICATE);
    }
    /** true requires an explicitly trusted accessory certificate chain and permitted algorithm. */
    public List<Action> certificateValidated(boolean trusted,long now){
        if(!check(now))return actions();
        if(state!=State.VALIDATE_CERTIFICATE)return stop("CERTIFICATE_VALIDATION_OUT_OF_ORDER");
        if(!trusted)return stop("CERTIFICATE_NOT_TRUSTED");
        move(State.WAIT_SIGNATURE,now);return actions(Action.REQUEST_FRESH_CHALLENGE_RESPONSE);
    }
    /** true requires verification bound to this session's fresh challenge and trusted certificate. */
    public List<Action> signatureValidated(boolean verified,long now){
        if(!check(now))return actions();
        if(state!=State.VALIDATE_SIGNATURE)return stop("SIGNATURE_VALIDATION_OUT_OF_ORDER");
        if(!verified)return stop("SIGNATURE_NOT_VERIFIED");
        authenticationVerified=true;
        if(identityVerified){move(State.READY_FOR_CAPABILITIES,now);return actions(Action.REPORT_AUTHENTICATION_SUCCESS);}
        move(State.WAIT_IDENTITY,now);return actions(Action.REPORT_AUTHENTICATION_SUCCESS,Action.REQUEST_IDENTITY);
    }
    public void cancel(){stop("CANCELED");}
    private boolean check(long now){
        if(state==State.NEW)throw new IllegalStateException("not started");
        if(state==State.STOPPED || state==State.READY_FOR_CAPABILITIES)return false;
        if(now<last){stop("CLOCK_REVERSED");return false;}
        last=now;
        if(now-started>=TOTAL_MS){stop("TOTAL_TIMEOUT");return false;}
        if(now-phaseStarted>=PHASE_MS){stop("PHASE_TIMEOUT");return false;}
        return true;
    }
    private void move(State next,long now){state=next;phaseStarted=now;}
    private List<Action> stop(String reason){
        if(state!=State.STOPPED){state=State.STOPPED;stopReason=reason;}
        return actions();
    }
    private static List<Action> actions(Action... values){return List.of(values);}
}
