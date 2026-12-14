// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

/** Compatibility is an explicit user-selected experiment, never an automatic fallback. */
public enum ProbeMode {
    IAP2_OUTGOING("RFCOMM_CONNECT",false,false,true),
    IAP2_COMPATIBILITY("RFCOMM_COMPATIBILITY",false,false,false),
    IAP2_VERIFIED_CHANNEL("RFCOMM_VERIFIED_CHANNEL",false,false,true),
    IAP2_LINK_NEGOTIATION("IAP2_LINK_NEGOTIATION",false,false,true),
    IAP2_POST_SYNC_OBSERVE("IAP2_POST_SYNC_OBSERVE",false,false,true),
    IAP2_CERTIFICATE_PROBE("IAP2_CERTIFICATE_PROBE",false,false,true),
    IAP2_IDENTITY_PROBE("IAP2_IDENTITY_PROBE",false,false,true),
    IAP2_INCOMING_IDENTITY("IAP2_INCOMING_IDENTITY",true,false,true),
    IAP2_ASSISTED_INCOMING_IDENTITY("IAP2_ASSISTED_INCOMING_IDENTITY",true,false,true),
    IAP2_INCOMING("RFCOMM_LISTEN",true,false,true),
    SERIAL_CONTROL("RFCOMM_CONTROL",false,true,true);

    public final String reportName;
    public final boolean incoming,controlOnly,authenticate;
    public boolean usesVerifiedChannel(){return !incoming && (this==IAP2_VERIFIED_CHANNEL || negotiatesLink());}
    public boolean negotiatesLink(){return this==IAP2_LINK_NEGOTIATION || observesAfterSync() || requestsCertificate() || requestsIdentity();}
    public boolean observesAfterSync(){return this==IAP2_POST_SYNC_OBSERVE;}
    public boolean requestsCertificate(){return this==IAP2_CERTIFICATE_PROBE;}
    public boolean assisted(){return this==IAP2_ASSISTED_INCOMING_IDENTITY;}
    public boolean autoAccept(){return this==IAP2_INCOMING_IDENTITY || assisted();}
    public boolean requestsIdentity(){return this==IAP2_IDENTITY_PROBE || this==IAP2_INCOMING_IDENTITY || assisted();}
    public int timeoutSeconds(){return (this==IAP2_INCOMING_IDENTITY || assisted())?130:20;}
    public int acceptTimeoutMs(){return (this==IAP2_INCOMING_IDENTITY || assisted())?120000:20000;}
    ProbeMode(String reportName,boolean incoming,boolean controlOnly,boolean authenticate){
        this.reportName=reportName;this.incoming=incoming;this.controlOnly=controlOnly;this.authenticate=authenticate;
    }
}
