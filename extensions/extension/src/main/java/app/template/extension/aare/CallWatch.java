package app.template.extension.aare;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.Executor;

/**
 * Calls in the diagnostics: while a car is connected, one line when a call starts, where its sound
 * goes (the car's Bluetooth, the phone's earpiece or speaker), when that moves, and when it ends.
 * Technical state only: never a number, a name or the app. A call the driver can't hear shows here
 * as sound that went to the phone instead of the car.
 *
 * Android tells any app the audio mode and the call's device, with no permission (Android 12+).
 * Started and stopped with the car session by RecordingPause.
 */
public final class CallWatch {
    private static final String TAG = "AarePatches";

    private static AudioManager audio;
    private static AudioManager.OnModeChangedListener modeListener;
    private static AudioManager.OnCommunicationDeviceChangedListener deviceListener;
    private static int mode = AudioManager.MODE_NORMAL;
    private static long startedAt;
    private static Handler main;

    private CallWatch() {
    }

    /** Pure: a call (or its ringing) is going on in [mode]. */
    static boolean inCall(int mode) {
        return mode != AudioManager.MODE_NORMAL && mode != AudioManager.MODE_INVALID && mode != AudioManager.MODE_CURRENT;
    }

    /** Pure: the voice reply asks "Do you want to reply?" only when [askOn] and no call is going on. */
    static boolean asksByVoice(boolean askOn, boolean inCall) {
        return askOn && !inCall;
    }

    /** Pure: the log's words for an audio [mode]. */
    static String modeName(int mode) {
        switch (mode) {
            case AudioManager.MODE_RINGTONE: return "ringing";
            case AudioManager.MODE_IN_CALL: return "phone call";
            case AudioManager.MODE_IN_COMMUNICATION: return "app call";
            case 4: return "call screening"; // MODE_CALL_SCREENING (Android 11)
            case 5: return "call redirected"; // MODE_CALL_REDIRECT (Android 13)
            case 6: return "app call redirected"; // MODE_COMMUNICATION_REDIRECT (Android 13)
            default: return "mode " + mode;
        }
    }

    /** Pure: the log's words for where a call's sound goes (AudioDeviceInfo type). */
    static String deviceName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "the car's Bluetooth (hands-free)";
            case 26: return "a Bluetooth LE device"; // TYPE_BLE_HEADSET (Android 12)
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "the phone's earpiece";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "the phone's speaker";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "a wired headset";
            default: return "device type " + type;
        }
    }

    /** Whether a call (or its ringing) is going on now; false when it can't be told. */
    public static boolean inCallNow() {
        try {
            Context app = PatchSettings.application();
            AudioManager a = app == null ? null : app.getSystemService(AudioManager.class);
            return a != null && inCall(a.getMode());
        } catch (Throwable t) {
            Log.w(TAG, "inCallNow", t);
            return false;
        }
    }

    /** On the main thread, with the car session. */
    static void start(Context app) {
        stop();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || app == null) return;
        try {
            audio = app.getSystemService(AudioManager.class);
            if (audio == null) return;
            if (main == null) main = new Handler(Looper.getMainLooper());
            Executor onMain = main::post;
            modeListener = CallWatch::modeChanged;
            deviceListener = CallWatch::deviceChanged;
            audio.addOnModeChangedListener(onMain, modeListener);
            audio.addOnCommunicationDeviceChangedListener(onMain, deviceListener);
            mode = AudioManager.MODE_NORMAL;
            // A call already going on when the car connects.
            modeChanged(audio.getMode());
        } catch (Throwable t) {
            Log.w(TAG, "CallWatch.start", t);
            PatchLog.add("call", "can't watch calls: " + t.getClass().getSimpleName());
            stop();
        }
    }

    static void stop() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || audio == null) return;
        try {
            if (modeListener != null) audio.removeOnModeChangedListener(modeListener);
            if (deviceListener != null) audio.removeOnCommunicationDeviceChangedListener(deviceListener);
        } catch (Throwable t) {
            Log.w(TAG, "CallWatch.stop", t);
        }
        if (inCall(mode)) PatchLog.add("call", "car disconnected during a call");
        modeListener = null;
        deviceListener = null;
        audio = null;
        mode = AudioManager.MODE_NORMAL;
    }

    private static void modeChanged(int now) { // Android 12+: registered only there
        try {
            int before = mode;
            mode = now;
            if (now == before) return;
            if (inCall(now)) {
                if (!inCall(before)) startedAt = SystemClock.elapsedRealtime();
                PatchLog.add("call", (inCall(before) ? "now " : "started: ") + modeName(now) + ", sound to " + where());
            } else if (inCall(before)) {
                PatchLog.add("call", "ended after " + (SystemClock.elapsedRealtime() - startedAt) / 1000 + " s");
            }
        } catch (Throwable t) {
            Log.w(TAG, "modeChanged", t);
        }
    }

    private static void deviceChanged(AudioDeviceInfo device) { // Android 12+: registered only there
        try {
            if (!inCall(mode)) return;
            PatchLog.add("call", "sound moved to " + (device == null ? "nothing" : deviceName(device.getType())));
        } catch (Throwable t) {
            Log.w(TAG, "deviceChanged", t);
        }
    }

    private static String where() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "unknown";
        AudioDeviceInfo d = audio == null ? null : audio.getCommunicationDevice();
        return d == null ? "nothing yet" : deviceName(d.getType());
    }
}
