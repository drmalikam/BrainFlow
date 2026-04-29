package com.example.brainflowplot;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.preference.PreferenceManager;

import brainflow.BoardShim;
import brainflow.BrainFlowInputParams;

public class DataActivity extends AppCompatActivity {

    public static BoardShim boardShim = null;
    public static int samplingRate = 0;
    public static int[] channels = null;
    public static final int[] colors = {
            Color.BLUE, Color.YELLOW, Color.RED, Color.MAGENTA,
            Color.GREEN, Color.CYAN, Color.GRAY, Color.BLACK
    };

    private boolean sessionStarted = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Safe debug UI: no fragments, no navigation
        setContentView(R.layout.activity_data);

        com.google.android.material.bottomnavigation.BottomNavigationView navView = findViewById(R.id.nav_view);

        androidx.navigation.NavController navController =
                androidx.navigation.Navigation.findNavController(this, R.id.nav_host_fragment);

        androidx.navigation.ui.NavigationUI.setupWithNavController(navView, navController);
    }

    @Override
    protected void onResume() {
        super.onResume();

        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);

        int boardId = -1;
        try {
            String boardIdStr = prefs.getString(getString(R.string.board_id_key), "-1");
            if (boardIdStr != null && !boardIdStr.trim().isEmpty()) {
                boardId = Integer.parseInt(boardIdStr.trim());
            }
        } catch (Exception e) {
            Log.e(getString(R.string.log_tag), "Invalid board id", e);
        }

        String ipAddr = prefs.getString(getString(R.string.ip_address_key), "");
        if (ipAddr == null) {
            ipAddr = "";
        }
        ipAddr = ipAddr.trim();

        int ipPort = 0;
        try {
            String portStr = prefs.getString(getString(R.string.ip_port_key), "0");
            if (portStr != null && !portStr.trim().isEmpty()) {
                ipPort = Integer.parseInt(portStr.trim());
            }
        } catch (Exception e) {
            Log.e(getString(R.string.log_tag), "Invalid IP port", e);
        }

        try {
            BrainFlowInputParams params = new BrainFlowInputParams();
            params.ip_address = ipAddr;
            params.ip_port = ipPort;
            params.ip_protocol = 0; // TCP for WiFi shield

            BoardShim.enable_dev_board_logger();

            Log.d(getString(R.string.log_tag),
                    "Trying BrainFlow connection. boardId=" + boardId +
                            ", ip=" + ipAddr +
                            ", port=" + ipPort);

            boardShim = new BoardShim(boardId, params);
            boardShim.prepare_session();
            boardShim.start_stream();

            samplingRate = BoardShim.get_sampling_rate(boardId);
            channels = BoardShim.get_exg_channels(boardId);

            sessionStarted = true;

            Toast.makeText(this, "Connected successfully", Toast.LENGTH_LONG).show();

        } catch (Throwable e) {
            Log.e(getString(R.string.log_tag), "BrainFlow init failed", e);

            boardShim = null;
            channels = null;
            samplingRate = 0;
            sessionStarted = false;

            String errorMessage = e.getMessage();
            if (errorMessage == null || errorMessage.trim().isEmpty()) {
                errorMessage = "Unknown BrainFlow error";
            }

            Toast.makeText(
                    this,
                    "Connection failed: " + errorMessage,
                    Toast.LENGTH_LONG
            ).show();

            Intent intent = new Intent(this, SettingsActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
        }
    }

    @Override
    protected void onPause() {
        try {
            if (boardShim != null && sessionStarted) {
                try {
                    boardShim.stop_stream();
                } catch (Throwable e) {
                    Log.e(getString(R.string.log_tag), "Failed to stop stream", e);
                }

                try {
                    boardShim.release_session();
                } catch (Throwable e) {
                    Log.e(getString(R.string.log_tag), "Failed to release session", e);
                }
            }
        } catch (Throwable e) {
            Log.e(getString(R.string.log_tag), "Cleanup failed", e);
        }

        boardShim = null;
        channels = null;
        samplingRate = 0;
        sessionStarted = false;

        super.onPause();
    }
}