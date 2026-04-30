package com.example.brainflowplot.recording;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.util.Log;

import androidx.annotation.MainThread;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.example.brainflowplot.R;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import brainflow.BoardShim;
import brainflow.BrainFlowError;
import brainflow.BrainFlowInputParams;

/**
 * EegRecordingService — Module 1.
 *
 * A bound foreground service that owns BoardShim for the entire recording
 * session. All BrainFlow API calls and all file I/O happen on a dedicated
 * HandlerThread named "eeg-acquisition". The main thread never touches
 * BrainFlow or the file writer.
 *
 * Architectural firewall:
 *   - UI binds to RecordingBinder and gets LiveData + start/stop commands.
 *   - UI cannot reach BoardShim, the HandlerThread, or the file writer.
 *
 * Resilience:
 *   - Runs in the foreground with an ongoing notification so Android will
 *     not evict the process on screen-off / rotation / backgrounding.
 *   - On any fatal acquisition error the board session is released and the
 *     raw file is flushed + fsynced before the service goes to ERROR.
 *
 * API-level notes:
 *   - NotificationChannel is only created on Android O+ (API 26).
 *   - The typed startForeground(id, notification, type) overload is only
 *     invoked on Android Q+ (API 29); older devices use the untyped form.
 *   - No POST_NOTIFICATIONS runtime permission is requested here; the UI
 *     layer is responsible for requesting it on API 33+.
 *
 * Preference keys:
 *   R.string.ip_address_key  -> String   (IP of the WiFi Shield)
 *   R.string.ip_port_key     -> String   (port, parsed as int)
 *   R.string.board_id_key    -> String   (BrainFlow board id, parsed as int)
 */
public final class EegRecordingService extends Service
        implements AcquisitionLoop.LoopCallbacks {

    private static final String TAG = "EegRecordingService";

    private static final String NOTIF_CHANNEL_ID = "eeg_recording_channel";
    private static final int    NOTIF_ID         = 0x1E6;

    /** Name of the acquisition thread. Visible in logs and debugger. */
    private static final String ACQ_THREAD_NAME  = "eeg-acquisition";

    /**
     * Constant used when we need to refer to the "data sync" foreground type
     * without linking against ServiceInfo (which is API 29+). Value matches
     * {@link android.content.pm.ServiceInfo#FOREGROUND_SERVICE_TYPE_DATA_SYNC}.
     */
    private static final int FGS_TYPE_DATA_SYNC = 0x00000001;

    private final RecordingBinder binder = new RecordingBinder(this);

    // --- Acquisition thread plumbing ---
    private HandlerThread handlerThread;
    private Handler       acqHandler;
    private Handler       mainHandler;

    // --- Hardware + writer state — TOUCHED ONLY ON acqHandler ---
    private BoardShim       boardShim;
    private int             boardId;
    private int[]           eegChannels;
    private int             timestampChannel   = -1;
    private int             sampleIndexChannel = -1;
    private RawFileWriter   rawWriter;
    private AcquisitionLoop loop;
    private WifiMonitor     wifiMonitor = new WifiMonitor.Noop();

    // --- Observable state (safe to post from any thread) ---
    private final MutableLiveData<RecordingState> stateLive =
            new MutableLiveData<>(RecordingState.IDLE);
    private final MutableLiveData<Long>   elapsedLive   = new MutableLiveData<>(0L);
    private final MutableLiveData<Long>   samplesLive   = new MutableLiveData<>(0L);
    private final MutableLiveData<String> lastErrorLive = new MutableLiveData<>(null);

    private long sessionStartElapsedMs;

    // ======================================================================
    //  Service lifecycle
    // ======================================================================

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler   = new Handler(Looper.getMainLooper());
        handlerThread = new HandlerThread(ACQ_THREAD_NAME);
        handlerThread.start();
        acqHandler    = new Handler(handlerThread.getLooper());

        createNotificationChannelIfNeeded();
        Log.i(TAG, "Service created");
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        // Enter foreground IMMEDIATELY so Android cannot evict us between
        // startService() and the user actually calling requestStart().
        startForegroundSafely(buildNotification("EEG service ready", "Idle"));
        return START_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) { return binder; }

    @Override
    public void onDestroy() {
        Log.i(TAG, "Service destroying");
        // Queue the teardown, then ask the looper to finish its queue safely.
        // quitSafely() runs all non-delayed pending messages before exiting,
        // so the teardown we just posted is guaranteed to execute before the
        // thread dies.
        if (acqHandler != null) {
            acqHandler.post(new Runnable() {
                @Override public void run() { tearDownBoardInternal("service onDestroy"); }
            });
        }
        if (handlerThread != null) {
            handlerThread.quitSafely();
        }
        super.onDestroy();
    }

    // ======================================================================
    //  Public API (called from main thread via Binder)
    // ======================================================================

    @MainThread
    void requestStart() {
        postState(RecordingState.CONNECTING);
        acqHandler.post(new Runnable() {
            @Override public void run() { startInternal(); }
        });
    }

    @MainThread
    void requestStop() {
        postState(RecordingState.STOPPING);
        acqHandler.post(new Runnable() {
            @Override public void run() { stopInternal("user requested stop"); }
        });
    }

    LiveData<RecordingState> getStateLive()     { return stateLive;     }
    LiveData<Long>           getElapsedLive()   { return elapsedLive;   }
    LiveData<Long>           getSamplesLive()   { return samplesLive;   }
    LiveData<String>         getLastErrorLive() { return lastErrorLive; }

    // ======================================================================
    //  Acquisition-thread logic
    // ======================================================================

    private void startInternal() {
        if (boardShim != null) {
            Log.w(TAG, "startInternal called but a session is already active");
            return;
        }
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(this);

            // Preference key literals are resolved from R.string, so the
            // connection UI (which already writes these) stays the source
            // of truth. No hardcoded string keys here.
            String ip       = sp.getString(getString(R.string.ip_address_key), "");
            String portStr  = sp.getString(getString(R.string.ip_port_key),    "");
            String boardStr = sp.getString(getString(R.string.board_id_key),   "");

            if (ip == null || ip.trim().isEmpty()) {
                failAndError("Missing IP address in preferences");
                return;
            }
            int port;
            try {
                port = Integer.parseInt(portStr.trim());
            } catch (Exception e) {
                failAndError("Invalid/missing port: '" + portStr + "'");
                return;
            }
            try {
                boardId = Integer.parseInt(boardStr.trim());
            } catch (Exception e) {
                failAndError("Invalid/missing board_id: '" + boardStr + "'");
                return;
            }

            BrainFlowInputParams params = new BrainFlowInputParams();
            params.set_ip_address(ip.trim());
            params.set_ip_port(port);
            // Future: MAC address, serial number, etc. can be set here
            // without changing the service contract.

            boardShim = new BoardShim(boardId, params);
            boardShim.prepare_session();
            boardShim.start_stream();

            // Resolve channel indices for the configured board. These are
            // static BrainFlow queries that depend only on boardId.
            eegChannels = BoardShim.get_eeg_channels(boardId);
            try {
                timestampChannel = BoardShim.get_timestamp_channel(boardId);
            } catch (BrainFlowError e) {
                timestampChannel = -1;
            }
            try {
                sampleIndexChannel = BoardShim.get_package_num_channel(boardId);
            } catch (BrainFlowError e) {
                sampleIndexChannel = -1;
                Log.w(TAG, "package_num channel unavailable; using synthetic index");
            }

            File sessionDir = createSessionDir();
            File rawFile    = new File(sessionDir, "raw_eeg.csv");
            rawWriter = new RawFileWriter(rawFile);
            rawWriter.open(boardId);

            loop = new AcquisitionLoop(
                    acqHandler, boardShim, rawWriter,
                    eegChannels, timestampChannel, sampleIndexChannel, this);

            sessionStartElapsedMs = SystemClock.elapsedRealtime();
            postState(RecordingState.RECORDING);
            updateNotification("Recording", "Session: " + sessionDir.getName());
            loop.start();

            // Wire up (no-op in Module 1) so the service lifecycle of the
            // monitor is exercised today.
            wifiMonitor.start(new WifiMonitor.Listener() {
                @Override public void onWifiLost()     { /* future module */ }
                @Override public void onWifiRestored() { /* future module */ }
            });

            startElapsedTicker();

        } catch (Throwable t) {
            Log.e(TAG, "startInternal failed", t);
            fail("Start failed: " + t.getMessage());
            tearDownBoardInternal("start failure");
            postState(RecordingState.ERROR);
            updateNotification("EEG error", String.valueOf(t.getMessage()));
        }
    }

    private void stopInternal(String reason) {
        Log.i(TAG, "stopInternal: " + reason);
        try { if (loop != null) loop.stop(); }
        catch (Throwable t) { Log.w(TAG, "loop stop error", t); }

        tearDownBoardInternal(reason);
        postState(RecordingState.IDLE);
        updateNotification("EEG service ready", "Idle");
        stopForegroundCompat(/* removeNotification */ true);
        stopSelf();
    }

    /**
     * Releases every resource acquired by startInternal, in reverse order.
     * Safe to call repeatedly; each branch null-checks before acting.
     */
    private void tearDownBoardInternal(String reason) {
        try { if (wifiMonitor != null) wifiMonitor.stop(); }
        catch (Throwable t) { Log.w(TAG, "wifi monitor stop error", t); }

        if (boardShim != null) {
            try { boardShim.stop_stream(); }
            catch (Throwable t) { Log.w(TAG, "stop_stream err (" + reason + ")", t); }
            try { boardShim.release_session(); }
            catch (Throwable t) { Log.w(TAG, "release_session err (" + reason + ")", t); }
            boardShim = null;
        }
        if (rawWriter != null) {
            rawWriter.close();
            rawWriter = null;
        }
        loop = null;
    }

    // ======================================================================
    //  AcquisitionLoop.LoopCallbacks (invoked on acquisition thread)
    // ======================================================================

    @Override
    public void onFatalError(final Throwable t) {
        acqHandler.post(new Runnable() {
            @Override public void run() {
                fail("Acquisition error: " + t.getMessage());
                tearDownBoardInternal("fatal error");
                postState(RecordingState.ERROR);
                updateNotification("EEG error", String.valueOf(t.getMessage()));
                // Keep the (now non-ongoing) notification so the user can
                // see the error message even after the service drops FG.
                stopForegroundCompat(/* removeNotification */ false);
            }
        });
    }

    @Override
    public void onSamplesWritten(long totalSamples) {
        samplesLive.postValue(totalSamples);
    }

    // ======================================================================
    //  Helpers
    // ======================================================================

    private void postState(RecordingState s) { stateLive.postValue(s); }

    /** Logs + publishes an error to LiveData but does NOT change state. */
    private void fail(String msg) {
        Log.e(TAG, msg);
        lastErrorLive.postValue(msg);
    }

    /** Convenience: fail() + ERROR state + notification update. */
    private void failAndError(String msg) {
        fail(msg);
        postState(RecordingState.ERROR);
        updateNotification("EEG error", msg);
    }

    /** Updates elapsedMs LiveData once per 500 ms while RECORDING. */
    private void startElapsedTicker() {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (stateLive.getValue() == RecordingState.RECORDING) {
                    elapsedLive.setValue(
                            SystemClock.elapsedRealtime() - sessionStartElapsedMs);
                    mainHandler.postDelayed(this, 500L);
                }
            }
        });
    }

    /**
     * App-private external files dir. Does not require runtime permissions
     * on any supported API level. Compatible with a later SessionManager
     * that wants to treat each session as a self-contained directory.
     */
    private File createSessionDir() {
        File base = getExternalFilesDir(null);
        if (base == null) base = getFilesDir();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File dir = new File(base, "sessions/session_" + ts);
        if (!dir.exists()) //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        return dir;
    }

    // ---------- Notification + foreground-service compatibility ----------

    private void createNotificationChannelIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "EEG Recording",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Ongoing EEG acquisition");
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String title, String text) {
        return new NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
                .setContentTitle(title)
                .setContentText(text)
                // Replace with a proper app icon resource in production.
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    /**
     * Starts the service in the foreground. On Android Q+ we attach the
     * "dataSync" foreground-service type, which is mandatory on Android 14.
     * On older devices the typed overload does not exist, so we fall back
     * to the untyped startForeground(id, notification).
     */
    private void startForegroundSafely(Notification n) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Reflective-free call: the typed overload exists since API 29.
            startForeground(NOTIF_ID, n, FGS_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    /**
     * stopForeground(boolean) was deprecated in API 33 in favor of
     * stopForeground(int). ServiceCompat handles the branching for us.
     */
    private void stopForegroundCompat(boolean removeNotification) {
        int flags = removeNotification
                ? ServiceCompat.STOP_FOREGROUND_REMOVE
                : ServiceCompat.STOP_FOREGROUND_DETACH;
        ServiceCompat.stopForeground(this, flags);
    }

    private void updateNotification(String title, String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, text));
    }
}
