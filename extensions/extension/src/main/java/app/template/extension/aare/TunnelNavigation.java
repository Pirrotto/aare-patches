package app.template.extension.aare;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Keeps the position moving in tunnels. With "Use the car's GPS", AARE gives the phone the car's GPS
 * fix; in a tunnel the car has no fix and the position stops (or the car repeats the last one), so
 * the navigation app stops too. Meanwhile the car still sends its speed, compass and gyroscope:
 * from the last good fix this estimates where the car is (dead reckoning), once a second, until the
 * GPS is back.
 *
 * Heading: the car's compass while it changes, else the last heading turned by the gyroscope's yaw
 * rate. The gyroscope's sign is learned from the GPS while driving, as cars mount it differently.
 */
public final class TunnelNavigation {
    private static final String TAG = "AareTunnel";
    public static final String KEY = PatchSettings.TUNNEL_NAVIGATION;

    /** No new GPS position for this long while moving: the estimate starts. */
    private static final long STALE_MS = 2500;
    // Limits (5 km, 5 minutes of driving) and honest accuracy: TunnelMath. Other apps get this
    // position too, so past the limits the estimate stops and the position stays put.
    private static final float MOVING_MPS = 2f;
    private static final TunnelMath.SpeedHold speedHold = new TunnelMath.SpeedHold();

    /**
     * How much to scale the car's gyroscope (turn) and speed to match its GPS, learned outside
     * tunnels: in the 24.11 test the estimate turned too little in curves and ended up on their
     * outside. Until enough measures, 1 (as sent).
     */
    private static final TunnelMath.GainLearner turnGain = new TunnelMath.GainLearner(0.5, 3, 20, 0.99);
    private static final TunnelMath.GainLearner speedGain = new TunnelMath.GainLearner(0.8, 1.25, 30, 0.995);
    /**
     * The gyroscope's zero offset (rad/s, as the car sends it), learned on GPS straights: after a
     * minute of them, and never more than 0.02 rad/s (about 1 degree a second).
     */
    private static final TunnelMath.BiasLearner gyroBias = new TunnelMath.BiasLearner(0.02, 60, 0.995);
    /** How far off the estimate ends up per metre, measured at the tunnels' exits: its honest accuracy. */
    private static final TunnelMath.ErrorLearner errorRate = new TunnelMath.ErrorLearner();
    /** The same while following a tunnel map: only the distance along it can be off, so it is learned apart. */
    private static final TunnelMath.ErrorLearner mapErrorRate = new TunnelMath.ErrorLearner();
    /** The car's yaw rate at the previous fix, to average it over the interval. */
    private static Float previousYaw;
    /** A fix this precise or better (m) is used to learn the gains. */
    private static final float LEARN_ACCURACY_M = 15f;

    private static WeakReference<Object> feed = new WeakReference<>(null);
    private static Handler worker;

    // A tunnel whose exit fix was too vague to learn from, waiting up to EXIT_WAIT_MS for a precise one.
    // Read and written in onPush only (AARE's location feed thread).
    private static Location pendingEstimate;
    private static long pendingAt;
    private static double pendingTravelledM;
    private static float pendingSpeed;
    private static TunnelMath.ErrorLearner pendingLearner;
    private static double pendingBest = Double.NaN;
    private static long pendingBestDt;
    private static float pendingBestAccuracy;

    // Last real fix.
    private static Location lastFix;
    private static long lastFixAt;
    private static long lastMovedAt;

    // The estimate.
    private static Location estimate;
    private static double travelledM;
    private static long movingMs;
    private static float startAccuracy;
    /** errorRate's value when this estimate started: one estimate keeps one honest rate. */
    private static double errorPerM = TunnelMath.ERROR_PER_M;
    /** mapErrorRate's value when this estimate started. */
    private static double mapPerM = TunnelMath.ERROR_PER_M;
    /** The map's fixed error (m), added once when the estimate takes a map; 0 with the per-100-m error. */
    private static double mapFixedM;
    /** The map's error in two parts (TunnelMath.TwoPartLearner), kept beside mapErrorRate. */
    private static final TunnelMath.TwoPartLearner mapTwoParts = new TunnelMath.TwoPartLearner();
    /** The tunnel of the maps this estimate follows, or null (none, or it stopped: the gyroscope goes on). */
    private static volatile TunnelMatch match;
    /** This estimate's error so far: each stretch's distance times its own rate. */
    private static double errorM;
    /** Which ways this estimate went: its error is learned only for the one it used (see mapLearned). */
    private static boolean usedMap, usedGyro;
    /** Metres of this estimate driven with the gyroscope (after a map's end, or without a map). */
    private static double gyroM;
    private static boolean limitLogged;
    /** "May be off the road" was logged for this estimate. */
    private static boolean wideLogged;
    /**
     * Where the estimate stopped being sent (its honest accuracy passed 45 m), or NaN while it is
     * sent. Past it the estimate goes on unsent, only so the error at the exit is measured over the
     * whole tunnel: what it would take to send it further, honestly.
     */
    private static double unsentAfterM = Double.NaN;
    private static boolean passLogged;
    // Diagnostics: where the heading came from during the current estimate.
    private static int compassSteps, gyroSteps, straightSteps, noSpeedSteps;
    private static double bearing = Double.NaN;
    /**
     * The same estimate's heading turned two other ways, only for the diagnostics at the exit: with
     * the learned gyroscope offset subtracted (25.11: it made the heading 59 degrees off, so it is no
     * longer used) and with readings near zero taken as straight on.
     */
    private static double bearingOffset = Double.NaN;
    private static double bearingDeadband = Double.NaN;
    /** Readings within this of zero count as straight on, in the deadband experiment (rad/s as sent). */
    private static final double DEADBAND = 0.006;
    private static long estimateAt;
    private static final ThreadLocal<Boolean> pushingOurs = new ThreadLocal<>();

    // Gyroscope sign, learned from GPS bearings: sum of yaw-rate × bearing-rate.
    private static double gyroCorrelation;
    /** "Gyroscope direction learned" was logged for the current car. */
    private static boolean gyroLogged;
    private static Location previousFix;

    private TunnelNavigation() {
    }

    // region Hook

    /**
     * Called at the start of PhoneLocationFeed.push(car fix). Returns true to drop the fix: a repeat
     * of the last position while the estimate runs (some cars send it in tunnels).
     */
    public static boolean onPush(Object locationFeed, Location fix) {
        try {
            if (pushingOurs.get() != null) return false; // our estimate, on its way
            if (!PatchSettings.isEnabled(null, KEY)) {
                // Tunnel navigation off: "Listen with the phone locked" still needs the session's start.
                if (locationFeed != micSessionFeed.get() && LocationCheck.micWanted()) {
                    micSessionFeed = new WeakReference<>(locationFeed);
                    LocationCheck.sessionStarted();
                }
                return false;
            }
            noteStartFix(locationFeed, fix);
            // AARE makes a new feed for every car session: the last trip's position no longer holds.
            if (locationFeed != feed.get() && lastFix != null) forgetTrip("new car session");
            feed = new WeakReference<>(locationFeed);
            ensureWorker();
            long now = SystemClock.elapsedRealtime();

            boolean stale = false;
            if (lastFix != null) {
                Float v = carSpeed();
                speedHold.update(v, now);
                double expected = v == null ? 0 : v * (now - lastFixAt) / 1000.0;
                stale = TunnelMath.isStale(fix.distanceTo(lastFix), expected);
            }
            switch (TunnelMath.fixAction(stale, moving(), estimate != null)) {
                case DROP: return true; // the car's stale fix: keep the estimate going
                case PASS:
                    if (!passLogged) PatchLog.add("tunnel", "car repeats its fix while driving");
                    passLogged = true;
                    return false; // no GPS yet, no estimate yet: as without the feature
                default: break;
            }
            passLogged = false;
            noSpeedSteps = 0;

            synchronized (learnedLock) {
                followCar(now);
                learnGyroSign(fix);
            }
            carCompass(); // follows the compass outside tunnels too, to tell when it freezes
            if (estimate != null) {
                // How far the estimated heading had turned from the real one: tells a heading drift
                // (gyroscope offset) from a distance error (speed).
                String headingOff = "";
                if (fix.hasBearing() && fix.getSpeed() > MOVING_MPS && !Double.isNaN(bearing)) {
                    headingOff = ", heading " + Math.round(wrap(bearing - fix.getBearing())) + " deg off";
                    if (!Double.isNaN(bearingOffset) && !Double.isNaN(bearingDeadband)) {
                        headingOff += " (with the gyro offset " + Math.round(wrap(bearingOffset - fix.getBearing()))
                                + ", with a deadband " + Math.round(wrap(bearingDeadband - fix.getBearing())) + ")";
                    }
                }
                float off = fix.distanceTo(estimate);
                double per100 = TunnelMath.errorPer100m(off, travelledM);
                String back = "GPS back after " + (now - lastFixAt) / 1000 + " s, " + (int) travelledM + " m estimated"
                        + (Double.isNaN(unsentAfterM) ? "" : " (not sent after " + (int) unsentAfterM + " m)")
                        + (usedMap ? (usedGyro ? ", tunnel map then gyroscope" : ", along a tunnel map") : "") + headingOff + ", "
                        + (int) off + " m from the estimate"
                        + (Double.isNaN(per100) ? "" : " (" + String.format(java.util.Locale.ROOT, "%.1f", per100) + " m per 100 m)")
                        + "; heading steps compass=" + compassSteps
                        + " gyro=" + gyroSteps + " straight=" + straightSteps;
                Log.i(TAG, back);
                PatchLog.add("tunnel", back);
                // Learned only from a long enough tunnel, a precise fix at the exit, and an estimate
                // that ran to the GPS's return (not frozen at the 5 km / 5 min limit).
                String notLearned = TunnelMath.notLearned(travelledM, limitLogged, fix.hasAccuracy(),
                        fix.hasAccuracy() ? fix.getAccuracy() : Float.NaN, LEARN_ACCURACY_M);
                // Each way's error is learned only from an estimate that used it alone.
                TunnelMath.ErrorLearner learner = !usedMap ? (usedGyro ? errorRate : null)
                        : TunnelMath.mapLearned(travelledM, gyroM) ? mapErrorRate : null;
                finishLate(); // a previous tunnel's window, if a new tunnel came within it
                // Long enough and not stopped at its limit: only the exit fix was too vague.
                boolean vague = notLearned != null && travelledM >= TunnelMath.ErrorLearner.MIN_TUNNEL_M && !limitLogged;
                // A tunnel long enough to learn from that wasn't counted says why, so a slow learning is explained.
                if (notLearned != null && travelledM >= TunnelMath.ErrorLearner.MIN_TUNNEL_M) {
                    PatchLog.add("tunnel", "error not learned from this tunnel: " + notLearned
                            + (vague && learner != null ? "; waiting " + TunnelMath.EXIT_WAIT_MS / 1000
                            + " s for a fix within " + (int) TunnelMath.LATE_ACCURACY_M + " m" : ""));
                }
                if (notLearned == null || (vague && learner != null)) {
                    if (learner == null) {
                        PatchLog.add("tunnel", "estimate used the tunnel map and " + (int) gyroM
                                + " m of gyroscope: too much to learn the map's error from it");
                    } else if (notLearned == null) {
                        learn(learner, per100, travelledM);
                    } else {
                        // The exit fix itself may do (25 m), else one of the next few seconds.
                        Float v = carSpeed();
                        pendingEstimate = new Location(estimate);
                        pendingAt = now;
                        pendingTravelledM = travelledM;
                        pendingSpeed = v != null ? v : fix.hasSpeed() ? fix.getSpeed() : Float.NaN;
                        pendingLearner = learner;
                        pendingBest = Double.NaN;
                        learnLate(fix, now);
                    }
                }
            } else if (pendingEstimate != null) {
                learnLate(fix, now);
            }
            lastFix = new Location(fix);
            lastFixAt = now;
            if (!stale) lastMovedAt = now;
            estimate = null;
            if (fix.hasBearing() && fix.hasSpeed() && fix.getSpeed() > MOVING_MPS) bearing = fix.getBearing();
            return false;
        } catch (Throwable t) {
            Log.w(TAG, "onPush", t);
            return false;
        }
    }

    private static void learn(TunnelMath.ErrorLearner learner, double per100, double travelled) {
        synchronized (learnedLock) {
            if (learner == mapErrorRate && mapTwoParts.add(travelled, per100 / 100 * travelled)) {
                double[] two = mapTwoParts.fit();
                PatchLog.add("tunnel", "tunnel map error in two parts: " + mapTwoParts.samples() + " tunnels"
                        + (two == null ? " (used from " + TunnelMath.TwoPartLearner.MIN_SAMPLES + ")"
                        : "; " + Math.round(two[0]) + " m + " + String.format(java.util.Locale.ROOT, "%.1f", two[1] * 100)
                        + " m per 100 m, up to " + Math.round(TunnelMath.reach(two[0], two[1])) + " m"));
            }
            if (learner.add(per100)) {
                PatchLog.add("tunnel", (learner == mapErrorRate ? "tunnel map error" : "tunnel error") + " measured "
                        + learner.samples() + " times; reported now "
                        + String.format(java.util.Locale.ROOT, "%.1f", learner.rate() * 100) + " m per 100 m"
                        + (learner.ready() ? "" : " (the default until " + TunnelMath.ErrorLearner.MIN_SAMPLES + " tunnels)"));
                saveLearned();
            }
        }
    }

    /**
     * A tunnel whose exit fix was vague: measured from the first fix within LATE_ACCURACY_M in the
     * EXIT_WAIT_MS after the exit (TunnelMath.lateErrorPer100m), pessimistic by construction.
     */
    private static void learnLate(Location fix, long now) {
        long dt = now - pendingAt;
        if (dt > TunnelMath.EXIT_WAIT_MS) {
            finishLate();
            return;
        }
        if (!fix.hasAccuracy() || fix.getAccuracy() > TunnelMath.LATE_ACCURACY_M) return;
        Float v = carSpeed();
        double speedNow = v != null ? v : fix.hasSpeed() ? fix.getSpeed() : Double.NaN;
        double heading = fix.hasBearing() && fix.hasSpeed() && fix.getSpeed() > MOVING_MPS ? fix.getBearing() : Double.NaN;
        float off = pendingEstimate.distanceTo(fix);
        double per100 = TunnelMath.lateErrorPer100m(off, pendingEstimate.bearingTo(fix), dt, pendingSpeed, speedNow,
                heading, fix.getAccuracy(), pendingTravelledM);
        if (Double.isNaN(per100)) return; // speed or heading unknown: wait for another fix
        // Every fix of the window gives an upper bound of the same error: the lowest one is kept.
        if (Double.isNaN(pendingBest) || per100 < pendingBest) {
            pendingBest = per100;
            pendingBestDt = dt;
            pendingBestAccuracy = fix.getAccuracy();
        }
    }

    /** The window after a vague exit is over: its lowest bound is learned, if any. */
    private static void finishLate() {
        if (pendingEstimate == null) return;
        TunnelMath.ErrorLearner learner = pendingLearner;
        double best = pendingBest;
        pendingEstimate = null;
        pendingBest = Double.NaN;
        if (Double.isNaN(best)) {
            PatchLog.add("tunnel", "error not learned from this tunnel: no fix within "
                    + (int) TunnelMath.LATE_ACCURACY_M + " m in the " + TunnelMath.EXIT_WAIT_MS / 1000 + " s after the exit");
            return;
        }
        PatchLog.add("tunnel", "error measured " + String.format(java.util.Locale.ROOT, "%.1f", pendingBestDt / 1000.0)
                + " s after the exit, with a fix of " + Math.round(pendingBestAccuracy) + " m: at most "
                + String.format(java.util.Locale.ROOT, "%.1f", best) + " m per 100 m (the lowest of the "
                + TunnelMath.EXIT_WAIT_MS / 1000 + " s after the exit, with the fix's accuracy and a margin)");
        learn(learner, best, pendingTravelledM);
    }

    // endregion

    // region Estimate

    /**
     * Forgets the last trip's position and estimate: the car disconnected, or a new session began.
     * Otherwise the next session would start an estimate from where the car was before (in the
     * 24.11 test: "GPS back after 1210 s", and 197 m off after the link dropped for 3 s).
     * What was learned about the car stays.
     */
    private static void forgetTrip(String why) {
        if (lastFix == null && estimate == null) return;
        lastFix = null;
        estimate = null;
        pendingEstimate = null;
        match = null;
        previousFix = null;
        previousYaw = null;
        bearing = Double.NaN;
        passLogged = false;
        PatchLog.add("tunnel", why + ": last position dropped");
        TunnelManeuver.forget();
        // Like AARE's certificate update: the tunnel maps are checked once the car is gone, if due.
        Context app = PatchSettings.application();
        if (app != null && !connected()) TunnelMaps.refresh(app);
    }

    private static synchronized void ensureWorker() {
        if (worker != null) return;
        HandlerThread thread = new HandlerThread("aare-tunnel");
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(TunnelNavigation::tick);
    }

    private static void tick() {
        try {
            step();
        } catch (Throwable t) {
            Log.w(TAG, "tick", t);
        }
        worker.postDelayed(TunnelNavigation::tick, 1000);
    }

    private static void step() {
        if (lastFix == null) return;
        // Checked every second, before the stale wait, so even a short drop of the link is seen.
        if (!connected()) {
            forgetTrip("car disconnected");
            return;
        }
        Object f = feed.get();
        if (f == null) return;
        long now = SystemClock.elapsedRealtime();
        long sinceFix = now - Math.max(lastFixAt, lastMovedAt);
        if (sinceFix < STALE_MS) return;
        // The car's speed, a short gap filled with the last one.
        Float speed = speedHold.update(carSpeed(), now);
        if (speed == null || !connected()) {
            noSpeedSteps++;
            if (noSpeedSteps == 3) PatchLog.add("tunnel", "no GPS, but " + (speed == null ? "no fresh speed from the car" : "car not connected") + ": no estimate");
            return;
        }

        if (estimate == null) {
            estimate = new Location(lastFix);
            estimateAt = lastMovedAt;
            travelledM = 0;
            movingMs = 0;
            limitLogged = false;
            wideLogged = false;
            unsentAfterM = Double.NaN;
            synchronized (learnedLock) {
                errorPerM = errorRate.rate();
                mapPerM = mapErrorRate.rate();
                mapFixedM = 0;
                // The two-part error, when it lets the estimate go further (both are honest).
                double[] two = mapTwoParts.fit();
                if (two != null && TunnelMath.reach(two[0], two[1]) > TunnelMath.reach(0, mapPerM)) {
                    mapFixedM = two[0];
                    mapPerM = two[1];
                }
            }
            errorM = 0;
            gyroM = 0;
            usedMap = usedGyro = false;
            startAccuracy = lastFix.hasAccuracy() ? lastFix.getAccuracy() : 10f;
            if (Double.isNaN(bearing) && lastFix.hasBearing()) bearing = lastFix.getBearing();
            bearingOffset = bearing;
            bearingDeadband = bearing;
            Log.i(TAG, "no GPS while moving: estimating from the last fix");
            compassSteps = gyroSteps = straightSteps = noSpeedSteps = 0;
            PatchLog.add("tunnel", "estimate starts; gyro learned=" + (Math.abs(gyroCorrelation) > 2)
                    + " (correlation " + (int) gyroCorrelation + "), compass "
                    + (carCompass() != null ? "live" : "frozen or missing") + ", gyro " + (carYawRate() != null ? "sent" : "missing")
                    + "; turn gain " + String.format(java.util.Locale.ROOT, "%.2f", turnGain.gain()) + " (" + turnGain.samples() + " curves)"
                    + ", speed gain " + String.format(java.util.Locale.ROOT, "%.2f", speedGain.gain())
                    + ", gyro offset " + String.format(java.util.Locale.ROOT, "%.4f", gyroBias.bias())
                    + ", error " + String.format(java.util.Locale.ROOT, "%.1f", errorPerM * 100) + " m per 100 m");
            match = null;
            Context app = PatchSettings.application();
            TunnelMatch.Map maps = app == null || Double.isNaN(bearing) ? null : TunnelMaps.loaded(app);
            if (maps != null) {
                match = maps.match(lastFix.getLatitude(), lastFix.getLongitude(), bearing);
                PatchLog.add("tunnel", match != null
                        ? "follows a tunnel of the maps (error " + (mapFixedM > 0 ? (int) Math.round(mapFixedM) + " m + " : "")
                                + String.format(java.util.Locale.ROOT, "%.1f", mapPerM * 100) + " m per 100 m)"
                        : "no tunnel of the maps here, or not sure which: the gyroscope");
            }
        }
        if (Double.isNaN(bearing)) return;

        double dt = (now - estimateAt) / 1000.0;
        estimateAt = now;
        if (dt <= 0 || dt > 5) return;

        // Heading: compass when the car updates it, else turn by the gyroscope.
        Float compass = carCompass();
        Float yaw = carYawRate();
        if (compass != null) {
            bearing = compass;
            compassSteps++;
        } else if (yaw != null && Math.abs(gyroCorrelation) > 2) {
            double sign = Math.signum(gyroCorrelation);
            bearing = TunnelMath.turn(bearing, yaw * turnGain.gain(), sign, dt);
            if (!Double.isNaN(bearingOffset)) bearingOffset = TunnelMath.turn(bearingOffset, (yaw - gyroBias.bias()) * turnGain.gain(), sign, dt);
            if (!Double.isNaN(bearingDeadband)) bearingDeadband = TunnelMath.turn(bearingDeadband, TunnelMath.deadband(yaw, DEADBAND) * turnGain.gain(), sign, dt);
            gyroSteps++;
        } else {
            straightSteps++; // no heading source: straight on
        }

        double speedNow = speed * speedGain.gain();
        double distance = speedNow * dt;
        long moved = speed > MOVING_MPS ? (long) (dt * 1000) : 0;
        if (!TunnelMath.withinLimits(travelledM + distance, movingMs + moved)) {
            if (!limitLogged) {
                String stop = "estimate stopped at the limit after " + (int) travelledM + " m, " + movingMs / 1000 + " s of driving";
                Log.i(TAG, stop);
                PatchLog.add("tunnel", stop);
            }
            limitLogged = true;
            return;
        }
        travelledM += distance;
        movingMs += moved;
        Location next;
        if (match != null) {
            // Along the tunnel's shape: its heading is the map's, only the distance can be off.
            TunnelBranch.Side side = TunnelManeuver.here();
            int branchesBefore = match.branches();
            TunnelMatch.Stop stop = match.advance(distance, side);
            if (match.branches() > branchesBefore) {
                PatchLog.add("tunnel", "a junction on the map after " + (int) travelledM + " m: took the branch "
                        + (side == TunnelBranch.Side.STRAIGHT ? "straight on (no maneuver here)" : "on the maneuver's side (" + side + ")"));
            }
            double[] p = match.position();
            next = new Location(estimate);
            next.setLatitude(p[0]);
            next.setLongitude(p[1]);
            bearing = match.bearing(); // the gyroscope goes on from here if the map stops
            if (!usedMap) errorM += mapFixedM; // the fixed part, once
            usedMap = true;
            if (stop == null) {
                errorM += mapPerM * distance;
            } else {
                double past = Math.min(match.overshoot(), distance);
                errorM += mapPerM * (distance - past) + errorPerM * past;
                if (past > 0) usedGyro = true;
                gyroM += past;
                next = destination(next, bearing, past);
                PatchLog.add("tunnel", (stop == TunnelMatch.Stop.END ? "the tunnel's end on the map" : "a junction on the map")
                        + " after " + (int) travelledM + " m: on with the gyroscope");
                match = null;
            }
        } else {
            next = destination(estimate, bearing, distance);
            errorM += errorPerM * distance;
            usedGyro = true;
            gyroM += distance;
        }
        next.setSpeed((float) speedNow);
        next.setBearing((float) bearing);
        float accuracy = TunnelMath.withError(startAccuracy, errorM);
        if (!wideLogged && accuracy > TunnelMath.ROUTE_SNAP_M) {
            wideLogged = true;
            PatchLog.add("tunnel", "estimate may now be more than " + (int) TunnelMath.ROUTE_SNAP_M
                    + " m off the road after " + (int) travelledM + " m (apps snap to their route only within that)");
        }
        if (!TunnelMath.accurateEnough(accuracy)) {
            // Honest past here would be over 45 m: no longer sent, rather than a position likely off
            // the road. It goes on unsent (below) only to measure the error at the exit.
            if (Double.isNaN(unsentAfterM)) {
                unsentAfterM = travelledM - distance;
                PatchLog.add("tunnel", "estimate stopped after " + (int) unsentAfterM + " m: its accuracy would be over "
                        + (int) TunnelMath.STOP_ACCURACY_M + " m (apps ignore worse than 50 m); measured on, unsent");
            }
        }
        next.setAccuracy(accuracy);
        next.setTime(System.currentTimeMillis());
        next.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        estimate = next;
        if (!Double.isNaN(unsentAfterM)) return; // measured only: neither the car nor the apps get it

        pushingOurs.set(Boolean.TRUE);
        try {
            Method push = f.getClass().getMethod("push", Location.class);
            push.invoke(f, next);
        } catch (Throwable t) {
            Log.w(TAG, "push", t);
        } finally {
            pushingOurs.remove();
        }
    }

    /**
     * Learns from the GPS while driving which way the gyroscope turns, then how much (turnGain),
     * and how the car's speed compares with the GPS one (speedGain).
     */
    private static void learnGyroSign(Location fix) {
        Location prev = previousFix;
        previousFix = new Location(fix);
        Float yaw = carYawRate();
        Float yawBefore = previousYaw;
        previousYaw = yaw;
        boolean precise = fix.hasAccuracy() && fix.getAccuracy() <= LEARN_ACCURACY_M;
        learnSpeedGain(fix, precise);
        if (prev == null || !fix.hasBearing() || !prev.hasBearing() || fix.getSpeed() < 5) return;
        double dt = (fix.getElapsedRealtimeNanos() - prev.getElapsedRealtimeNanos()) / 1e9;
        if (dt <= 0.2 || dt > 3) return;
        double rate = Math.toRadians(wrap(fix.getBearing() - prev.getBearing())) / dt; // clockwise, rad/s
        // Straight on by the GPS: what the gyroscope says now is its offset.
        if (yaw != null && yawBefore != null && precise && fix.getSpeed() >= 8 && Math.abs(rate) < 0.01) {
            boolean ready = gyroBias.ready();
            gyroBias.add((yawBefore + yaw) / 2.0);
            if (!ready && gyroBias.ready()) {
                PatchLog.add("tunnel", "gyroscope offset learned: " + String.format(java.util.Locale.ROOT, "%.4f", gyroBias.bias()) + " rad/s");
                saveLearned();
            }
        }
        if (yaw == null || Math.abs(rate) < 0.03) return;
        boolean before = Math.abs(gyroCorrelation) > 2;
        gyroCorrelation = Math.max(-50, Math.min(50, gyroCorrelation + Math.signum(rate * yaw)));
        // Logged once per car: near the threshold the correlation can cross it back and forth.
        if (!before && Math.abs(gyroCorrelation) > 2 && !gyroLogged) {
            gyroLogged = true;
            PatchLog.add("tunnel", "gyroscope direction learned (" + (gyroCorrelation > 0 ? "as sent" : "reversed") + ")");
            saveLearned();
        }
        // How much it turns, once the direction is known: the GPS turn over the interval against
        // the gyroscope's mean over it.
        if (Math.abs(gyroCorrelation) > 2 && precise && yawBefore != null) {
            boolean ready = turnGain.ready();
            turnGain.add(rate, ((yawBefore + yaw) / 2.0 - gyroBias.bias()) * Math.signum(gyroCorrelation));
            if (!ready && turnGain.ready()) {
                PatchLog.add("tunnel", "turn gain learned: " + String.format(java.util.Locale.ROOT, "%.2f", turnGain.gain()));
                saveLearned();
            }
        }
    }

    /** The car's speed against the GPS one, while driving with a precise fix. */
    private static void learnSpeedGain(Location fix, boolean precise) {
        Float v = carSpeed();
        if (!precise || v == null || v < 5 || !fix.hasSpeed() || fix.getSpeed() < 5) return;
        boolean ready = speedGain.ready();
        speedGain.add(fix.getSpeed(), v);
        if (!ready && speedGain.ready()) saveLearned();
    }

    private static Location destination(Location from, double bearingDeg, double meters) {
        double[] to = TunnelMath.destination(from.getLatitude(), from.getLongitude(), bearingDeg, meters);
        Location out = new Location(from);
        out.setLatitude(to[0]);
        out.setLongitude(to[1]);
        return out;
    }

    private static double wrap(double deg) {
        return TunnelMath.wrap(deg);
    }

    // endregion

    // region Car GPS at the start of a session (diagnostics only)

    /** After the first fix, the summary is logged at these times (ms), then no more. */
    private static final long[] START_SUMMARY_MS = {30_000L, 120_000L};
    private static final TunnelMath.FixStats startStats = new TunnelMath.FixStats();
    private static WeakReference<Object> statsFeed = new WeakReference<>(null);
    /** The car session whose start was given to the location check while tunnel navigation is off. */
    private static WeakReference<Object> micSessionFeed = new WeakReference<>(null);
    private static int startSummaries;

    /**
     * Notes how the car's fixes arrive in the first two minutes of a session: when the map stays
     * black or off-centre at the start, this tells whether the car sent too few or too coarse fixes.
     */
    private static void noteStartFix(Object locationFeed, Location fix) {
        long now = SystemClock.elapsedRealtime();
        if (locationFeed != statsFeed.get()) {
            statsFeed = new WeakReference<>(locationFeed);
            startStats.reset();
            startSummaries = 0;
        }
        if (startSummaries >= START_SUMMARY_MS.length) return;
        startStats.add(now, fix.hasAccuracy() ? fix.getAccuracy() : Float.NaN);
        if (startStats.fixes() == 1) {
            LocationCheck.sessionStarted();
            PatchLog.add("tunnel", "car GPS, first fix of the session: " + (fix.hasAccuracy() ? Math.round(fix.getAccuracy()) + " m" : "no accuracy")
                    + (fix.hasSpeed() ? ", speed" : ", no speed") + (fix.hasBearing() ? ", bearing" : ", no bearing"));
        } else if (startStats.sinceFirst(now) >= START_SUMMARY_MS[startSummaries]) {
            PatchLog.add("tunnel", "car GPS, first " + START_SUMMARY_MS[startSummaries] / 1000 + " s: " + startStats.summary());
            startSummaries++;
        }
    }

    // endregion

    // region Learned values, kept per car

    /** AARE's private storage, excluded from backup (AARE sets allowBackup=false). */
    private static final String LEARNED_PREFS = "aare_patches_tunnel";
    private static final String CAR_PREFIX = "car_";
    /**
     * The map's two-part error per car, in its own key: older builds keep reading CAR_PREFIX as
     * they did, and going back to one loses nothing else.
     */
    private static final String TWO_PARTS_PREFIX = "map2_";
    /** Cars kept: past it, the one saved longest ago is dropped. */
    private static final int MAX_CARS = 5;
    /** While driving, what was learned is saved this often: the car can disconnect at any time. */
    private static final long SAVE_EVERY_MS = 5 * 60_000L;

    /** Guards the learned values: learnt on the feed's thread, deleted from the Settings screen. */
    private static final Object learnedLock = new Object();
    /** The car whose learned values are in use (see carKey), or null. */
    private static String learnedCar;
    private static long learnedSavedAt;

    /** Uses the connected car's learned values, loading them when the car changes, and saves now and then. */
    private static void followCar(long now) {
        String car = carKey();
        if (car == null) return;
        if (!car.equals(learnedCar)) {
            if (learnedCar != null) saveLearned();
            loadLearned(car);
            learnedSavedAt = now;
        } else if (now - learnedSavedAt >= SAVE_EVERY_MS) {
            saveLearned();
            learnedSavedAt = now;
        }
    }

    private static SharedPreferences learnedPrefs() {
        Context app = PatchSettings.application();
        return app == null ? null : app.getSharedPreferences(LEARNED_PREFS, Context.MODE_PRIVATE);
    }

    private static void loadLearned(String car) {
        learnedCar = car;
        gyroLogged = false;
        SharedPreferences prefs = learnedPrefs();
        double corr = TunnelMath.Learned.decode(prefs == null ? null : prefs.getString(CAR_PREFIX + car, null), turnGain, speedGain, gyroBias, errorRate, mapErrorRate);
        mapTwoParts.restore(prefs == null ? null : prefs.getString(TWO_PARTS_PREFIX + car, null));
        if (Double.isNaN(corr)) {
            gyroCorrelation = 0;
            PatchLog.add("tunnel", "nothing learned yet for this car: learning from the GPS");
            return;
        }
        gyroCorrelation = corr;
        PatchLog.add("tunnel", "learned values for this car restored: gyroscope " + (Math.abs(corr) > 2 ? "known" : "not known yet")
                + ", turn gain " + String.format(java.util.Locale.ROOT, "%.2f", turnGain.gain()) + " (" + turnGain.samples() + " curves)"
                + ", speed gain " + String.format(java.util.Locale.ROOT, "%.2f", speedGain.gain())
                + ", gyro offset " + String.format(java.util.Locale.ROOT, "%.4f", gyroBias.bias())
                + ", tunnel error " + String.format(java.util.Locale.ROOT, "%.1f", errorRate.rate() * 100) + " m per 100 m ("
                + errorRate.samples() + " tunnels), tunnel map error " + String.format(java.util.Locale.ROOT, "%.1f", mapErrorRate.rate() * 100)
                + " m per 100 m (" + mapErrorRate.samples() + " tunnels; in two parts " + mapTwoParts.samples() + ")");
    }

    /** Saves what was learned for the current car, if anything (call with learnedLock held). */
    private static void saveLearned() {
        if (learnedCar == null || (turnGain.samples() == 0 && speedGain.samples() == 0 && gyroBias.samples() == 0 && errorRate.samples() == 0 && mapErrorRate.samples() == 0
                && mapTwoParts.samples() == 0 && gyroCorrelation == 0)) return;
        SharedPreferences prefs = learnedPrefs();
        if (prefs == null) return;
        try {
            SharedPreferences.Editor edit = prefs.edit();
            edit.putString(CAR_PREFIX + learnedCar,
                    TunnelMath.Learned.encode(System.currentTimeMillis(), gyroCorrelation, turnGain, speedGain, gyroBias, errorRate, mapErrorRate));
            edit.putString(TWO_PARTS_PREFIX + learnedCar, mapTwoParts.save());
            // Keep at most MAX_CARS: drop the ones saved longest ago, never the current one.
            java.util.List<java.util.Map.Entry<String, ?>> others = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                if (e.getKey().startsWith(CAR_PREFIX) && !e.getKey().equals(CAR_PREFIX + learnedCar)) others.add(e);
            }
            java.util.Collections.sort(others, (a, b) -> Long.compare(
                    TunnelMath.Learned.savedAt(String.valueOf(a.getValue())), TunnelMath.Learned.savedAt(String.valueOf(b.getValue()))));
            for (int i = 0; i < others.size() - (MAX_CARS - 1); i++) {
                String key = others.get(i).getKey();
                edit.remove(key);
                edit.remove(TWO_PARTS_PREFIX + key.substring(CAR_PREFIX.length()));
            }
            edit.apply();
        } catch (Throwable t) {
            Log.w(TAG, "saveLearned", t);
        }
    }

    /** Deletes what was learned, for every car (tunnel navigation switched off). */
    static void forgetLearned(Context context) {
        synchronized (learnedLock) {
            turnGain.reset();
            speedGain.reset();
            gyroBias.reset();
            errorRate.reset();
            mapErrorRate.reset();
            mapTwoParts.reset();
            gyroCorrelation = 0;
            gyroLogged = false;
            learnedCar = null;
            try {
                context.getApplicationContext().getSharedPreferences(LEARNED_PREFS, Context.MODE_PRIVATE).edit().clear().apply();
                PatchLog.add("tunnel", "switched off: learned values deleted");
            } catch (Throwable t) {
                Log.w(TAG, "forgetLearned", t);
            }
        }
    }

    /**
     * The connected car, as a short hash of the make, model and year it reports: the same for every
     * car of that model, nothing about the phone or its owner. Null if not connected or not reported.
     */
    private static String carKey() {
        try {
            Object s = state();
            if (s == null || !(boolean) s.getClass().getMethod("getConnected").invoke(s)) return null;
            Object id = s.getClass().getMethod("getIdentity").invoke(s);
            if (id == null) return null;
            String make = String.valueOf(id.getClass().getMethod("getMake").invoke(id)).trim();
            String model = String.valueOf(id.getClass().getMethod("getModel").invoke(id)).trim();
            Object year = id.getClass().getMethod("getYear").invoke(id);
            return TunnelMath.Learned.carKey(make, model, year == null ? "" : year.toString());
        } catch (Throwable t) {
            return null;
        }
    }

    // endregion

    // region Car data (AARE's CarData)

    private static Object state() {
        try {
            Class<?> carData = Class.forName("net.prototux.aare.car.CarData", false, TunnelNavigation.class.getClassLoader());
            Object instance = carData.getField("INSTANCE").get(null);
            Object flow = carData.getMethod("getState").invoke(instance);
            return flow.getClass().getMethod("getValue").invoke(flow);
        } catch (Throwable t) {
            return null;
        }
    }

    /** A sensor value of [state] no older than two seconds, or null. */
    private static Object fresh(String getter) {
        try {
            Object s = state();
            if (s == null) return null;
            Object timed = s.getClass().getMethod(getter).invoke(s);
            if (timed == null) return null;
            long at = (long) timed.getClass().getMethod("getAtMillis").invoke(timed);
            if (System.currentTimeMillis() - at > 2000) return null;
            return timed.getClass().getMethod("getValue").invoke(timed);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Whether a car is connected now (AARE's CarData). Also used by the voice reply. */
    static boolean connected() {
        try {
            Object s = state();
            return s != null && (boolean) s.getClass().getMethod("getConnected").invoke(s);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean moving() {
        Float v = carSpeed();
        return v != null && v > MOVING_MPS;
    }

    /** m/s: the car's speed, else the mean of its wheel speeds. */
    private static Float carSpeed() {
        try {
            Object speed = fresh("getSpeed");
            if (speed != null) return Math.abs((float) speed.getClass().getMethod("getMetersPerSecond").invoke(speed));
            Object dr = fresh("getDeadReckoning");
            if (dr != null) {
                List<?> wheels = (List<?>) dr.getClass().getMethod("getWheelSpeedsMps").invoke(dr);
                if (wheels != null && !wheels.isEmpty()) {
                    double sum = 0;
                    for (Object w : wheels) sum += ((Number) w).doubleValue();
                    return (float) Math.abs(sum / wheels.size());
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final TunnelMath.CompassWatch compassWatch = new TunnelMath.CompassWatch();

    /**
     * The car's compass, only while it moves. Many cars derive it from their GPS: in a tunnel it
     * freezes on the last heading, and following it the estimate went straight on in curves, off the
     * outside of the road.
     */
    private static Float carCompass() {
        try {
            Object c = fresh("getCompass");
            if (c == null) return null;
            float b = (float) c.getClass().getMethod("getBearingDeg").invoke(c);
            return compassWatch.update(b, SystemClock.elapsedRealtime());
        } catch (Throwable t) {
            return null;
        }
    }

    /** rad/s around the vertical axis, as the car sends it (sign learned separately). */
    private static Float carYawRate() {
        try {
            Object g = fresh("getGyroscope");
            if (g == null) return null;
            return (Float) g.getClass().getMethod("getZ").invoke(g);
        } catch (Throwable t) {
            return null;
        }
    }

    // endregion
}
