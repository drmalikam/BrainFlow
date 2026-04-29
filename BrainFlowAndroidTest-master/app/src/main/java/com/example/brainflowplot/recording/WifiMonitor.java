package com.example.brainflowplot.recording;

/**
 * WifiMonitor
 *
 * Interface-only scaffold for Module 1. A future implementation will use
 * ConnectivityManager.NetworkCallback to observe WiFi availability and notify
 * the service to transition to ERROR (or attempt reconnect) without requiring
 * changes to EegRecordingService's public shape.
 *
 * Module 1 ships the {@link Noop} implementation so the service's lifecycle
 * contract (start / stop) is exercised from day one.
 */
public interface WifiMonitor {

    interface Listener {
        void onWifiLost();
        void onWifiRestored();
    }

    void start(Listener listener);
    void stop();

    /** Default no-op used by Module 1. */
    final class Noop implements WifiMonitor {
        @Override public void start(Listener listener) { /* intentionally empty */ }
        @Override public void stop() { /* intentionally empty */ }
    }
}
