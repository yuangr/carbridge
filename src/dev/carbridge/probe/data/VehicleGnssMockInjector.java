// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.data;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.location.provider.ProviderProperties;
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

    private boolean providerRegistered = false;
    private boolean grantAttempted = false;
    private boolean permissionDeniedLogged = false;
    private long injectedCount = 0L;
    private long lastStatusLogMs = 0L;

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
        long nowMs = System.currentTimeMillis();
        Iap2VehicleLocationHelper.FusedLocationFix fix = fuser.fuse(snap, nowMs);
        if (fix == null) {
            return;
        }
        LocationManager lm = (LocationManager) appContext.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            return;
        }
        if (!providerRegistered) {
            if (!ensureTestProvider(lm, log)) {
                return;
            }
        }
        try {
            Location loc = new Location(LocationManager.GPS_PROVIDER);
            loc.setLatitude(fix.latitudeDeg);
            loc.setLongitude(fix.longitudeDeg);
            loc.setAccuracy(fix.accuracyM);
            loc.setTime(nowMs);
            loc.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
            if (fix.hasAltitude) {
                loc.setAltitude(fix.altitudeM);
            }
            if (fix.hasSpeed) {
                loc.setSpeed(fix.speedMps);
            }
            if (fix.hasBearing) {
                loc.setBearing(fix.bearingDeg);
            }
            lm.setTestProviderLocation(LocationManager.GPS_PROVIDER, loc);
            injectedCount++;
            if (injectedCount == 1L || (nowMs - lastStatusLogMs) >= 30_000L) {
                lastStatusLogMs = nowMs;
                if (log != null) {
                    log.event("VEHICLE_GNSS_INJECT_STATE", String.format(Locale.ROOT,
                        "state=active count=%d q=%d acc=%.1fm wheel_spd=%s speed_kmh=%s gear=%c",
                        injectedCount, fix.fixQuality, fix.accuracyM, fix.speedFromWheel,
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
        permissionDeniedLogged = false;
        injectedCount = 0L;
        lastStatusLogMs = 0L;
    }
}
