package com.example.brainflowplot;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.navigation.NavController;
import androidx.navigation.Navigation;
import androidx.navigation.ui.NavigationUI;
import com.example.brainflowplot.recording.EegRecordingService;
import com.example.brainflowplot.recording.RecordingBinder;
import com.example.brainflowplot.recording.RecordingState;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class BridgeActivity extends AppCompatActivity {

    private RecordingState currentState = RecordingState.NOT_FOUND;
    private int sessionSequence = 1;
    private EegRecordingService service;
    private boolean isBound = false;

    // UI
    private TextView tvStatus;
    private Button btnRefresh, btnRecord, btnPause, btnStop;
    private EditText etSessionId;
    private Spinner spinnerDrive;
    private LinearLayout layoutQuality;
    private View[] qualityBlocks = new View[16];

    private final int[] colors = { Color.BLUE, Color.YELLOW, Color.RED, Color.MAGENTA, Color.GREEN, Color.CYAN, Color.GRAY, Color.WHITE };

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName className, IBinder binder) {
            RecordingBinder b = (RecordingBinder) binder;
            service = b.getService();
            isBound = true;

            // Observe State
            service.getStateLive().observe(BridgeActivity.this, BridgeActivity.this::updateState);
            // Observe Quality
            service.getQualityLive().observe(BridgeActivity.this, BridgeActivity.this::updateQualityBlocks);

            attemptDiscovery(); // Try connecting on startup
        }
        @Override
        public void onServiceDisconnected(ComponentName arg0) { isBound = false; }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_bridge);

        tvStatus = findViewById(R.id.tvStatus);
        btnRefresh = findViewById(R.id.btnRefresh);
        btnRecord = findViewById(R.id.btnRecord);
        btnPause = findViewById(R.id.btnPause);
        btnStop = findViewById(R.id.btnStop);
        etSessionId = findViewById(R.id.etSessionId);
        spinnerDrive = findViewById(R.id.spinnerDrive);
        layoutQuality = findViewById(R.id.layoutQualityIndicators);

        setupDriveSpinner();
        setupQualityBlocks();
        setupButtons();
        setupVisualizations();
        updateSessionIdText();

        Intent intent = new Intent(this, EegRecordingService.class);
        startService(intent);
        bindService(intent, connection, Context.BIND_AUTO_CREATE);
    }

    private void setupVisualizations() {
        BottomNavigationView navView = findViewById(R.id.nav_view);
        NavController navController = Navigation.findNavController(this, R.id.nav_host_fragment);
        NavigationUI.setupWithNavController(navView, navController);
    }

    private void setupDriveSpinner() {
        File[] dirs = getExternalFilesDirs(null);
        List<String> paths = new ArrayList<>();
        for (File f : dirs) if (f != null) paths.add(f.getAbsolutePath());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, paths);
        spinnerDrive.setAdapter(adapter);
    }

    private void setupQualityBlocks() {
        for (int i = 0; i < 16; i++) {
            TextView block = new TextView(this);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f);
            params.setMargins(2, 0, 2, 0);
            block.setLayoutParams(params);
            block.setBackgroundColor(colors[i % colors.length]);
            block.setText(String.valueOf(i+1));
            block.setTextColor(Color.BLACK);
            block.setTextSize(10f);
            block.setGravity(android.view.Gravity.CENTER);
            layoutQuality.addView(block);
            qualityBlocks[i] = block;
        }
    }

    private void setupButtons() {
        btnRefresh.setOnClickListener(v -> attemptDiscovery());
        btnRecord.setOnClickListener(v -> { if (isBound) service.startRecording(etSessionId.getText().toString(), spinnerDrive.getSelectedItem().toString()); });
        btnPause.setOnClickListener(v -> {
            if (!isBound) return;
            if (currentState == RecordingState.RECORDING) service.pauseRecording();
            else if (currentState == RecordingState.PAUSED) service.resumeRecording();
        });
        btnStop.setOnClickListener(v -> {
            if (!isBound) return;
            service.stopRecording();
            sessionSequence++;
            updateSessionIdText();
        });
    }

    private void attemptDiscovery() {
        if (!isBound) return;
        tvStatus.setText("STATUS: DISCOVERING...");
        // In a real implementation, you loop 3 times here. The service discoverAndConnect handles the actual shim logic.
        service.discoverAndConnect();
    }

    private void updateState(RecordingState newState) {
        currentState = newState;
        tvStatus.setText("STATUS: " + newState.name());

        btnRecord.setEnabled(newState == RecordingState.STREAMING);
        btnPause.setEnabled(newState == RecordingState.RECORDING || newState == RecordingState.PAUSED);
        btnStop.setEnabled(newState == RecordingState.RECORDING || newState == RecordingState.PAUSED);

        btnRecord.setAlpha(btnRecord.isEnabled() ? 1.0f : 0.5f);
        btnPause.setAlpha(btnPause.isEnabled() ? 1.0f : 0.5f);
        btnStop.setAlpha(btnStop.isEnabled() ? 1.0f : 0.5f);

        btnPause.setText(newState == RecordingState.PAUSED ? "RESUME" : "PAUSE");

        switch (newState) {
            case NOT_FOUND: tvStatus.setTextColor(Color.RED); break;
            case STREAMING: tvStatus.setTextColor(Color.GREEN); break;
            case RECORDING: tvStatus.setTextColor(Color.YELLOW); break;
            case PAUSED: tvStatus.setTextColor(Color.LTGRAY); break;
        }
    }

    private void updateQualityBlocks(double[] percentages) {
        for (int i = 0; i < 16; i++) {
            // E.g. Dim the block alpha based on quality (100% = 1.0f opacity, 0% = 0.2f opacity)
            float alpha = (float) Math.max(0.2, percentages[i] / 100.0);
            qualityBlocks[i].setAlpha(alpha);
        }
    }

    private void updateSessionIdText() {
        etSessionId.setText(String.format(Locale.US, "Session_%02d", sessionSequence));
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (isBound) unbindService(connection);
    }
}