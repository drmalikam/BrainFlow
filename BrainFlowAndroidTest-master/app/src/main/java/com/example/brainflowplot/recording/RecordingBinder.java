package com.example.brainflowplot.recording;

import android.os.Binder;

/**
 * RecordingBinder
 *
 * Exposes the EegRecordingService instance directly to the bound BridgeActivity
 * so the UI can trigger discovery, handle recording states, and observe
 * the real-time LiveData streams (Status and 16-Channel Signal Quality).
 */
public final class RecordingBinder extends Binder {

    private final EegRecordingService service;

    public RecordingBinder(EegRecordingService service) {
        this.service = service;
    }

    /**
     * Returns the bound service instance so the UI can call its public methods.
     *
     * @return The active EegRecordingService instance.
     */
    public EegRecordingService getService() {
        return service;
    }
}