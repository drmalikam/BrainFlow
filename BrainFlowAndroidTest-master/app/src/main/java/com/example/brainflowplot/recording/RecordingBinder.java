package com.example.brainflowplot.recording;

import android.os.Binder;

import androidx.lifecycle.LiveData;

/**
 * RecordingBinder
 *
 * The ONLY surface the UI is permitted to use when talking to the recording
 * service. It deliberately exposes:
 *   - a small command API (start / stop)
 *   - LiveData streams for state, elapsed time, samples written, last error
 *
 * It deliberately does NOT expose BoardShim, the HandlerThread, or the
 * RawFileWriter. This is the architectural firewall that replaces the old
 * DataActivity.boardShim static field pattern.
 */
public final class RecordingBinder extends Binder {

    private final EegRecordingService service;

    RecordingBinder(EegRecordingService service) {
        this.service = service;
    }

    public void startRecording() { service.requestStart(); }
    public void stopRecording()  { service.requestStop();  }

    public LiveData<RecordingState> getState()          { return service.getStateLive();     }
    public LiveData<Long>           getElapsedMs()      { return service.getElapsedLive();   }
    public LiveData<Long>           getSamplesWritten() { return service.getSamplesLive();   }
    public LiveData<String>         getLastError()      { return service.getLastErrorLive(); }
}
