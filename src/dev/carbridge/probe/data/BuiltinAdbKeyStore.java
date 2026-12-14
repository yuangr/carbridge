// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

import dev.carbridge.probe.domain.AdbProtocol;

/**
 * Persistent RSA-2048 identity &amp; self-signed X.509 mTLS keystore for CarBridge's
 * built-in Wireless ADB client. Once paired once via 6-digit PIN, this key remains trusted
 * across app restarts and phone reboots.
 */
public final class BuiltinAdbKeyStore {

    private static final String PREFS_NAME = "carbridge_adb_identity";
    private static final String KEY_PRIVATE_PK8_B64 = "rsa_pk8_b64";
    private static final String KEY_CERT_DER_B64 = "x509_der_b64";
    private static final String KEY_PAIRED = "adb_paired_ok";
    private static final String KEY_LAST_STATUS = "last_status_note";
    private static final String KEY_ALIAS = "carbridge-adb";

    private static volatile BuiltinAdbKeyStore instance;

    private final SharedPreferences prefs;
    private final PrivateKey privateKey;
    private final RSAPublicKey publicKey;
    private final X509Certificate certificate;
    private final SSLContext sslContext;

    private BuiltinAdbKeyStore(Context appCtx) throws Exception {
        this.prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        PrivateKey priv = null;
        X509Certificate cert = null;

        String privB64 = prefs.getString(KEY_PRIVATE_PK8_B64, null);
        String certB64 = prefs.getString(KEY_CERT_DER_B64, null);
        if (privB64 != null && certB64 != null && !privB64.isEmpty() && !certB64.isEmpty()) {
            try {
                byte[] privBytes = Base64.decode(privB64, Base64.NO_WRAP);
                byte[] certBytes = Base64.decode(certB64, Base64.NO_WRAP);
                priv = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(privBytes));
                cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(certBytes));
            } catch (Throwable ignored) {
                priv = null;
                cert = null;
            }
        }

        if (priv == null || cert == null || !(cert.getPublicKey() instanceof RSAPublicKey)) {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4), new SecureRandom());
            KeyPair kp = kpg.generateKeyPair();
            byte[] certDer = AdbProtocol.buildSelfSignedX509Der(kp, "CarBridge");
            priv = kp.getPrivate();
            cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(certDer));

            prefs.edit()
                .putString(KEY_PRIVATE_PK8_B64, Base64.encodeToString(priv.getEncoded(), Base64.NO_WRAP))
                .putString(KEY_CERT_DER_B64, Base64.encodeToString(certDer, Base64.NO_WRAP))
                .putBoolean(KEY_PAIRED, false)
                .apply();
        }

        this.privateKey = priv;
        this.certificate = cert;
        this.publicKey = (RSAPublicKey) cert.getPublicKey();
        this.sslContext = buildTlsContext(this.privateKey, this.certificate);
    }

    public static BuiltinAdbKeyStore getInstance(Context ctx) throws Exception {
        BuiltinAdbKeyStore cur = instance;
        if (cur == null) {
            synchronized (BuiltinAdbKeyStore.class) {
                cur = instance;
                if (cur == null) {
                    cur = new BuiltinAdbKeyStore(ctx.getApplicationContext());
                    instance = cur;
                }
            }
        }
        return cur;
    }

    public static boolean isPaired(Context ctx) {
        if (ctx == null) return false;
        return ctx.getApplicationContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PAIRED, false);
    }

    public static void setPaired(Context ctx, boolean paired) {
        if (ctx == null) return;
        ctx.getApplicationContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PAIRED, paired)
            .apply();
    }

    public static String getLastStatusNote(Context ctx) {
        if (ctx == null) return "";
        String v = ctx.getApplicationContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_STATUS, "");
        return v != null ? v : "";
    }

    public static void setLastStatusNote(Context ctx, String note) {
        if (ctx == null) return;
        ctx.getApplicationContext()
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STATUS, note == null ? "" : note)
            .apply();
    }

    public SSLContext getSslContext() {
        return sslContext;
    }

    public PrivateKey getPrivateKey() {
        return privateKey;
    }

    public byte[] getEncodedAdbUserPubKey() {
        return AdbProtocol.encodeAdbUserPubkey(publicKey, "CarBridge@android");
    }

    private static SSLContext buildTlsContext(PrivateKey privateKey, X509Certificate certificate) throws Exception {
        X509ExtendedKeyManager km = new X509ExtendedKeyManager() {
            @Override public String[] getClientAliases(String keyType, Principal[] issuers) {
                return isRsaKeyType(keyType) ? new String[] { KEY_ALIAS } : null;
            }
            @Override public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
                if (keyTypes != null) {
                    for (String t : keyTypes) {
                        if (isRsaKeyType(t)) return KEY_ALIAS;
                    }
                }
                return KEY_ALIAS;
            }
            @Override public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers, SSLEngine engine) {
                return chooseClientAlias(keyTypes, issuers, null);
            }
            @Override public String[] getServerAliases(String keyType, Principal[] issuers) { return null; }
            @Override public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) { return null; }
            @Override public X509Certificate[] getCertificateChain(String alias) {
                return KEY_ALIAS.equals(alias) ? new X509Certificate[] { certificate } : null;
            }
            @Override public PrivateKey getPrivateKey(String alias) {
                return KEY_ALIAS.equals(alias) ? privateKey : null;
            }
            private boolean isRsaKeyType(String keyType) {
                return keyType != null && (keyType.equalsIgnoreCase("RSA")
                    || keyType.toUpperCase().startsWith("RSA_"));
            }
        };

        X509ExtendedTrustManager tm = new X509ExtendedTrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };

        SSLContext sc = SSLContext.getInstance("TLSv1.3");
        sc.init(new KeyManager[] { km }, new javax.net.ssl.TrustManager[] { tm }, new SecureRandom());
        return sc;
    }
}
