package com.example.brainflowplot.recording;

import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;

import brainflow.BoardShim;
import brainflow.BrainFlowError;

/**
 * AcquisitionLoop
 *
 * Self-rescheduling Runnable posted on the acquisition HandlerThread.
 * A self-rescheduling Runnable is chosen over a tight while(true) loop so the
 * HandlerThread message queue stays drainable: stop requests, teardown, and
 * HandlerThread.quitSafely() take effect promptly instead of being starved.
 *
 * Strict step ordering per Module 1 contract:
 *   1. get current board data  (see note on drain vs peek)
 *   2. null / empty check
 *   3. write raw data FIRST
 *   4. buffer update placeholder
 *   5. pending marker placeholder
 *   6. reschedule loop
 *
 * Invariant: if any later step ever throws, raw data is already on disk.
 *
 * NOTE on step 1 — drain vs peek:
 *   BrainFlow exposes two reads:
 *     - get_current_board_data(n): returns the last n samples WITHOUT clearing
 *       the internal buffer (peek). Repeated calls return overlapping data.
 *     - get_board_data(): drains and returns all buffered samples.
 *   A lossless recorder must drain, otherwise every poll duplicates rows.
 *   We therefore implement "get current board data" as get_board_data().
 */
final class AcquisitionLoop implements Runnable {

    private static final String TAG = "AcquisitionLoop";

    /** How often we poll BrainFlow for new samples. 50 ms = 20 Hz poll rate,
     *  comfortably faster than the 125 Hz stream (Cyton+Daisy WiFi). */
    private static final long POLL_INTERVAL_MS  = 50L;

    /** How often to force BufferedWriter flush (seconds-scale durability). */
    private static final long FLUSH_INTERVAL_MS = 1000L;

    private final Handler handler;
    private final BoardShim boardShim;
    private final RawFileWriter rawWriter;
    private final int[] eegChannels;       // may be shorter than 16; padded with NaN
    private final int timestampChannel;    // -1 if unavailable
    private final int sampleIndexChannel;  // -1 if unavailable
    private final LoopCallbacks callbacks;

    private volatile boolean running;
    private long lastFlushMs;
    private long totalSamples;

    interface LoopCallbacks {
        /** Invoked on the acquisition thread when an unrecoverable error occurs. */
        void onFatalError(Throwable t);
        /** Invoked on the acquisition thread after each batch is written. */
        void onSamplesWritten(long totalSamples);
    }

    AcquisitionLoop(Handler handler,
                    BoardShim boardShim,
                    RawFileWriter rawWriter,
                    int[] eegChannels,
                    int timestampChannel,
                    int sampleIndexChannel,
                    LoopCallbacks callbacks) {
        this.handler = handler;
        this.boardShim = boardShim;
        this.rawWriter = rawWriter;
        this.eegChannels = eegChannels;
        this.timestampChannel = timestampChannel;
        this.sampleIndexChannel = sampleIndexChannel;
        this.callbacks = callbacks;
    }

    /** Starts the loop by posting the first iteration onto the HandlerThread. */
    void start() {
        running = true;
        lastFlushMs = SystemClock.elapsedRealtime();
        handler.post(this);
    }

    /** Stops the loop and removes any pending iterations from the queue. */
    void stop() {
        running = false;
        handler.removeCallbacks(this);
    }

    @Override
    public void run() {
        if (!running) return;

        try {
            // ---- 1. Get current board data (drain semantics; see class doc) ----
            double[][] data;
            try {
                data = boardShim.get_board_data();
            } catch (BrainFlowError e) {
                throw new IOException("BrainFlow read failed", e);
            }

            // ---- 2. Null / empty check ----
            if (data == null || data.length == 0 || data[0].length == 0) {
                scheduleNext();
                return;
            }
            final int nSamples = data[0].length;

            // ---- 3. Write raw data FIRST ----
            // Kept ahead of any buffer or marker logic so that even if those
            // later steps throw, the samples are already on disk.
            final long nowMs = System.currentTimeMillis();
            final double[] row = new double[16];

            for (int s = 0; s < nSamples; s++) {
                long ts = nowMs;
                if (timestampChannel >= 0 && timestampChannel < data.length) {
                    // BrainFlow timestamps: fractional seconds since epoch.
                    ts = (long) (data[timestampChannel][s] * 1000.0);
                }

                // sample_index handling:
                //   If BrainFlow exposes a package_num channel, we write its
                //   raw value. On Cyton this is an 8-bit counter that wraps
                //   at 255.
                //   FUTURE IMPROVEMENT: unwrap the 0..255 cycle into a
                //   monotonic 64-bit index (detect +256 rollover) and
                //   record packet drops as a quality metric.
                long sampleIndex;
                if (sampleIndexChannel >= 0 && sampleIndexChannel < data.length) {
                    sampleIndex = (long) data[sampleIndexChannel][s];
                } else {
                    sampleIndex = totalSamples + s;
                }

                for (int c = 0; c < 16; c++) {
                    if (c < eegChannels.length
                            && eegChannels[c] >= 0
                            && eegChannels[c] < data.length) {
                        row[c] = data[eegChannels[c]][s];
                    } else {
                        row[c] = Double.NaN;
                    }
                }
                rawWriter.writeSample(ts, sampleIndex, row);
            }
            totalSamples += nSamples;

            // Periodic flush (buffer -> OS; NOT fsync). The fsync happens on close.
            long now = SystemClock.elapsedRealtime();
            if (now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                rawWriter.flush();
                lastFlushMs = now;
            }

            // ---- 4. Buffer update placeholder ----
            // bufferUpdate(data);       // TODO Module 3 (live plot ring buffer)

            // ---- 5. Pending marker placeholder ----
            // drainPendingMarkers();    // TODO Module 2 (event markers)

            callbacks.onSamplesWritten(totalSamples);

        } catch (Throwable t) {
            Log.e(TAG, "Acquisition loop error", t);
            callbacks.onFatalError(t);
            running = false;
            return;
        }

        // ---- 6. Reschedule loop ----
        scheduleNext();
    }

    private void scheduleNext() {
        if (running) handler.postDelayed(this, POLL_INTERVAL_MS);
    }
}
