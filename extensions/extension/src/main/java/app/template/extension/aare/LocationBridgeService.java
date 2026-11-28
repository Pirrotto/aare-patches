package app.template.extension.aare;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * The bridge for "Location for navigation at the start" (test), and for the voice reply's "Listen
 * with the phone locked": the microphone is a while-in-use capability like the location, given the
 * same way (type microphone), so the speech recognition AARE asks for hears with the phone locked.
 * The microphone itself opens only when AARE listens. AARE's projection service starts
 * from the background when the car connects, and Android doesn't give such a foreground service
 * the "location while in use" capability, so AARE has none to pass to the navigation app it shows
 * (black map until AARE is opened on the phone). Android gives it to a foreground service started
 * by an app holding START_ACTIVITIES_FROM_BACKGROUND, as Android Auto does: the Shizuku helper
 * (shell) starts this service, of type location, inside AARE's process, and the capability is the
 * process's, so the car app gets it too.
 *
 * Exported only to holders of INTERACT_ACROSS_USERS_FULL (the system and the shell; no ordinary
 * app), like AARE's own Shizuku provider. It reads nothing and returns nothing; started without a
 * car connected it stops at once, and it stops when the car disconnects.
 */
public class LocationBridgeService extends Service {
    private static final String TAG = "AareLocationBridge";
    private static final String CHANNEL = "aare_patches_location";
    private static final int NOTIFICATION_ID = 0x4c4f43;
    private static final long CHECK_MS = 10_000L;

    private final Handler main = new Handler(Looper.getMainLooper());
    /** The foreground types of this start (ProcessCaps.bridgeTypes); 0: nothing asked, it stops. */
    private int types;
    private boolean micRefused;
    private final Runnable check = new Runnable() {
        @Override
        public void run() {
            if (!TunnelNavigation.connected()) {
                PatchLog.add("location", "bridge: car disconnected, stopped");
                stopSelf();
                return;
            }
            main.postDelayed(this, CHECK_MS);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // A start for a foreground service must reach startForeground, even when it stops at once.
        boolean location = PatchSettings.isEnabled(this, PatchSettings.LOCATION_FIX);
        boolean microphone = LocationCheck.micWanted();
        types = ProcessCaps.bridgeTypes(location, microphone);
        micRefused = false;
        try {
            try {
                goForeground(types);
            } catch (SecurityException | IllegalArgumentException e) {
                // Android may refuse the microphone (no RECORD_AUDIO, or not allowed from here):
                // the bridge then gives only the location, as before "Listen with the phone locked".
                if ((types & ProcessCaps.TYPE_MICROPHONE) == 0) throw e;
                Log.w(TAG, "startForeground with the microphone", e);
                micRefused = true;
                types = ProcessCaps.bridgeTypes(location, false);
                goForeground(types);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground", t);
            PatchLog.add("location", "bridge: could not start (" + t.getClass().getSimpleName() + ")");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (types == 0 || !TunnelNavigation.connected()) {
            PatchLog.add("location", "bridge: started without a car connected or switched off, stopped");
            stopSelf();
            return START_NOT_STICKY;
        }
        main.removeCallbacks(check);
        main.postDelayed(check, CHECK_MS);
        PatchLog.add("location", "bridge: running while the car is connected"
                + ((types & ProcessCaps.TYPE_MICROPHONE) != 0 ? ", with the microphone" : "")
                + (micRefused ? ", the microphone refused by Android" : ""));
        return START_NOT_STICKY;
    }

    private void goForeground(int asked) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            if (nm != null) {
                nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                        PatchSettings.phrase("Location for navigation", "Posizione per la navigazione"),
                        NotificationManager.IMPORTANCE_MIN));
            }
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        boolean mic = (asked & ProcessCaps.TYPE_MICROPHONE) != 0;
        Notification n = b.setSmallIcon(getApplicationInfo().icon)
                .setContentTitle(PatchSettings.phrase("Location for navigation", "Posizione per la navigazione"))
                .setContentText(mic
                        ? PatchSettings.phrase("While the car is connected AARE has the location and, for your spoken replies, the microphone",
                        "Mentre l'auto è collegata AARE ha la posizione e, per le risposte a voce, il microfono")
                        : PatchSettings.phrase("AARE passes the location to the navigation app while the car is connected",
                        "AARE passa la posizione all'app di navigazione mentre l'auto è collegata"))
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            // Nothing asked (it stops at once): the location type, as before, to satisfy the start.
            int type = asked != 0 ? asked : ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            // The microphone type exists from Android 11; below, the location alone.
            if (Build.VERSION.SDK_INT < 30) type &= ~ProcessCaps.TYPE_MICROPHONE;
            if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            startForeground(NOTIFICATION_ID, n, type);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(check);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
