package app.template.extension.aare;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.AudioDeviceInfo;
import android.media.AudioManager;

import org.junit.Test;

public class CallWatchTest {

    @Test
    public void callsAndRingingCountAsInCall() {
        assertTrue(CallWatch.inCall(AudioManager.MODE_IN_CALL));
        assertTrue(CallWatch.inCall(AudioManager.MODE_IN_COMMUNICATION));
        assertTrue(CallWatch.inCall(AudioManager.MODE_RINGTONE));
    }

    @Test
    public void normalOrUnknownModeIsNoCall() {
        assertFalse(CallWatch.inCall(AudioManager.MODE_NORMAL));
        assertFalse(CallWatch.inCall(AudioManager.MODE_INVALID));
        assertFalse(CallWatch.inCall(AudioManager.MODE_CURRENT));
    }

    @Test
    public void theLogSaysWhereTheCallSoundGoesWithoutAnythingPersonal() {
        assertEquals("the car's Bluetooth (hands-free)", CallWatch.deviceName(AudioDeviceInfo.TYPE_BLUETOOTH_SCO));
        assertEquals("the phone's earpiece", CallWatch.deviceName(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE));
        assertEquals("the phone's speaker", CallWatch.deviceName(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER));
        assertEquals("device type 999", CallWatch.deviceName(999));
        assertEquals("phone call", CallWatch.modeName(AudioManager.MODE_IN_CALL));
        assertEquals("app call", CallWatch.modeName(AudioManager.MODE_IN_COMMUNICATION));
    }

    @Test
    public void noVoiceQuestionDuringACall() {
        assertTrue(CallWatch.asksByVoice(true, false));
        // The microphone is silent and the question would talk over the call.
        assertFalse(CallWatch.asksByVoice(true, true));
        assertFalse(CallWatch.asksByVoice(false, false));
    }
}
