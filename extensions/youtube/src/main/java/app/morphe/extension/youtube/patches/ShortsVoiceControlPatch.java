/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.patches;

import static app.morphe.extension.shared.StringRef.str;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.speech.RecognitionListener;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.youtube.settings.Settings;
import app.morphe.extension.youtube.shared.ShortsPlayerState;

/**
 * Listens for spoken commands while the Shorts player is open, and goes to the next or previous Short.
 * <p>
 * The speech is recognized on the device. The microphone is read here instead of by the recognizer,
 * so it can use echo cancellation against the sound of the Short, and so Android plays no start and stop sounds.
 */
@SuppressWarnings("unused")
public final class ShortsVoiceControlPatch {

    private static final Set<String> NEXT_WORDS = Set.of("next", "forward", "skip");
    private static final Set<String> PREVIOUS_WORDS = Set.of("back", "previous", "backward");

    /**
     * Longer speech is a conversation or the Short itself, and not a command.
     */
    private static final int MAX_COMMAND_WORDS = 3;
    private static final long MIN_MILLISECONDS_BETWEEN_COMMANDS = 900;
    private static final long RESTART_DELAY_MILLISECONDS = 300;
    private static final int MAX_FAILURES_IN_A_ROW = 5;

    private static final String LANGUAGE = "en-US";
    private static final int SAMPLE_RATE = 16000;
    private static final int PERMISSION_REQUEST_CODE = 0x4D57;

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static boolean activityResumed;
    private static boolean permissionRequested;
    private static boolean languageChecked;
    private static boolean listeningToastShown;

    @Nullable
    private static Session session;
    private static int failures;

    /**
     * Commands of the current speech that were already done. Partial results repeat the earlier words.
     */
    private static int handledCommands;
    private static long lastCommandTime;

    private ShortsVoiceControlPatch() {
    }

    /**
     * Injection point.
     */
    public static void initialize(Activity mainActivity) {
        activityRef = new WeakReference<>(mainActivity);

        ShortsPlayerState.getOnChange().addObserver(open -> Utils.runOnMainThread(() -> {
            failures = 0;
            update();
        }));

        mainActivity.getApplication().registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(@NonNull Activity activity) {
                if (activity != activityRef.get()) return;
                activityResumed = true;
                failures = 0;
                update();
            }

            @Override
            public void onActivityPaused(@NonNull Activity activity) {
                if (activity != activityRef.get()) return;
                activityResumed = false;
                update();
            }

            @Override public void onActivityCreated(@NonNull Activity activity, @Nullable Bundle state) {}
            @Override public void onActivityStarted(@NonNull Activity activity) {}
            @Override public void onActivityStopped(@NonNull Activity activity) {}
            @Override public void onActivitySaveInstanceState(@NonNull Activity activity, @NonNull Bundle state) {}
            @Override public void onActivityDestroyed(@NonNull Activity activity) {}
        });
    }

    private static boolean shouldListen() {
        return Settings.SHORTS_VOICE_CONTROL.get() && activityResumed && ShortsPlayerState.isOpen();
    }

    /**
     * Starts or stops listening. Must be called on the main thread.
     */
    private static void update() {
        try {
            if (!shouldListen()) {
                stopSession();
                return;
            }
            if (session != null || failures >= MAX_FAILURES_IN_A_ROW) return;

            Activity activity = activityRef.get();
            if (activity == null) return;

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                    || !SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)) {
                failures = MAX_FAILURES_IN_A_ROW;
                Utils.showToastLong(str("morphe_shorts_voice_control_unavailable"));
                return;
            }

            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                // Closing the permission dialog resumes the activity, which starts listening if it was allowed.
                if (!permissionRequested) {
                    permissionRequested = true;
                    activity.requestPermissions(
                            new String[]{Manifest.permission.RECORD_AUDIO}, PERMISSION_REQUEST_CODE);
                }
                return;
            }

            handledCommands = 0;
            Session newSession = new Session(activity.getApplicationContext());
            session = newSession;
            newSession.start();
        } catch (Exception ex) {
            Logger.printException(() -> "update failure", ex);
            stopSession();
        }
    }

    private static void stopSession() {
        Session current = session;
        session = null;
        if (current != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) current.close();
    }

    private static void restart(Session ended, boolean failed) {
        if (session != ended) return;
        failures = failed ? failures + 1 : 0;
        stopSession();
        Utils.runOnMainThreadDelayed(ShortsVoiceControlPatch::update, RESTART_DELAY_MILLISECONDS);
    }

    /**
     * @param isFinal If the recognizer is done with this speech, and the next result is new speech.
     */
    private static void onSpeech(String text, boolean isFinal) {
        String[] words = text.toLowerCase(Locale.ROOT).trim().split("[^a-z]+");

        int commands = 0;
        boolean next = true;
        for (String word : words) {
            final boolean isNext = NEXT_WORDS.contains(word);
            if (isNext || PREVIOUS_WORDS.contains(word)) {
                commands++;
                next = isNext;
            }
        }

        if (commands > handledCommands && words.length <= MAX_COMMAND_WORDS) {
            handledCommands = commands;
            final long now = System.currentTimeMillis();
            if (now - lastCommandTime >= MIN_MILLISECONDS_BETWEEN_COMMANDS) {
                lastCommandTime = now;
                final boolean goToNext = next;
                final boolean done = scrollShorts(goToNext);
                Logger.printDebug(() -> "Voice command next: " + goToNext + " done: " + done);
            }
        }
        if (isFinal) handledCommands = 0;
    }

    private static boolean scrollShorts(boolean next) {
        Activity activity = activityRef.get();
        if (activity == null) return false;
        View pager = findShortsPager(activity.getWindow().getDecorView());
        // The accessibility scroll moves the pager by one page, and works if vertical swiping is disabled.
        return pager != null && pager.performAccessibilityAction(next
                ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null);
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

    /**
     * One run of the recognizer and the microphone that feeds it.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private static final class Session implements RecognitionListener {
        private final SpeechRecognizer recognizer;
        private volatile boolean closed;

        Session(Context context) {
            recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
        }

        void start() throws IOException {
            if (!languageChecked) {
                languageChecked = true;
                downloadLanguageIfNeeded();
            }

            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            recognizer.setRecognitionListener(this);
            recognizer.startListening(createIntent()
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    // Keeps listening after each speech, until the microphone is closed.
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE));
            new Thread(() -> readMicrophone(pipe), "MorpheShortsVoice").start();
        }

        private static Intent createIntent() {
            return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE);
        }

        private void downloadLanguageIfNeeded() {
            Intent intent = createIntent();
            recognizer.checkRecognitionSupport(intent, Utils::runOnMainThread, new RecognitionSupportCallback() {
                @Override
                public void onSupportResult(@NonNull RecognitionSupport support) {
                    Logger.printDebug(() -> "Installed speech languages: " + support.getInstalledOnDeviceLanguages());
                    if (closed || support.getInstalledOnDeviceLanguages().contains(LANGUAGE)) return;
                    Utils.showToastLong(str("morphe_shorts_voice_control_download"));
                    recognizer.triggerModelDownload(intent);
                }

                @Override
                public void onError(int error) {
                    Logger.printDebug(() -> "Speech support error: " + error);
                }
            });
        }

        @SuppressLint("MissingPermission")
        private void readMicrophone(ParcelFileDescriptor[] pipe) {
            AudioRecord record = null;
            AcousticEchoCanceler echoCanceler = null;
            try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                final int bufferSize = Math.max(SAMPLE_RATE / 5 * 2, AudioRecord.getMinBufferSize(
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
                record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize);
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(record.getAudioSessionId());
                    if (echoCanceler != null) echoCanceler.setEnabled(true);
                }
                record.startRecording();

                byte[] buffer = new byte[SAMPLE_RATE / 10 * 2];
                while (!closed) {
                    final int count = record.read(buffer, 0, buffer.length);
                    if (count < 0) throw new IOException("Microphone error: " + count);
                    output.write(buffer, 0, count);
                }
            } catch (Exception ex) {
                // The recognizer closes its end of the pipe if it stops first.
                Logger.printDebug(() -> "Microphone stopped: " + ex);
            } finally {
                if (echoCanceler != null) echoCanceler.release();
                if (record != null) record.release();
                try {
                    pipe[0].close();
                } catch (IOException ignored) {
                }
            }
        }

        void close() {
            closed = true;
            recognizer.destroy();
        }

        private void onResult(@Nullable Bundle results, boolean isFinal) {
            if (closed || results == null) return;
            List<String> texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (texts == null || texts.isEmpty() || texts.get(0).trim().isEmpty()) return;
            failures = 0;
            onSpeech(texts.get(0), isFinal);
        }

        @Override
        public void onPartialResults(Bundle results) {
            onResult(results, false);
        }

        @Override
        public void onSegmentResults(@NonNull Bundle results) {
            onResult(results, true);
        }

        @Override
        public void onResults(Bundle results) {
            onResult(results, true);
            restart(this, false);
        }

        @Override
        public void onEndOfSegmentedSession() {
            restart(this, false);
        }

        @Override
        public void onError(int error) {
            Logger.printDebug(() -> "Speech error: " + error);
            restart(this, error != SpeechRecognizer.ERROR_NO_MATCH
                    && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            Logger.printDebug(() -> "Listening for Shorts voice commands");
            if (!closed && !listeningToastShown) {
                listeningToastShown = true;
                Utils.showToastShort(str("morphe_shorts_voice_control_listening"));
            }
        }

        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}
    }
}
