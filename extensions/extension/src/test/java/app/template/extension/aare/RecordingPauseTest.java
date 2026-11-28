package app.template.extension.aare;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.media.MediaRecorder;

import org.junit.Test;

public class RecordingPauseTest {
    @Test
    public void voiceMessagesDictationAndRecordersCount() {
        assertTrue(RecordingPause.counts(MediaRecorder.AudioSource.MIC, false));
        assertTrue(RecordingPause.counts(MediaRecorder.AudioSource.VOICE_RECOGNITION, false));
        assertTrue(RecordingPause.counts(MediaRecorder.AudioSource.DEFAULT, false));
        assertTrue(RecordingPause.counts(MediaRecorder.AudioSource.CAMCORDER, false));
        assertTrue(RecordingPause.counts(MediaRecorder.AudioSource.UNPROCESSED, false));
    }

    @Test
    public void callsAndSilencedAppsDoNotPauseTheRadio() {
        // A call (WhatsApp's too) is the car's business; an app Android silences records nothing.
        assertFalse(RecordingPause.counts(MediaRecorder.AudioSource.VOICE_COMMUNICATION, false));
        assertFalse(RecordingPause.counts(MediaRecorder.AudioSource.VOICE_CALL, false));
        assertFalse(RecordingPause.counts(MediaRecorder.AudioSource.MIC, true));
    }

    @Test
    public void musicStartsAgainOnlyIfThisPausedItAndItIsStillPaused() {
        assertTrue(RecordingPause.resumesMusic(true, false));
    }

    @Test
    public void musicIsNotToggledWhenPlayingUnknownOrNotPausedByUs() {
        // Already playing again (the user, or AARE after the car), so a toggle would pause it.
        assertFalse(RecordingPause.resumesMusic(true, true));
        // AARE's controls not found: nothing is touched.
        assertFalse(RecordingPause.resumesMusic(true, null));
        // Music that was already paused before the recording stays paused.
        assertFalse(RecordingPause.resumesMusic(false, false));
    }

    @Test
    public void playingMusicIsPausedByTheRecording() {
        assertEquals(RecordingPause.MUSIC_PAUSE, RecordingPause.musicAtRecording(true, -1));
        assertEquals(RecordingPause.MUSIC_PAUSE, RecordingPause.musicAtRecording(true, 500));
    }

    @Test
    public void musicThatTheRecordingAppJustStoppedComesBackAfter() {
        // WhatsApp takes the sound just before it records: the music app stops by itself.
        assertEquals(RecordingPause.MUSIC_STOPPED_BY_APP, RecordingPause.musicAtRecording(false, 0));
        assertEquals(RecordingPause.MUSIC_STOPPED_BY_APP, RecordingPause.musicAtRecording(false, RecordingPause.MUSIC_SEEN_MS));
    }

    @Test
    public void musicStoppedEarlierOrUnknownIsLeftAlone() {
        // Paused by the user a while ago, never seen playing, or AARE's state unknown: nothing starts.
        assertEquals(RecordingPause.MUSIC_LEAVE, RecordingPause.musicAtRecording(false, RecordingPause.MUSIC_SEEN_MS + 1));
        assertEquals(RecordingPause.MUSIC_LEAVE, RecordingPause.musicAtRecording(false, -1));
        assertEquals(RecordingPause.MUSIC_LEAVE, RecordingPause.musicAtRecording(null, 0));
    }
}
