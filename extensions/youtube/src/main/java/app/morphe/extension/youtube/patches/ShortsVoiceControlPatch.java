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
import android.os.SystemClock;
import android.speech.RecognitionListener;
import android.speech.RecognitionSupport;
import android.speech.RecognitionSupportCallback;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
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

    private static final Set<String> NEXT_WORDS = Set.of("next", "forward", "forwards", "skip");
    private static final Set<String> PREVIOUS_WORDS = Set.of("back", "previous", "backward", "backwards");
    /**
     * Single words are hard to recognize without a hint of what to expect.
     */
    private static final ArrayList<String> COMMAND_WORDS = new ArrayList<>(NEXT_WORDS);
    static {
        COMMAND_WORDS.addAll(PREVIOUS_WORDS);
    }

    /**
     * Words that can be said together with a command, such as "go to the next video".
     * Speech with any other word is a conversation or the Short itself, and not a command.
     */
    private static final Set<String> FILLER_WORDS = Set.of(
            "go", "to", "the", "this", "one", "video", "short", "please");

    private static final long RESTART_DELAY_MILLISECONDS = 300;
    private static final int MAX_FAILURES_IN_A_ROW = 5;

    private static final String DEFAULT_LANGUAGE = "en-US";
    private static final int SAMPLE_RATE = 16000;
    private static final int PERMISSION_REQUEST_CODE = 0x4D57;

    private static WeakReference<Activity> activityRef = new WeakReference<>(null);
    private static boolean activityResumed;
    private static boolean permissionRequested;
    /**
     * The installed English speech language, or null if it is not known yet.
     */
    @Nullable
    private static String language;
    /**
     * Some speech languages cannot use hints, and then are reported as not installed.
     */
    private static boolean hintsSupported = true;
    private static boolean listeningToastShown;
    private static boolean swiping;

    @Nullable
    private static Session session;
    private static int failures;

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
     * @param guesses What the speech can be, with the most likely first.
     */
    private static void onSpeech(List<String> guesses) {
        for (String guess : guesses) {
            Boolean next = parseCommand(guess);
            if (next != null) {
                swipeShorts(next);
                return;
            }
        }
    }

    /**
     * @return If the command is for the next Short, or null if the text is not a command.
     */
    @Nullable
    private static Boolean parseCommand(String text) {
        Boolean next = null;
        for (String word : text.toLowerCase(Locale.ROOT).trim().split("[^a-z]+")) {
            if (NEXT_WORDS.contains(word)) {
                next = true;
            } else if (PREVIOUS_WORDS.contains(word)) {
                next = false;
            } else if (!word.isEmpty() && !FILLER_WORDS.contains(word)) {
                return null;
            }
        }
        return next;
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
            if (language == null) {
                findLanguage();
            } else {
                listen();
            }
        }

        private void listen() throws IOException {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            recognizer.setRecognitionListener(this);
            Intent intent = createIntent(language)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
            if (hintsSupported) {
                intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, COMMAND_WORDS);
            }
            recognizer.startListening(intent
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    // Keeps listening after each speech, until the microphone is closed.
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE));
            new Thread(() -> readMicrophone(pipe), "MorpheShortsVoice").start();
        }

        private static Intent createIntent(String language) {
            return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        }

        /**
         * Finds which English is installed and starts listening, or downloads one if there is none.
         * After a download, listening starts the next time the Shorts player is opened.
         */
        private void findLanguage() {
            Intent intent = createIntent(DEFAULT_LANGUAGE);
            recognizer.checkRecognitionSupport(intent, Utils::runOnMainThread, new RecognitionSupportCallback() {
                @Override
                public void onSupportResult(@NonNull RecognitionSupport support) {
                    List<String> installed = support.getInstalledOnDeviceLanguages();
                    Logger.printDebug(() -> "Installed speech languages: " + installed);
                    if (closed) return;

                    String english = installed.contains(DEFAULT_LANGUAGE) ? DEFAULT_LANGUAGE : null;
                    for (String tag : installed) {
                        if (english == null && Locale.forLanguageTag(tag).getLanguage().equals("en")) english = tag;
                    }
                    if (english == null) {
                        Utils.showToastLong(str("morphe_shorts_voice_control_download"));
                        recognizer.triggerModelDownload(intent);
                        return;
                    }
                    listenIn(english);
                }

                @Override
                public void onError(int error) {
                    Logger.printDebug(() -> "Speech support error: " + error);
                    if (!closed) listenIn(DEFAULT_LANGUAGE);
                }
            });
        }

        private void listenIn(String newLanguage) {
            language = newLanguage;
            try {
                listen();
            } catch (IOException ex) {
                Logger.printException(() -> "listen failure", ex);
                stopSession();
            }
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

        @Override
        public void onSegmentResults(@NonNull Bundle results) {
            if (closed) return;
            List<String> texts = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (texts == null || texts.isEmpty()) return;
            failures = 0;
            onSpeech(texts);
        }

        @Override
        public void onResults(Bundle results) {
            onSegmentResults(results);
            restart(this, false);
        }

        @Override
        public void onEndOfSegmentedSession() {
            restart(this, false);
        }

        @Override
        public void onError(int error) {
            Logger.printDebug(() -> "Speech error: " + error);
            if (hintsSupported && (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    || error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)) {
                hintsSupported = false;
                restart(this, false);
                return;
            }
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

        @Override public void onPartialResults(Bundle results) {}
        @Override public void onBeginningOfSpeech() {}
        @Override public void onRmsChanged(float rmsdB) {}
        @Override public void onBufferReceived(byte[] buffer) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onEvent(int eventType, Bundle params) {}
    }
}
