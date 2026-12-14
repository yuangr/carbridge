// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.carbridge.probe.domain.ProbeSession;

/**
 * One-shot read-only capability probe for future PSTN telephony integration on Android 14+.
 * Inspects hidden API presence, {@link AudioDeviceInfo#TYPE_TELEPHONY} output availability,
 * and platform {@code audio/opus} MediaCodec support without opening any live audio stream
 * or interacting with Telecom calls.
 */
public final class TelephonyCapabilityProbe {

    private static final AtomicBoolean PROBED = new AtomicBoolean(false);
    private static volatile String cachedSummary;

    private TelephonyCapabilityProbe() {}

    public static void logOnce(Context context, ProbeSession.Log log) {
        if (context == null || log == null) {
            return;
        }
        String summary = cachedSummary;
        if (summary == null && PROBED.compareAndSet(false, true)) {
            summary = probe(context.getApplicationContext());
            cachedSummary = summary;
        }
        if (summary != null) {
            log.event("TELEPHONY_CAPABILITY_PROBE", summary);
        }
    }

    private static String probe(Context context) {
        boolean recordRedirectApi = hasMethod(AudioRecord.Builder.class, "setCallRedirectionMode", int.class);
        boolean trackRedirectApi = hasMethod(AudioTrack.Builder.class, "setCallRedirectionMode", int.class);
        boolean redirectConst = hasIntField(AudioManager.class, "CALL_REDIRECT_PSTN");
        boolean mgrExtractApi = hasMethod(AudioManager.class, "getCallDownlinkExtractionAudioRecord", AudioFormat.class);
        boolean mgrInjectApi = hasMethod(AudioManager.class, "getCallUplinkInjectionAudioTrack", AudioFormat.class);

        boolean hasTelephonyOut = false;
        String telephonyRates = "none";
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                AudioDeviceInfo[] outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (outs != null) {
                    for (AudioDeviceInfo dev : outs) {
                        if (dev != null && dev.getType() == AudioDeviceInfo.TYPE_TELEPHONY) {
                            hasTelephonyOut = true;
                            int[] rates = dev.getSampleRates();
                            telephonyRates = (rates != null && rates.length > 0)
                                ? Arrays.toString(rates)
                                : "any";
                            break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        String opusEnc = "none";
        String opusDec = "none";
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            MediaCodecInfo[] infos = list.getCodecInfos();
            if (infos != null) {
                for (MediaCodecInfo info : infos) {
                    if (info == null) continue;
                    String[] types = info.getSupportedTypes();
                    if (types == null) continue;
                    for (String type : types) {
                        if ("audio/opus".equalsIgnoreCase(type)) {
                            if (info.isEncoder() && "none".equals(opusEnc)) {
                                opusEnc = info.getName();
                            } else if (!info.isEncoder() && "none".equals(opusDec)) {
                                opusDec = info.getName();
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        return "sdk=" + Build.VERSION.SDK_INT
            + " shizuku_ready=" + ShizukuClient.isPermissionGranted()
            + " redirect_api=" + (recordRedirectApi && trackRedirectApi && redirectConst)
            + " record_redirect=" + recordRedirectApi
            + " track_redirect=" + trackRedirectApi
            + " mgr_extract=" + mgrExtractApi
            + " mgr_inject=" + mgrInjectApi
            + " telephony_out=" + hasTelephonyOut
            + " telephony_rates=" + telephonyRates
            + " opus_enc=" + opusEnc
            + " opus_dec=" + opusDec;
    }

    private static boolean hasMethod(Class<?> clazz, String name, Class<?>... params) {
        try {
            Method m = clazz.getMethod(name, params);
            return m != null;
        } catch (Throwable ignored) {
            try {
                Method m = clazz.getDeclaredMethod(name, params);
                return m != null;
            } catch (Throwable ignored2) {
                return false;
            }
        }
    }

    private static boolean hasIntField(Class<?> clazz, String name) {
        try {
            Field f = clazz.getField(name);
            return f != null;
        } catch (Throwable ignored) {
            try {
                Field f = clazz.getDeclaredField(name);
                return f != null;
            } catch (Throwable ignored2) {
                return false;
            }
        }
    }
}
