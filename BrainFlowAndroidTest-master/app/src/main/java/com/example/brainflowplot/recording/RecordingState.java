package com.example.brainflowplot.recording;

/**
 * RecordingState
 *
 * Exhaustive enumeration of states surfaced by EegRecordingService to the UI.
 * Module 1 uses IDLE, CONNECTING, RECORDING, STOPPING, and ERROR. PAUSED is
 * reserved for a later module (event-marker aware pause) and intentionally
 * declared now to keep the observable contract stable across modules.
 */
public enum RecordingState {
    IDLE,
    CONNECTING,
    RECORDING,
    PAUSED,      // reserved for Module 2+; not emitted by Module 1
    STOPPING,
    ERROR
}
