// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.location.provider.ProviderProperties;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;

import java.util.Locale;

import dev.carbridge.probe.domain.Iap2VehicleLocationHelper;
import dev.carbridge.probe.domain.ProbeSession;

/**
 * Opt-in experimental bridge injecting fused BMW iDrive 8.5 GNSS + {@code $PASCD} wheel speed
 * into Android {@link LocationManager#GPS_PROVIDER} as a test provider.
 *
 * <p>Safety &amp; privacy guarantees:
 * <ul>
 *   <li>Disabled by default; requires explicit opt-in via {@link AppPreferences#loadVehicleGnssInjection}.</li>
 *   <li>Always removes the test provider on {@link #stop(ProbeSession.Log)} or toggle-off so
 *       the phone's native GPS is never left overridden after disconnect.</li>
 *   <li>Never logs latitude, longitude, or raw NMEA strings.</li>
 * </ul>
 */
public final class VehicleGnssMockInjector {

    private final Context appContext;
    private final Iap2VehicleLocationHelper.VehicleLocationFuser fuser =
        new Iap2VehicleLocationHelper.VehicleLocationFuser();
    private final Iap2VehicleLocationHelper.VehicleGnssDatumCalibrator datumCalibrator =
        new Iap2VehicleLocationHelper.VehicleGnssDatumCalibrator();

    private boolean providerRegistered = false;
    private boolean grantAttempted = false;
    private boolean locationGrantAttempted = false;
    private boolean permissionDeniedLogged = false;
    private boolean refDeniedLogged = false;
    private boolean driftRejectLogged = false;
    private boolean datumWaitingLogged = false;
    private boolean cachedDatumAttempted = false;
    private boolean cachedDatumPrimed = false;
    private long consecutiveDrSinceMs = 0L;
    private boolean drPausedLogged = false;
    private long lastInjectedFixReceivedAtMs = 0L;
    private long injectedCount = 0L;
    private long lastStatusLogMs = 0L;

    // Native phone WGS-84 reference snapshot captured BEFORE registering mock GPS_PROVIDER.
    private boolean hasNativeRef = false;
    private double nativeRefLat = 0.0;
    private double nativeRefLon = 0.0;
    private float nativeRefAccM = 999f;
    private long nativeRefTimeMs = 0L;
    private String nativeRefProvider = "none";

    public VehicleGnssMockInjector(Context context) {
        this.appContext = context != null ? context.getApplicationContext() : null;
    }

    public synchronized void onVehicleLocation(
            Iap2VehicleLocationHelper.VehicleLocationSnapshot snap,
            ProbeSession.Log log) {
        if (appContext == null) {
            return;
        }
        if (!AppPreferences.loadVehicleGnssInjection(appContext)) {
            if (providerRegistered) {
                stop(log);
            }
            return;
        }
        if (snap == null || !snap.hasFix || snap.fixReceivedAtMs <= lastInjectedFixReceivedAtMs) {
            // Skip $PASCD-only updates so we never re-inject stale $GPGGA coordinates with a newer
            // timestamp (which caused backward sawtooth jumps at driving speed).
            return;
        }
        long nowMs = System.currentTimeMillis();
        Iap2VehicleLocationHelper.FusedLocationFix fix = fuser.fuse(snap, nowMs);
        if (fix == null) {
            return;
        }
        LocationManager lm = (LocationManager) appContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            return;
        }

        String profileId = AppPreferences.loadHeadunitProfileId(appContext);
        if (!cachedDatumAttempted) {
            cachedDatumAttempted = true;
            String cachedName = AppPreferences.loadCachedVehicleGnssDatum(appContext, profileId);
            if (Iap2VehicleLocationHelper.GnssDatumMode.WGS84.name().equals(cachedName)) {
                datumCalibrator.primeCachedMode(Iap2VehicleLocationHelper.GnssDatumMode.WGS84);
                cachedDatumPrimed = datumCalibrator.isProvisional();
            } else if (Iap2VehicleLocationHelper.GnssDatumMode.GCJ02_TO_WGS84.name().equals(cachedName)) {
                datumCalibrator.primeCachedMode(Iap2VehicleLocationHelper.GnssDatumMode.GCJ02_TO_WGS84);
                cachedDatumPrimed = datumCalibrator.isProvisional();
            }
            if (cachedDatumPrimed && log != null) {
                log.event("VEHICLE_GNSS_DATUM_CACHE_PRIMED",
                    "mode=" + datumCalibrator.getMode().name());
            }
        }
        if (datumCalibrator.getMode() == Iap2VehicleLocationHelper.GnssDatumMode.AUTO_PENDING
                || datumCalibrator.isProvisional()) {
            refreshNativeReference(lm, nowMs, log);
        }
        long refAgeMs = hasNativeRef ? Math.max(0L, nowMs - nativeRefTimeMs) : Long.MAX_VALUE;
        Iap2VehicleLocationHelper.DatumCalibrationDecision cal = datumCalibrator.evaluate(
            fix.latitudeDeg, fix.longitudeDeg,
            hasNativeRef, nativeRefLat, nativeRefLon, nativeRefAccM, refAgeMs);
        if (cal.justLocked) {
            cachedDatumPrimed = false;
            AppPreferences.saveCachedVehicleGnssDatum(appContext, profileId, cal.mode.name());
            if (log != null) {
                log.event("VEHICLE_GNSS_DATUM_CALIBRATED", String.format(Locale.ROOT,
                    "mode=%s ref=%s refAcc=%.0fm refAgeMs=%d rawDeltaM=%.0f convDeltaM=%.0f",
                    cal.mode.name(), nativeRefProvider, nativeRefAccM, refAgeMs,
                    cal.rawDeltaM, cal.convertedDeltaM));
            }
        }
        if (cal.rejected) {
            if (cachedDatumPrimed && cal.mode == Iap2VehicleLocationHelper.GnssDatumMode.AUTO_PENDING) {
                cachedDatumPrimed = false;
                AppPreferences.saveCachedVehicleGnssDatum(appContext, profileId, "");
            }
            if (cal.mode == Iap2VehicleLocationHelper.GnssDatumMode.AUTO_PENDING && !hasNativeRef) {
                if (!datumWaitingLogged && log != null) {
                    datumWaitingLogged = true;
                    log.event("VEHICLE_GNSS_DATUM_WAITING",
                        "reason=no_native_ref action=keep_phone_gnss");
                }
            } else if (!driftRejectLogged && log != null) {
                driftRejectLogged = true;
                log.event("VEHICLE_GNSS_OFFSET_REJECTED", String.format(Locale.ROOT,
                    "ref=%s refAcc=%.0fm rawDeltaM=%.0f convDeltaM=%.0f action=keep_phone_gnss",
                    nativeRefProvider, nativeRefAccM, cal.rawDeltaM, cal.convertedDeltaM));
            }
            return;
        }

        if (!providerRegistered) {
            if (!ensureTestProvider(lm, log)) {
                return;
            }
        }
        if (fix.fixQuality == 6) {
            if (consecutiveDrSinceMs == 0L) {
                consecutiveDrSinceMs = nowMs;
            }
            if (Iap2VehicleLocationHelper.shouldPauseDrInjection(
                    fix.fixQuality, fix.gear, fix.hasSpeed, fix.speedMps, consecutiveDrSinceMs, nowMs)) {
                if (!drPausedLogged && log != null) {
                    drPausedLogged = true;
                    boolean parked = (fix.gear == 'P' || fix.gear == 'p')
                        && (!fix.hasSpeed || fix.speedMps <= Iap2VehicleLocationHelper.PARKED_DR_SPEED_THRESHOLD_MPS);
                    log.event("VEHICLE_GNSS_DR_PAUSED",
                        "reason=" + (parked ? "parked_dr" : "dr_timeout")
                            + " gear=" + fix.gear
                            + " heldMs=" + Math.max(0L, nowMs - consecutiveDrSinceMs)
                            + " action=keep_phone_gnss");
                }
                return;
            }
        } else if (fix.fixQuality == 1 || fix.fixQuality == 2) {
            consecutiveDrSinceMs = 0L;
            drPausedLogged = false;
        }
        try {
            Location loc = new Location(LocationManager.GPS_PROVIDER);
            loc.setLatitude(cal.outputLatDeg);
            loc.setLongitude(cal.outputLonDeg);
            loc.setAccuracy(fix.accuracyM);
            loc.setTime(nowMs);
            loc.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            if (fix.hasAltitude) {
                loc.setAltitude(fix.altitudeM);
                if (Build.VERSION.SDK_INT >= 26) {
                    loc.setVerticalAccuracyMeters(10.0f);
                }
            }
            if (fix.hasSpeed) {
                loc.setSpeed(fix.speedMps);
                if (Build.VERSION.SDK_INT >= 26) {
                    loc.setSpeedAccuracyMetersPerSecond(fix.speedFromWheel ? 0.5f : 2.0f);
                }
            }
            if (fix.hasBearing) {
                loc.setBearing(fix.bearingDeg);
                if (Build.VERSION.SDK_INT >= 26) {
                    loc.setBearingAccuracyDegrees(15.0f);
                }
            }
            // BMW MGU omits satellite count in $GPGGA (sats=0); populate a realistic satellite
            // count extra so navigation apps (e.g. Amap) do not discard GPS_PROVIDER as 0-sat.
            int effSats = fix.satellitesUsed > 0 ? fix.satellitesUsed : (fix.fixQuality == 6 ? 4 : 8);
            Bundle extras = new Bundle();
            extras.putInt("satellites", effSats);
            loc.setExtras(extras);

            lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, loc);
            lastInjectedFixReceivedAtMs = snap.fixReceivedAtMs;
            injectedCount++;
            if (injectedCount == 1L || (nowMs - lastStatusLogMs) >= 30_000L) {
                lastStatusLogMs = nowMs;
                if (log != null) {
                    log.event("VEHICLE_GNSS_INJECT_STATE", String.format(Locale.ROOT,
                        "state=active count=%d q=%d acc=%.1fm sats=%d datum=%s wheel_spd=%s speed_kmh=%s gear=%c",
                        injectedCount, fix.fixQuality, fix.accuracyM, effSats,
                        cal.mode.name(), fix.speedFromWheel,
                        fix.hasSpeed ? String.format(Locale.ROOT, "%.1f", fix.speedMps * 3.6f) : "na",
                        fix.gear));
                }
            }
        } catch (SecurityException sec) {
            providerRegistered = false;
            if (!permissionDeniedLogged && log != null) {
                permissionDeniedLogged = true;
                log.event("VEHICLE_GNSS_INJECT_STATE", "state=denied err=SecurityException");
            }
        } catch (Throwable t) {
            providerRegistered = false;
            if (log != null) {
                log.event("VEHICLE_GNSS_INJECT_STATE", "state=err err=" + t.getClass().getSimpleName());
            }
        }
    }

    private void refreshNativeReference(LocationManager lm, long nowMs, ProbeSession.Log log) {
        // Before GPS_PROVIDER is overridden, prefer real GPS_PROVIDER first, then FUSED/NETWORK.
        // Once GPS_PROVIDER is mocked, only consult unmocked NETWORK_PROVIDER so we never compare
        // against our own injected mock fix.
        String[] providers = providerRegistered
            ? new String[] { LocationManager.NETWORK_PROVIDER }
            : new String[] {
                LocationManager.GPS_PROVIDER,
                LocationManager.FUSED_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            };
        for (String provider : providers) {
            try {
                Location last = lm.getLastKnownLocation(provider);
                if (last == null || isMockLocation(last)) {
                    continue;
                }
                long t = last.getTime();
                long ageMs = nowMs - t;
                boolean isNetwork = LocationManager.NETWORK_PROVIDER.equals(provider);
                long maxAgeMs = isNetwork ? 30_000L : 180_000L;
                float maxAccM = isNetwork ? 30f : 120f;
                if (t <= 0L || ageMs < 0L || ageMs > maxAgeMs) {
                    continue;
                }
                float acc = last.hasAccuracy() ? last.getAccuracy() : 100f;
                if (acc <= 0f || acc > maxAccM) {
                    continue;
                }
                if (!hasNativeRef || acc < nativeRefAccM || t > nativeRefTimeMs) {
                    hasNativeRef = true;
                    nativeRefLat = last.getLatitude();
                    nativeRefLon = last.getLongitude();
                    nativeRefAccM = acc;
                    nativeRefTimeMs = t;
                    nativeRefProvider = provider;
                }
                if (LocationManager.GPS_PROVIDER.equals(provider) && acc <= 40f && ageMs <= 60_000L) {
                    break;
                }
            } catch (SecurityException sec) {
                if (!refDeniedLogged && log != null) {
                    refDeniedLogged = true;
                    log.event("VEHICLE_GNSS_REF_DENIED", "provider=" + provider + " err=SecurityException");
                }
                if (!locationGrantAttempted) {
                    locationGrantAttempted = true;
                    CarDisplayController.grantMockLocation();
                }
            } catch (IllegalArgumentException ignored) {
            } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isMockLocation(Location loc) {
        if (loc == null) return false;
        if (Build.VERSION.SDK_INT >= 31) {
            return loc.isMock();
        }
        return loc.isFromMockProvider();
    }

    private boolean ensureTestProvider(LocationManager lm, ProbeSession.Log log) {
        if (!grantAttempted) {
            grantAttempted = true;
            CarDisplayController.grantMockLocation();
        }
        try {
            try {
                lm.removeTestProvider(LocationManager.GPS_PROVIDER);
            } catch (Throwable ignored) {}
            ProviderProperties props = new ProviderProperties.Builder()
                .setHasSatelliteRequirement(true)
                .setHasAltitudeSupport(true)
                .setHasSpeedSupport(true)
                .setHasBearingSupport(true)
                .setPowerUsage(ProviderProperties.POWER_USAGE_LOW)
                .setAccuracy(ProviderProperties.ACCURACY_FINE)
                .build();
            lm.addTestProvider(LocationManager.GPS_PROVIDER, props);
            lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true);
            providerRegistered = true;
            permissionDeniedLogged = false;
            if (log != null) {
                log.event("VEHICLE_GNSS_INJECT_STATE", "state=provider_registered");
            }
            return true;
        } catch (SecurityException sec) {
            if (!permissionDeniedLogged && log != null) {
                permissionDeniedLogged = true;
                log.event("VEHICLE_GNSS_INJECT_STATE", "state=denied err=SecurityException");
            }
            return false;
        } catch (Throwable t) {
            if (log != null) {
                log.event("VEHICLE_GNSS_INJECT_STATE", "state=register_err err=" + t.getClass().getSimpleName());
            }
            return false;
        }
    }

    public synchronized void stop(ProbeSession.Log log) {
        fuser.reset();
        datumCalibrator.reset();
        if (providerRegistered && appContext != null) {
            try {
                LocationManager lm = (LocationManager) appContext.getSystemService(Context.LOCATION_SERVICE);
                if (lm != null) {
                    lm.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false);
                    lm.removeTestProvider(LocationManager.GPS_PROVIDER);
                }
            } catch (Throwable ignored) {}
            if (log != null) {
                log.event("VEHICLE_GNSS_INJECT_STATE", "state=stopped total_injected=" + injectedCount);
            }
        }
        providerRegistered = false;
        grantAttempted = false;
        locationGrantAttempted = false;
        permissionDeniedLogged = false;
        refDeniedLogged = false;
        driftRejectLogged = false;
        datumWaitingLogged = false;
        cachedDatumAttempted = false;
        cachedDatumPrimed = false;
        consecutiveDrSinceMs = 0L;
        drPausedLogged = false;
        lastInjectedFixReceivedAtMs = 0L;
        injectedCount = 0L;
        lastStatusLogMs = 0L;
        hasNativeRef = false;
        nativeRefLat = 0.0;
        nativeRefLon = 0.0;
        nativeRefAccM = 999f;
        nativeRefTimeMs = 0L;
        nativeRefProvider = "none";
    }
}
