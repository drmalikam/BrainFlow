package com.example.brainflowplot.recording;

import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;

/**
 * RawFileWriter
 *
 * Single-threaded, append-mode CSV writer for raw EEG samples. This class is
 * intentionally NOT thread-safe: it MUST only be invoked from the acquisition
 * HandlerThread ("eeg-acquisition"). Single-writer discipline keeps us
 * lock-free and avoids interleaved or torn rows under load.
 *
 * Responsibilities:
 *   - Own the BufferedWriter + underlying FileOutputStream lifecycle.
 *   - Write exactly one row per sample, in the documented column order.
 *   - Expose flush() so the acquisition loop can drive periodic flush cadence.
 *   - On close(), flush + fsync the FileDescriptor before closing, so data
 *     survives a device-level crash or OOM kill.
 *
 * File format (header written on creation only):
 *   timestamp_unix_ms,sample_index,ch1,ch2,...,ch16
 */
public final class RawFileWriter {

    private static final String TAG = "RawFileWriter";

    /** Fixed header per Module 1 spec (16 EEG channels). */
    private static final String HEADER =
            "timestamp_unix_ms,sample_index,"
                    + "ch1,ch2,ch3,ch4,ch5,ch6,ch7,ch8,"
                    + "ch9,ch10,ch11,ch12,ch13,ch14,ch15,ch16";

    private final File targetFile;
    private FileOutputStream fos;
    private BufferedWriter writer;
    private long rowsWritten;

    public RawFileWriter(File targetFile) {
        this.targetFile = targetFile;
    }

    /**
     * Opens the target file in append mode. Creates parent directories if needed.
     * Writes the CSV header if and only if the file is newly created (size == 0).
     *
     * @param boardId The BrainFlow board ID to include in the metadata header.
     */
    public void open(int boardId) throws IOException {
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent);
        }

        boolean newFile = !targetFile.exists() || targetFile.length() == 0L;

        // Append mode protects against overwriting a session if the service
        // is somehow restarted mid-session before a proper teardown.
        fos = new FileOutputStream(targetFile, /* append */ true);
        writer = new BufferedWriter(
                new OutputStreamWriter(fos, Charset.forName("UTF-8")),
                64 * 1024);

        if (newFile) {
            writer.write("# BrainFlow Board ID: " + boardId);
            writer.newLine();
            writer.write(HEADER);
            writer.newLine();
        }
        Log.i(TAG, "Opened raw file: " + targetFile.getAbsolutePath() + " (new=" + newFile + ")");
    }

    /**
     * Append one sample row. channelValues.length must be exactly 16;
     * upstream code pads with NaN when the board exposes fewer channels.
     */
    public void writeSample(long timestampMs, long sampleIndex, double[] channelValues)
            throws IOException {
        if (writer == null) throw new IOException("writer not open");
        StringBuilder sb = new StringBuilder(256);
        sb.append(timestampMs).append(',').append(sampleIndex);
        for (double v : channelValues) {
            sb.append(',').append(v);
        }
        writer.write(sb.toString());
        writer.newLine();
        rowsWritten++;
    }

    /** Flushes the BufferedWriter buffer to the OS. Does NOT fsync. */
    public void flush() throws IOException {
        if (writer != null) writer.flush();
    }

    /**
     * Best-effort durable close:
     *   1. flush BufferedWriter
     *   2. fsync the underlying FileDescriptor
     *   3. close streams
     * Any step can fail independently; all are logged but never thrown, so a
     * broken tear-down never masks the original error that caused the stop.
     */
    public void close() {
        try {
            if (writer != null) writer.flush();
        } catch (IOException e) {
            Log.w(TAG, "flush on close failed", e);
        }
        try {
            if (fos != null) fos.getFD().sync();
        } catch (IOException e) {
            Log.w(TAG, "fsync failed", e);
        }
        try { if (writer != null) writer.close(); } catch (IOException ignored) {}
        try { if (fos != null) fos.close(); } catch (IOException ignored) {}
        writer = null;
        fos = null;
        Log.i(TAG, "Closed raw file. rows=" + rowsWritten);
    }

    public long getRowsWritten() { return rowsWritten; }
    public File getTargetFile()   { return targetFile; }
}
