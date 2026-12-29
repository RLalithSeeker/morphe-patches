/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import android.app.Activity;
import android.media.session.MediaController;
import android.media.session.PlaybackState;

import androidx.annotation.Nullable;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.patches.MediaSessionPatch;
import app.morphe.extension.shared.patches.VoiceControl;

/**
 * Goes to the next or previous song with voice commands, while the app is open and plays.
 */
@SuppressWarnings("unused")
public final class VoiceControlPatch {

    @Nullable
    private static VoiceControl voiceControl;
    private static volatile boolean playing;

    private VoiceControlPatch() {
    }

    /**
     * Injection point.
     */
    public static void initialize(Activity mainActivity) {
        voiceControl = new VoiceControl(mainActivity,
                () -> Settings.VOICE_CONTROL.get() && playing,
                next -> {
                    if (next) {
                        MediaSessionPatch.skipToNext();
                    } else {
                        goToPreviousSong();
                    }
                });
    }

    /**
     * The previous command only restarts the song if it already played for a few seconds,
     * so go to its start first.
     */
    private static void goToPreviousSong() {
        MediaController controller = MediaSessionPatch.getController();
        if (controller == null) return;
        controller.getTransportControls().seekTo(0);
        MediaSessionPatch.skipToPrevious();
    }

    /**
     * Injection point. Called right before YouTube Music runs {@code MediaSession.setPlaybackState}.
     */
    public static void onSetPlaybackState(PlaybackState state) {
        final boolean nowPlaying = MediaSessionPatch.isPlaying(state);
        if (playing == nowPlaying) return;
        playing = nowPlaying;
        VoiceControl current = voiceControl;
        if (current != null) current.update();
    }
}
