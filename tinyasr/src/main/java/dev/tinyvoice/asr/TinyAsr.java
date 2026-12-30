package dev.tinyvoice.asr;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * On-device speech recognition with the models in assets/tinyasr. Nothing here uses the network.
 *
 * To add languages, put another model of https://github.com/dkaraush/tinyasr/tree/main/models in that directory: its
 * file name says which languages it has ("en-es-it-pt.tzf.gz"; the build unzips it).
 *
 * An instance and what it creates must be used from one thread at a time, preferably the one that opened it: that
 * thread is moved to the fastest cores.
 */
public final class TinyAsr implements AutoCloseable {
    private static final String TAG = "TinyAsr";
    private static final String DIR = "tinyasr";
    private static final String MODEL_SUFFIX = ".tzf";
    public static final int SAMPLE_RATE = 16000;

    private static final boolean LOADED = loadLibrary();
    private static String[] sModels;

    private long mModels;

    private static boolean loadLibrary() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            return false;
        }
        try {
            System.loadLibrary("tinyasr_jni");
            return true;
        } catch (final UnsatisfiedLinkError e) {
            Log.w(TAG, "No speech recognition on this processor", e);
            return false;
        }
    }

    /** Whether this device can run the recognizer at all. */
    public static boolean isSupported() {
        return LOADED;
    }

    /** The ISO 639-1 codes of the languages that can be recognized. */
    public static List<String> languages(final Context context) {
        final List<String> languages = new ArrayList<>();
        if (LOADED) {
            for (final String model : models(context)) {
                languages.addAll(languagesOf(model));
            }
        }
        return languages;
    }

    private static List<String> languagesOf(final String model) {
        return Arrays.asList(model.substring(0, model.length() - MODEL_SUFFIX.length()).split("-"));
    }

    private static synchronized String[] models(final Context context) {
        if (sModels == null) {
            final List<String> models = new ArrayList<>();
            try {
                for (final String name : context.getAssets().list(DIR)) {
                    if (name.endsWith(MODEL_SUFFIX)) {
                        models.add(name);
                    }
                }
            } catch (final IOException e) {
                Log.e(TAG, "Cannot list the models", e);
            }
            sModels = models.toArray(new String[0]);
        }
        return sModels;
    }

    /**
     * Loads the model of a language (some tenths of a second, more the first time: it is copied out of the APK).
     *
     * @param paragraphs whether recordings are split into paragraphs
     */
    public TinyAsr(final Context context, final String language, final boolean paragraphs)
            throws IOException {
        for (final String model : LOADED ? models(context) : new String[0]) {
            if (languagesOf(model).contains(language)) {
                mModels = load(extract(context, model), extract(context, "silero_vad.onnx"),
                        paragraphs ? extract(context, "tinypar.tpar") : null);
                return;
            }
        }
        throw new IOException("No model for language " + language);
    }

    /** The path of an asset as a file, which is what the library reads. */
    private static synchronized String extract(final Context context, final String name)
            throws IOException {
        final File dir = new File(context.getNoBackupFilesDir(), DIR);
        final File file = new File(dir, name);
        final long installed;
        try {
            installed = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0).lastUpdateTime;
        } catch (final PackageManager.NameNotFoundException e) {
            throw new IOException(e);
        }
        if (file.lastModified() > installed) {
            return file.getPath();
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Cannot create " + dir);
        }
        final File temporary = new File(dir, name + ".tmp");
        try (InputStream in = context.getAssets().open(DIR + "/" + name);
                FileOutputStream out = new FileOutputStream(temporary)) {
            final byte[] buffer = new byte[1 << 16];
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
            }
            out.getFD().sync();
        } catch (final IOException e) {
            temporary.delete();
            throw e;
        }
        if (!temporary.renameTo(file)) {
            throw new IOException("Cannot write " + file);
        }
        return file.getPath();
    }

    /** Recognizes live audio. Close it before the TinyAsr. */
    public Live live(final String language) {
        return new Live(liveNew(mModels, language));
    }

    /** Recognizes a recording, better and faster than {@link Live}. Close it before the TinyAsr. */
    public Recording recording(final String language) {
        return new Recording(recordingNew(mModels, language));
    }

    @Override
    public void close() {
        free(mModels);
        mModels = 0;
    }

    public static final class Live implements AutoCloseable {
        private long mLive;

        private Live(final long live) {
            mLive = live;
        }

        /**
         * Takes the first n samples (mono, 16 kHz, -1..1).
         *
         * @return the final text to append, and the text after it that can still change
         */
        public String[] push(final float[] pcm, final int n) {
            return livePush(mLive, pcm, n);
        }

        /** Ends the audio. Returns the last text to append. */
        public String finish() {
            return liveFinish(mLive);
        }

        @Override
        public void close() {
            liveFree(mLive);
            mLive = 0;
        }
    }

    public static final class Recording implements AutoCloseable {
        private long mRecording;

        private Recording(final long recording) {
            mRecording = recording;
        }

        /** Takes the first n samples (mono, 16 kHz, -1..1). Returns the text to append, maybe empty. */
        public String push(final float[] pcm, final int n) {
            return recordingPush(mRecording, pcm, n);
        }

        /** Ends the audio. Returns the last text to append. */
        public String finish() {
            return recordingPush(mRecording, null, 0);
        }

        /** Seconds recognized so far. */
        public float position() {
            return recordingPosition(mRecording);
        }

        @Override
        public void close() {
            recordingFree(mRecording);
            mRecording = 0;
        }
    }

    private static native long load(String model, String vad, String paragraphs);
    private static native void free(long models);
    private static native long liveNew(long models, String language);
    private static native String[] livePush(long live, float[] pcm, int n);
    private static native String liveFinish(long live);
    private static native void liveFree(long live);
    private static native long recordingNew(long models, String language);
    private static native String recordingPush(long recording, float[] pcm, int n);
    private static native float recordingPosition(long recording);
    private static native void recordingFree(long recording);
}
