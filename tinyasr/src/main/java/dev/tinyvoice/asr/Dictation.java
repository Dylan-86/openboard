package dev.tinyvoice.asr;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.IOException;

/**
 * Recognizes what is said into the microphone, from its creation to {@link #stop} or {@link #cancel}. The app must
 * hold RECORD_AUDIO. Use from the main thread.
 */
public final class Dictation {
    private static final String TAG = "Dictation";
    private static final int CHUNK = TinyAsr.SAMPLE_RATE / 10;
    // The microphone starts before the model is loaded: nothing said meanwhile is lost.
    private static final int BUFFER_SECONDS = 10;

    /** Called on the main thread, never after {@link #cancel}. */
    public interface Listener {
        /**
         * @param text final text to append
         * @param partial what follows it, which can still change; replaces the previous one
         */
        void onText(String text, String partial);

        /** Nothing more comes. The error is null after {@link #stop}. */
        void onEnd(Exception error);
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Context mContext;
    private final String mLanguage;
    private final Listener mListener;
    private volatile boolean mStopped;
    private volatile boolean mCancelled;

    public Dictation(final Context context, final String language, final Listener listener) {
        mContext = context.getApplicationContext();
        mLanguage = language;
        mListener = listener;
        new Thread(this::run, TAG).start();
    }

    /** Ends the recording. What was said so far is still recognized and delivered. */
    public void stop() {
        mStopped = true;
    }

    /** Ends the recording and drops what was not delivered yet. */
    public void cancel() {
        mCancelled = true;
        mStopped = true;
    }

    private void run() {
        Exception error = null;
        try {
            recognize();
        } catch (final IOException | RuntimeException e) {
            Log.e(TAG, "Dictation failed", e);
            error = e;
        }
        final Exception result = error;
        post(() -> mListener.onEnd(result));
    }

    private void post(final Runnable call) {
        mMain.post(() -> {
            if (!mCancelled) {
                call.run();
            }
        });
    }

    private void recognize() throws IOException {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        final AudioRecord record = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                TinyAsr.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                BUFFER_SECONDS * TinyAsr.SAMPLE_RATE * 2);
        try {
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IOException("The microphone is not available");
            }
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("The microphone is in use");
            }
            try (TinyAsr asr = new TinyAsr(mContext, mLanguage, false);
                    TinyAsr.Live live = asr.live(mLanguage)) {
                recognize(record, live);
            }
        } finally {
            record.release();
        }
    }

    private void recognize(final AudioRecord record, final TinyAsr.Live live) throws IOException {
        final short[] samples = new short[CHUNK];
        final float[] pcm = new float[CHUNK];
        String shown = "";
        int n = 0;
        while (!mStopped && (n = record.read(samples, 0, CHUNK)) >= 0) {
            final String[] text = push(live, samples, pcm, n);
            if (!text[0].isEmpty() || !text[1].equals(shown)) {
                shown = text[1];
                post(() -> mListener.onText(text[0], text[1]));
            }
        }
        final StringBuilder last = new StringBuilder();
        final int error = Math.min(n, 0);
        // What was said before the stop and not read yet: a stopped AudioRecord does not wait for more.
        record.stop();
        while (!mCancelled && (n = record.read(samples, 0, CHUNK)) > 0) {
            last.append(push(live, samples, pcm, n)[0]);
        }
        if (!mCancelled) {
            last.append(live.finish());
            post(() -> mListener.onText(last.toString(), ""));
        }
        if (error < 0) {
            throw new IOException("The microphone stopped: " + error);
        }
    }

    private static String[] push(final TinyAsr.Live live, final short[] samples, final float[] pcm,
            final int n) {
        for (int i = 0; i < n; i++) {
            pcm[i] = samples[i] / 32768f;
        }
        return live.push(pcm, n);
    }
}
