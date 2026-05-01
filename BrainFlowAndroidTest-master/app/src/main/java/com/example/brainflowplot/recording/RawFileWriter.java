package com.example.brainflowplot.recording;

import android.util.Log;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Locale;

public final class RawFileWriter {

    private static final String TAG = "RawFileWriter";
    private final File targetFile;
    private BufferedWriter writer;
    private long rowsWritten;

    public RawFileWriter(File targetFile) {
        this.targetFile = targetFile;
    }

    public void open(int boardId, double samplingRate) throws IOException {
        File parent = targetFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create directory: " + parent);
        }

        boolean newFile = !targetFile.exists() || targetFile.length() == 0L;

        // Append mode protects data during Pause/Resume
        writer = new BufferedWriter(new FileWriter(targetFile, true), 65536);

        if (newFile) {
            writer.write("# BrainFlow Board ID: " + boardId + "\n");
            writer.write("# Sampling Rate: " + samplingRate + "\n");
            writer.write("# Units: Microvolts (uV)\n");

            StringBuilder header = new StringBuilder("seq_num,timestamp_unix_ms");
            for (int i = 1; i <= 16; i++) {
                header.append(String.format(Locale.US, ",ch%d,ch%d_pkt,ch%d_noise,ch%d_drift,ch%d_sat", i, i, i, i, i));
            }
            writer.write(header.toString() + "\n");
        }
        Log.i(TAG, "Opened raw file: " + targetFile.getAbsolutePath());
    }

    // 4-argument writer: sequence, timestamp, channel data (16), quality metrics (16x4)
    public void writeSample(long sampleIndex, long timestampMs, double[] chValues, double[][] qualityMetrics) throws IOException {
        if (writer == null) return;

        StringBuilder sb = new StringBuilder(512);
        sb.append(sampleIndex).append(',').append(timestampMs);

        for (int i = 0; i < 16; i++) {
            double val = (i < chValues.length) ? chValues[i] : Double.NaN;
            sb.append(String.format(Locale.US, ",%.4f", val));

            if (qualityMetrics != null && i < qualityMetrics.length && qualityMetrics[i] != null) {
                sb.append(String.format(Locale.US, ",%.4f,%.4f,%.4f,%.4f",
                        qualityMetrics[i][0], qualityMetrics[i][1], qualityMetrics[i][2], qualityMetrics[i][3]));
            } else {
                sb.append(",0.0,0.0,0.0,0.0");
            }
        }
        writer.write(sb.toString());
        writer.newLine();
        rowsWritten++;
    }

    public void flush() throws IOException {
        if (writer != null) writer.flush();
    }

    public void close() {
        try { if (writer != null) { writer.flush(); writer.close(); } }
        catch (IOException e) { Log.w(TAG, "flush on close failed", e); }
        writer = null;
        Log.i(TAG, "Closed raw file. rows=" + rowsWritten);
    }
}