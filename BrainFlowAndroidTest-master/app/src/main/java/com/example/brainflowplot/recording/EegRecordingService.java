package com.example.brainflowplot.recording;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import java.io.File;
import brainflow.BoardShim;
import brainflow.BrainFlowError;
import brainflow.BrainFlowInputParams;

public final class EegRecordingService extends Service implements AcquisitionLoop.LoopCallbacks {

    private final RecordingBinder binder = new RecordingBinder(this);
    private HandlerThread handlerThread;
    private Handler acqHandler;
    private BoardShim boardShim;
    private RawFileWriter rawWriter;
    private AcquisitionLoop loop;

    private final MutableLiveData<RecordingState> stateLive = new MutableLiveData<>(RecordingState.NOT_FOUND);
    private final MutableLiveData<double[]> qualityLive = new MutableLiveData<>(new double[16]);

    @Override
    public void onCreate() {
        super.onCreate();
        handlerThread = new HandlerThread("eeg-acquisition");
        handlerThread.start();
        acqHandler = new Handler(handlerThread.getLooper());
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) { return binder; }

    // --- API Exposed to BridgeActivity ---

    public void discoverAndConnect() {
        acqHandler.post(() -> {
            try {
                // Hardcoded params for WiFi module
                BrainFlowInputParams params = new BrainFlowInputParams();
                params.ip_protocol = 0;
                boardShim = new BoardShim(6, params); // 6 = Cyton Daisy WiFi
                boardShim.prepare_session();
                boardShim.start_stream();
                stateLive.postValue(RecordingState.STREAMING);

                // Start a dummy loop just to drain the board while streaming (not recording yet)
                loop = new AcquisitionLoop(acqHandler, boardShim, null, BoardShim.get_eeg_channels(6), -1, -1, this);
                loop.setPaused(true); // Don't write to disk
                loop.start();
            } catch (Exception e) {
                stateLive.postValue(RecordingState.NOT_FOUND);
            }
        });
    }

    public void startRecording(String sessionId, String drivePath) {
        acqHandler.post(() -> {
            try {
                if (loop != null) loop.stop(); // Stop dummy loop

                File sessionDir = new File(drivePath, sessionId);
                File rawFile = new File(sessionDir, "raw_eeg.csv");

                rawWriter = new RawFileWriter(rawFile);
                rawWriter.open(6);

                loop = new AcquisitionLoop(acqHandler, boardShim, rawWriter, BoardShim.get_eeg_channels(6), -1, -1, this);
                loop.start();
                stateLive.postValue(RecordingState.RECORDING);
            } catch (Exception e) {
                Log.e("Service", "Start Record Error", e);
            }
        });
    }

    public void pauseRecording() {
        acqHandler.post(() -> {
            if (loop != null) loop.setPaused(true);
            stateLive.postValue(RecordingState.PAUSED);
        });
    }

    public void resumeRecording() {
        acqHandler.post(() -> {
            if (loop != null) loop.setPaused(false);
            stateLive.postValue(com.example.brainflowplot.RecordingState.RECORDING);
        });
    }

    public void stopRecording() {
        acqHandler.post(() -> {
            try {
                if (loop != null) {
                    loop.setPaused(true);
                    loop.stop();
                }

                if (rawWriter != null) {
                    rawWriter.close();
                    rawWriter = null;
                }

                stateLive.postValue(RecordingState.STREAMING);

                // Restart dummy loop to keep visualization alive
                // Wrapped in try-catch to satisfy the BrainFlowError checked exception
                loop = new AcquisitionLoop(acqHandler, boardShim, null, BoardShim.get_eeg_channels(6), -1, -1, this);
                loop.setPaused(true);
                loop.start();

            } catch (BrainFlowError e) {
                Log.e("Service", "Failed to restart dummy loop on stop", e);
                stateLive.postValue(com.example.brainflowplot.RecordingState.ERROR);
            } catch (Exception e) {
                Log.e("Service", "General error during stop process", e);
                stateLive.postValue(com.example.brainflowplot.RecordingState.ERROR);
            }
        });
    }

    // --- Callbacks ---
    @Override public void onFatalError(Throwable t) { stateLive.postValue(RecordingState.ERROR); }
    @Override public void onSamplesWritten(long totalSamples) {}
    @Override public void onQualityUpdated(double[] quality) { qualityLive.postValue(quality); }

    public LiveData<RecordingState> getStateLive() { return stateLive; }
    public LiveData<double[]> getQualityLive() { return qualityLive; }
}