// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

import dev.carbridge.probe.domain.AdbProtocol;
import dev.carbridge.probe.domain.IpcSecurityPolicy;

/**
 * Persistent RSA-2048 identity &amp; self-signed X.509 mTLS keystore for CarBridge's
 * built-in Wireless ADB client. Once paired once via 6-digit PIN, this key remains trusted
 * across app restarts and phone reboots.
 */
public final class BuiltinAdbKeyStore {

    private static final String PREFS_NAME = "carbridge_adb_identity";
    private static final String KEY_PRIVATE_PK8_B64 = "rsa_pk8_b64";
    private static final String KEY_PRIVATE_PK8_ENC_B64 = "rsa_pk8_enc_b64";
    private static final String KEY_PRIVATE_PK8_IV_B64 = "rsa_pk8_iv_b64";
    private static final String KEY_CERT_DER_B64 = "x509_der_b64";
    private static final String KEY_PAIRED = "adb_paired_ok";
    private static final String KEY_LAST_STATUS = "last_status_note";
    private static final String KEY_ALIAS = "carbridge-adb";
    private static final String KEYSTORE_AES_ALIAS = "carbridge_adb_wrap_aes";
    private static final int GCM_TAG_BITS = 128;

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

        String encPrivB64 = prefs.getString(KEY_PRIVATE_PK8_ENC_B64, null);
        String encIvB64 = prefs.getString(KEY_PRIVATE_PK8_IV_B64, null);
        String privB64 = prefs.getString(KEY_PRIVATE_PK8_B64, null);
        String certB64 = prefs.getString(KEY_CERT_DER_B64, null);
        if (certB64 != null && !certB64.isEmpty()) {
            try {
                byte[] privBytes = null;
                boolean migratedFromPlaintext = false;
                if (encPrivB64 != null && !encPrivB64.isEmpty() && encIvB64 != null && !encIvB64.isEmpty()) {
                    privBytes = decryptPrivateKeyWithKeystore(encPrivB64, encIvB64);
                } else if (privB64 != null && !privB64.isEmpty()) {
                    privBytes = Base64.decode(privB64, Base64.NO_WRAP);
                    migratedFromPlaintext = true;
                }
                if (privBytes != null && privBytes.length > 0) {
                    byte[] certBytes = Base64.decode(certB64, Base64.NO_WRAP);
                    priv = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(privBytes));
                    cert = (X509Certificate) CertificateFactory.getInstance("X.509")
                        .generateCertificate(new ByteArrayInputStream(certBytes));
                    if (migratedFromPlaintext && priv != null && cert != null) {
                        persistEncryptedPrivateKey(prefs, priv.getEncoded(), certBytes, true);
                    }
                }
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
            persistEncryptedPrivateKey(prefs, priv.getEncoded(), certDer, false);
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

    private static SecretKey getOrCreateWrappingKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEYSTORE_AES_ALIAS)) {
            KeyStore.Entry entry = ks.getEntry(KEYSTORE_AES_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(
                KEYSTORE_AES_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return kg.generateKey();
    }

    private static byte[] decryptPrivateKeyWithKeystore(String encB64, String ivB64) throws Exception {
        SecretKey key = getOrCreateWrappingKey();
        byte[] iv = Base64.decode(ivB64, Base64.NO_WRAP);
        byte[] cipherBytes = Base64.decode(encB64, Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
        return cipher.doFinal(cipherBytes);
    }

    private static void persistEncryptedPrivateKey(
            SharedPreferences prefs,
            byte[] pkcs8Bytes,
            byte[] certDer,
            boolean preservePairedFlag) {
        SharedPreferences.Editor ed = prefs.edit();
        try {
            SecretKey key = getOrCreateWrappingKey();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] enc = cipher.doFinal(pkcs8Bytes);
            byte[] iv = cipher.getIV();
            ed.putString(KEY_PRIVATE_PK8_ENC_B64, Base64.encodeToString(enc, Base64.NO_WRAP))
                .putString(KEY_PRIVATE_PK8_IV_B64, Base64.encodeToString(iv, Base64.NO_WRAP))
                .remove(KEY_PRIVATE_PK8_B64);
        } catch (Throwable keystoreUnavailable) {
            if (!preservePairedFlag) {
                ed.putString(KEY_PRIVATE_PK8_B64, Base64.encodeToString(pkcs8Bytes, Base64.NO_WRAP));
            }
        }
        ed.putString(KEY_CERT_DER_B64, Base64.encodeToString(certDer, Base64.NO_WRAP));
        if (!preservePairedFlag) {
            ed.putBoolean(KEY_PAIRED, false);
        }
        ed.apply();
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
            private Set<String> collectLocalInterfaceHosts() {
                Set<String> hosts = new HashSet<>();
                hosts.add("127.0.0.1");
                hosts.add("::1");
                try {
                    Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
                    while (nifs != null && nifs.hasMoreElements()) {
                        NetworkInterface nif = nifs.nextElement();
                        if (nif == null) continue;
                        Enumeration<InetAddress> addrs = nif.getInetAddresses();
                        while (addrs != null && addrs.hasMoreElements()) {
                            InetAddress a = addrs.nextElement();
                            if (a != null && a.getHostAddress() != null) {
                                hosts.add(a.getHostAddress());
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                return hosts;
            }

            private boolean isLocalDevicePeer(InetAddress addr, String peerHost) {
                if (addr != null) {
                    if (addr.isLoopbackAddress()) {
                        return true;
                    }
                    try {
                        if (NetworkInterface.getByInetAddress(addr) != null) {
                            return true;
                        }
                    } catch (Throwable ignored) {}
                    return IpcSecurityPolicy.isLocalDeviceAdbHost(
                        addr.getHostAddress(), collectLocalInterfaceHosts());
                }
                if (peerHost != null && !peerHost.isEmpty()) {
                    return IpcSecurityPolicy.isLocalDeviceAdbHost(
                        peerHost, collectLocalInterfaceHosts());
                }
                return true;
            }

            private void verifyChainAndLocalDevice(X509Certificate[] chain, InetAddress addr, String peerHost)
                    throws CertificateException {
                if (chain == null || chain.length == 0 || chain[0] == null) {
                    throw new CertificateException("Empty ADB TLS server certificate chain");
                }
                if (!isLocalDevicePeer(addr, peerHost)) {
                    throw new CertificateException("Refusing remote ADB TLS peer");
                }
            }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
                    throws CertificateException {
                verifyChainAndLocalDevice(chain, socket != null ? socket.getInetAddress() : null, null);
            }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                    throws CertificateException {
                verifyChainAndLocalDevice(chain, null, engine != null ? engine.getPeerHost() : null);
            }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                verifyChainAndLocalDevice(chain, null, null);
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };

        SSLContext sc = SSLContext.getInstance("TLSv1.3");
        sc.init(new KeyManager[] { km }, new javax.net.ssl.TrustManager[] { tm }, new SecureRandom());
        return sc;
    }
}
