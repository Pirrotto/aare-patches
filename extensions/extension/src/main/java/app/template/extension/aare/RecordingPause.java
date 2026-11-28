package app.template.extension.aare;

import android.content.Context;
import android.media.AudioManager;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * "While an app records" (Car radio pause): while a car is connected and a phone app records (a
 * WhatsApp voice message, a recorder, dictation, an assistant listening), the car's own radio pauses,
 * as Android Auto does, through {@link CarRadioFocus}. Android tells every app about recordings, with
 * their source but without the app's name, so this needs no permission and keeps nothing.
 *
 * Calls (VOICE_COMMUNICATION) are left to the car, and recordings Android silences (an app in the
 * background) don't count. The end waits [END_HOLD_MS], so a recognizer that restarts doesn't make
 * the radio come and go, and the radio always comes back after [MAX_MS].
 *
 * "Also the phone's music": the car only lowers the phone's music for a recording, so it is paused
 * through AARE's own media controls (CarSession's MediaHub, as AARE does when the car takes the
 * sound) and started again afterwards, only if it was playing and this paused it.
 *
 * Hooks: CarSession.onRunning (a car connected) and CarSession.onClosed (it went).
 */
// Public: called from AARE's CarSession (another package). Android 8+, as the other voice features
// (onSession returns below it), for AudioManager's recording callback and the focus requests.
@android.annotation.TargetApi(Build.VERSION_CODES.O)
public final class RecordingPause {
    private static final String TAG = "AarePatchesRecPause";
    static final long END_HOLD_MS = 1_500;
    static final long MAX_MS = 10 * 60_000L;
    /** The music comes back after the radio, so AARE's own resume (if the car paused it) goes first. */
    static final long MUSIC_RESUME_MS = 1_000;

    private static Handler main;
    private static WeakReference<Object> session = new WeakReference<>(null);
    private static AudioManager audio;
    private static AudioManager.AudioRecordingCallback callback;
    private static boolean paused;
    private static boolean musicPaused;
    private static final Runnable musicResume = RecordingPause::resumeMusic;
    private static final Runnable end = RecordingPause::endNow;
    private static final Runnable cap = () -> {
        if (paused || musicPaused) PatchLog.add("radio", "recording longer than " + MAX_MS / 60_000 + " min: car's sound given back");
        endNow();
    };

    private RecordingPause() {
    }

    /** Pure: whether a recording from [source] makes the radio pause. */
    static boolean counts(int source, boolean silenced) {
        if (silenced) return false;
        return source == MediaRecorder.AudioSource.DEFAULT
                || source == MediaRecorder.AudioSource.MIC
                || source == MediaRecorder.AudioSource.CAMCORDER
                || source == MediaRecorder.AudioSource.VOICE_RECOGNITION
                || source == MediaRecorder.AudioSource.UNPROCESSED;
    }

    /** Pure: whether the phone's music starts again after a recording. */
    static boolean resumesMusic(boolean pausedByUs, Boolean playingNow) {
        // Unknown (AARE's controls not found) or already playing again (the user, or AARE after the
        // car gave the sound back): left as it is, so a toggle never pauses it by mistake.
        return pausedByUs && Boolean.FALSE.equals(playingNow);
    }

    private static synchronized Handler main() {
        if (main == null) main = new Handler(Looper.getMainLooper());
        return main;
    }

    /** At the start of CarSession.onRunning: a car is connected. Any thread; never throws. */
    public static void onSession(Object carSession) {
        try {
            if (carSession == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
            main().post(() -> start(carSession));
        } catch (Throwable t) {
            Log.w(TAG, "onSession", t);
        }
    }

    /** At the start of CarSession.onClosed: the car went. Any thread; never throws. */
    public static void onClosed(Object carSession) {
        try {
            main().post(() -> {
                if (session.get() != carSession) return;
                stop();
            });
        } catch (Throwable t) {
            Log.w(TAG, "onClosed", t);
        }
    }

    private static void start(Object carSession) {
        try {
            stop();
            Context app = PatchSettings.application();
            if (app == null) return;
            audio = app.getSystemService(AudioManager.class);
            if (audio == null) return;
            session = new WeakReference<>(carSession);
            callback = new AudioManager.AudioRecordingCallback() {
                @Override
                public void onRecordingConfigChanged(List<AudioRecordingConfiguration> configs) {
                    changed(configs);
                }
            };
            // Registered for the whole connection: the switch is read at each change, so turning it on
            // or off works at once.
            audio.registerAudioRecordingCallback(callback, main());
            changed(audio.getActiveRecordingConfigurations());
        } catch (Throwable t) {
            Log.w(TAG, "start", t);
            PatchLog.add("radio", "can't watch recordings: " + t.getClass().getSimpleName());
        }
    }

    private static void stop() {
        main().removeCallbacks(end);
        main().removeCallbacks(cap);
        main().removeCallbacks(musicResume);
        if (audio != null && callback != null) {
            try {
                audio.unregisterAudioRecordingCallback(callback);
            } catch (Throwable t) {
                Log.w(TAG, "unregister", t);
            }
        }
        callback = null;
        audio = null;
        session = new WeakReference<>(null);
        if (paused || musicPaused) PatchLog.add("radio", "car disconnected during a recording");
        paused = false;
        // The car went: the music stays paused, as when AARE loses the car while it plays.
        musicPaused = false;
        CarRadioFocus.sessionClosed();
    }

    private static void changed(List<AudioRecordingConfiguration> configs) {
        try {
            boolean any = false;
            if (configs != null) {
                for (AudioRecordingConfiguration c : configs) {
                    boolean silenced = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && c.isClientSilenced();
                    if (counts(c.getClientAudioSource(), silenced)) any = true;
                }
            }
            if (any) {
                main().removeCallbacks(end);
                if (paused) return;
                if (!PatchSettings.isEnabled(null, PatchSettings.RADIO_PAUSE)
                        || !PatchSettings.isEnabled(null, PatchSettings.RADIO_PAUSE_RECORDING)) return;
                // A new recording while the music waits to start again: it stays paused for this one.
                main().removeCallbacks(musicResume);
                Object focus = guidanceFocus();
                if (focus != null) {
                    paused = true;
                    CarRadioFocus.recording(true, focus);
                }
                if (!musicPaused && PatchSettings.isEnabled(null, PatchSettings.RADIO_PAUSE_MUSIC)) pauseMusic();
                if (paused || musicPaused) {
                    main().removeCallbacks(cap);
                    main().postDelayed(cap, MAX_MS);
                }
            } else if (paused || musicPaused) {
                main().removeCallbacks(end);
                main().postDelayed(end, END_HOLD_MS);
            }
        } catch (Throwable t) {
            Log.w(TAG, "changed", t);
        }
    }

    private static void endNow() {
        main().removeCallbacks(end);
        main().removeCallbacks(cap);
        if (musicPaused) main().postDelayed(musicResume, MUSIC_RESUME_MS);
        if (!paused) return;
        paused = false;
        try {
            CarRadioFocus.recording(false, guidanceFocus());
        } catch (Throwable t) {
            Log.w(TAG, "end", t);
        }
    }

    /** On the main thread, as AARE calls its MediaHub. */
    private static void pauseMusic() {
        Object hub = mediaHub();
        if (hub == null) return;
        try {
            if (!Boolean.TRUE.equals(playing(hub))) return;
            call(hub, "pause");
            musicPaused = true;
            PatchLog.add("radio", "phone's music paused for a recording");
        } catch (Throwable t) {
            Log.w(TAG, "pauseMusic", t);
            PatchLog.add("radio", "can't pause the phone's music: " + t.getClass().getSimpleName());
        }
    }

    private static void resumeMusic() {
        if (!musicPaused) return;
        musicPaused = false;
        Object hub = mediaHub();
        if (hub == null) return;
        try {
            Boolean now = playing(hub);
            if (!resumesMusic(true, now)) {
                PatchLog.add("radio", "phone's music left as it is after the recording (" + (now == null ? "state unknown" : "already playing") + ")");
                return;
            }
            call(hub, "playPause");
            PatchLog.add("radio", "phone's music started again after the recording");
        } catch (Throwable t) {
            Log.w(TAG, "resumeMusic", t);
            PatchLog.add("radio", "can't start the phone's music again: " + t.getClass().getSimpleName());
        }
    }

    /** MediaHub.playback.value.playing, or null if AARE's controls aren't there or nothing plays. */
    private static Boolean playing(Object hub) {
        try {
            Object flow = call(hub, "getPlayback");
            if (flow == null) return null;
            Object info = call(flow, "getValue");
            if (info == null) return null;
            Object p = call(info, "getPlaying");
            return p instanceof Boolean ? (Boolean) p : null;
        } catch (Throwable t) {
            Log.w(TAG, "playing", t);
            return null;
        }
    }

    /** A public no-argument method of [target]; accessible even when its class isn't public. */
    private static Object call(Object target, String name) throws Exception {
        Method m = target.getClass().getMethod(name);
        m.setAccessible(true);
        return m.invoke(target);
    }

    /** CarSession's media (MediaHub): the controls AARE's own media screen and car keys use. */
    private static Object mediaHub() {
        Object s = session.get();
        if (s == null) return null;
        try {
            Field f = s.getClass().getDeclaredField("media");
            f.setAccessible(true);
            return f.get(s);
        } catch (Throwable t) {
            Log.w(TAG, "mediaHub", t);
            PatchLog.add("radio", "AARE's media controls not found: " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** CarSession's guidanceFocus (CarAudioOut.Focus): the request AARE makes for its navigation channel. */
    private static Object guidanceFocus() {
        Object s = session.get();
        if (s == null) return null;
        try {
            Field f = s.getClass().getDeclaredField("guidanceFocus");
            f.setAccessible(true);
            return f.get(s);
        } catch (Throwable t) {
            Log.w(TAG, "guidanceFocus", t);
            PatchLog.add("radio", "AARE's guidance focus not found: " + t.getClass().getSimpleName());
            return null;
        }
    }
}
