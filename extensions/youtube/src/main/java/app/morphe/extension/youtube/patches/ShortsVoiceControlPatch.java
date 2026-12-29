/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import android.app.Activity;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.patches.VoiceControl;
import app.morphe.extension.youtube.settings.Settings;
import app.morphe.extension.youtube.shared.ShortsPlayerState;

/**
 * Goes to the next or previous Short with voice commands, while the Shorts player is open.
 */
@SuppressWarnings("unused")
public final class ShortsVoiceControlPatch {

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static boolean swiping;

    private ShortsVoiceControlPatch() {
    }

    /**
     * Injection point.
     */
    public static void initialize(Activity mainActivity) {
        activityRef = new WeakReference<>(mainActivity);
        VoiceControl voiceControl = new VoiceControl(mainActivity,
                () -> Settings.SHORTS_VOICE_CONTROL.get() && ShortsPlayerState.isOpen(),
                ShortsVoiceControlPatch::swipeShorts);
        ShortsPlayerState.getOnChange().addObserver(open -> voiceControl.update());
    }

    /**
     * Swipes the Shorts pager. The pager has no public way to go to another page,
     * and does not support the scroll actions of accessibility services.
     */
    private static void swipeShorts(boolean next) {
        Activity activity = activityRef.get();
        if (activity == null) return;
        View pager = findShortsPager(activity.getWindow().getDecorView());
        if (pager == null) {
            Logger.printDebug(() -> "Shorts pager not found");
            return;
        }
        Logger.printDebug(() -> "Voice command next: " + next);

        final int steps = 8;
        final long stepMilliseconds = 8;
        final float x = pager.getWidth() / 2f;
        final float startY = pager.getHeight() / 2f;
        final float distance = pager.getHeight() / 5f * (next ? -1 : 1);
        final long downTime = SystemClock.uptimeMillis() - steps * stepMilliseconds;

        swiping = true;
        try {
            for (int step = 0; step <= steps + 1; step++) {
                final int action = step == 0 ? MotionEvent.ACTION_DOWN
                        : step > steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
                final int moved = Math.min(step, steps);
                MotionEvent event = MotionEvent.obtain(downTime, downTime + moved * stepMilliseconds,
                        action, x, startY + distance * moved / steps, 0);
                event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                pager.dispatchTouchEvent(event);
                event.recycle();
            }
        } finally {
            swiping = false;
        }
    }

    /**
     * @return If a voice command is swiping the Shorts pager now.
     */
    public static boolean isSwiping() {
        return swiping;
    }

    @Nullable
    private static View findShortsPager(View view) {
        if (!view.isShown()) return null;
        if (view.getClass().getName().endsWith(".ReelRecyclerView")) return view;
        if (view instanceof ViewGroup group) {
            // The last child is on top.
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                View pager = findShortsPager(group.getChildAt(i));
                if (pager != null) return pager;
            }
        }
        return null;
    }
}
