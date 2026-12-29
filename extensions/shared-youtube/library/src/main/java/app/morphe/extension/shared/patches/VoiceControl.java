/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.shared.patches;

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

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import java.io.IOException;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Listens for "go next" and "go back" while an activity is open.
 * <p>
 * The speech is recognized on the device. The microphone is read here instead of by the recognizer,
 * so it can use echo cancellation against the playback, and so Android plays no start and stop sounds.
 */
public final class VoiceControl {

    private static final Set<String> NEXT_WORDS = Set.of("next", "forward", "forwards", "skip");
    private static final Set<String> PREVIOUS_WORDS = Set.of("back", "previous", "backward", "backwards");
    /**
     * Words that can be said together with a command, such as "go to the next video".
     * Speech with any other word is a conversation or the playback itself, and not a command.
     */
    private static final Set<String> FILLER_WORDS = Set.of(
            "go", "to", "the", "this", "one", "video", "short", "song", "please");

    private static final long RESTART_DELAY_MILLISECONDS = 300;
    private static final int MAX_FAILURES_IN_A_ROW = 5;

    private static final String DEFAULT_LANGUAGE = "en-US";
    private static final int SAMPLE_RATE = 16000;
    private static final int PERMISSION_REQUEST_CODE = 0x4D57;

    private final Activity activity;
    private final BooleanSupplier enabled;
    private final Consumer<Boolean> onCommand;

    private boolean activityResumed;
    private boolean permissionRequested;
    private boolean listeningToastShown;
    /**
     * The installed English speech language, or null if it is not known yet.
     */
    @Nullable
    private String language;
    @Nullable
    private Session session;
    private int failures;

    /**
     * @param enabled   If commands should be listened for while the activity is open.
     *                  Call {@link #update()} when this changes.
     * @param onCommand Called on the main thread, with if the command is for the next or the previous one.
     */
    public VoiceControl(Activity activity, BooleanSupplier enabled, Consumer<Boolean> onCommand) {
        this.activity = activity;
        this.enabled = enabled;
        this.onCommand = onCommand;

        activity.getApplication().registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityResumed(@NonNull Activity resumed) {
                if (resumed != activity) return;
                activityResumed = true;
                update();
            }

            @Override
            public void onActivityPaused(@NonNull Activity paused) {
                if (paused != activity) return;
                activityResumed = false;
                update();
            }

            @Override
            public void onActivityDestroyed(@NonNull Activity destroyed) {
                if (destroyed == activity) activity.getApplication().unregisterActivityLifecycleCallbacks(this);
            }

            @Override public void onActivityCreated(@NonNull Activity created, @Nullable Bundle state) {}
            @Override public void onActivityStarted(@NonNull Activity started) {}
            @Override public void onActivityStopped(@NonNull Activity stopped) {}
            @Override public void onActivitySaveInstanceState(@NonNull Activity saved, @NonNull Bundle state) {}
        });
    }

    /**
     * Starts or stops listening. Can be called from any thread.
     */
    public void update() {
        Utils.runOnMainThread(() -> {
            failures = 0;
            startOrStop();
        });
    }

    private void startOrStop() {
        try {
            if (!activityResumed || !enabled.getAsBoolean()) {
                stopSession();
                return;
            }
            if (session != null || failures >= MAX_FAILURES_IN_A_ROW) return;

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                    || !SpeechRecognizer.isOnDeviceRecognitionAvailable(activity)) {
                failures = MAX_FAILURES_IN_A_ROW;
                Utils.showToastLong(str("morphe_voice_control_unavailable"));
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
            Logger.printException(() -> "startOrStop failure", ex);
            stopSession();
        }
    }

    private void stopSession() {
        Session current = session;
        session = null;
        if (current != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) current.close();
    }

    private void restart(Session ended, boolean failed) {
        if (session != ended) return;
        failures = failed ? failures + 1 : 0;
        stopSession();
        Utils.runOnMainThreadDelayed(this::startOrStop, RESTART_DELAY_MILLISECONDS);
    }

    /**
     * @param guesses What the speech can be, with the most likely first.
     */
    private void onSpeech(List<String> guesses) {
        for (String guess : guesses) {
            Boolean next = parseCommand(guess);
            if (next != null) {
                android.util.Log.i("VTEST", "command next=" + next);
                onCommand.accept(next);
                return;
            }
        }
    }

    /**
     * @return If the command is for the next one, or null if the text is not a command.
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
     * One run of the recognizer and the microphone that feeds it.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private final class Session implements RecognitionListener {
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
            recognizer.startListening(createIntent(language)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                    .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                    // Keeps listening after each speech, until the microphone is closed.
                    .putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE));
            new Thread(() -> readMicrophone(pipe), "MorpheVoiceControl").start();
        }

        private Intent createIntent(String language) {
            return new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        }

        /**
         * Finds which English is installed and starts listening, or downloads one if there is none.
         * After a download, listening starts the next time it is started.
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
                        Utils.showToastLong(str("morphe_voice_control_download"));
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
                java.io.File testFile = new java.io.File(Utils.getContext().getFilesDir(), "voice.pcm");
                java.io.InputStream test = null;
                while (!closed) {
                    final int count = record.read(buffer, 0, buffer.length);
                    if (count < 0) throw new IOException("Microphone error: " + count);
                    if (test == null && testFile.exists()) test = new java.io.FileInputStream(testFile);
                    if (test != null) {
                        java.util.Arrays.fill(buffer, (byte) 0);
                        if (test.read(buffer, 0, count) <= 0) {
                            test.close();
                            test = null;
                            testFile.delete();
                        }
                    }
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
            android.util.Log.i("VTEST", "heard " + texts);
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
            restart(this, error != SpeechRecognizer.ERROR_NO_MATCH
                    && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT);
        }

        @Override
        public void onReadyForSpeech(Bundle params) {
            Logger.printDebug(() -> "Listening for voice commands");
            if (!closed && !listeningToastShown) {
                listeningToastShown = true;
                Utils.showToastShort(str("morphe_voice_control_listening"));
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
