package com.example.findmyphonevoice;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {

    private TextView tvDot, tvStatus, tvEngine, tvAlarmFile, tvMusicFile;
    private Button btnStart, btnStop, btnStopMusic, btnAlarmSound, btnMusic, btnBattery, btnFullScreen;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (hasAllPermissions()) {
                    startVoiceService();
                } else {
                    Toast.makeText(this,
                            "Microphone and notification permissions are required.",
                            Toast.LENGTH_LONG).show();
                    render(VoiceFinderService.STATE_ERROR, "Permissions missing.");
                }
            });

    private final ActivityResultLauncher<String[]> alarmPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri ->
                    onPicked(uri, VoiceFinderService.KEY_ALARM_URI, VoiceFinderService.KEY_ALARM_NAME));

    private final ActivityResultLauncher<String[]> musicPicker =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), uri ->
                    onPicked(uri, VoiceFinderService.KEY_MUSIC_URI, VoiceFinderService.KEY_MUSIC_NAME));

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            render(intent.getIntExtra(VoiceFinderService.EXTRA_STATE, VoiceFinderService.STATE_STOPPED),
                    intent.getStringExtra(VoiceFinderService.EXTRA_MESSAGE));
            refreshEngineStatus();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvDot = findViewById(R.id.tvDot);
        tvStatus = findViewById(R.id.tvStatus);
        tvEngine = findViewById(R.id.tvEngine);
        tvAlarmFile = findViewById(R.id.tvAlarmFile);
        tvMusicFile = findViewById(R.id.tvMusicFile);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        btnStopMusic = findViewById(R.id.btnStopMusic);
        btnAlarmSound = findViewById(R.id.btnAlarmSound);
        btnMusic = findViewById(R.id.btnMusic);
        btnBattery = findViewById(R.id.btnBattery);
        btnFullScreen = findViewById(R.id.btnFullScreen);

        btnStart.setOnClickListener(v -> {
            if (hasAllPermissions()) {
                startVoiceService();
            } else {
                permissionLauncher.launch(requiredPermissions());
            }
        });

        btnStop.setOnClickListener(v -> stopService(new Intent(this, VoiceFinderService.class)));

        btnStopMusic.setOnClickListener(v -> startService(new Intent(this, VoiceFinderService.class)
                .setAction(VoiceFinderService.ACTION_STOP_MUSIC)));

        btnAlarmSound.setOnClickListener(v -> alarmPicker.launch(new String[]{"audio/*"}));
        btnMusic.setOnClickListener(v -> musicPicker.launch(new String[]{"audio/*"}));

        // Long-press = reset to default
        btnAlarmSound.setOnLongClickListener(v -> {
            clearPicked(VoiceFinderService.KEY_ALARM_URI, VoiceFinderService.KEY_ALARM_NAME);
            return true;
        });
        btnMusic.setOnLongClickListener(v -> {
            clearPicked(VoiceFinderService.KEY_MUSIC_URI, VoiceFinderService.KEY_MUSIC_NAME);
            return true;
        });

        btnBattery.setOnClickListener(v -> requestIgnoreBatteryOptimizations());

        btnFullScreen.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 34) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.parse("package:" + getPackageName())));
                } catch (ActivityNotFoundException e) {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                }
            }
        });

        refreshFileLabels();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ContextCompat.registerReceiver(this, statusReceiver,
                new IntentFilter(VoiceFinderService.ACTION_STATUS),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onStop() {
        try {
            unregisterReceiver(statusReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (VoiceFinderService.running) {
            render(VoiceFinderService.lastState, VoiceFinderService.lastMessage);
        } else {
            render(VoiceFinderService.STATE_STOPPED, "Offline");
        }
        refreshEngineStatus();
        refreshFileLabels();
        refreshBatteryButton();
        refreshFullScreenButton();
    }

    // ------------------------------------------------------------------ permissions / service

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS};
        }
        return new String[]{Manifest.permission.RECORD_AUDIO};
    }

    private boolean hasAllPermissions() {
        for (String p : requiredPermissions()) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        return true;
    }

    private void startVoiceService() {
        Intent i = new Intent(this, VoiceFinderService.class).setAction(VoiceFinderService.ACTION_START);
        ContextCompat.startForegroundService(this, i);
        render(VoiceFinderService.STATE_LOADING, "Initializing voice systems...");
    }

    // ------------------------------------------------------------------ file pickers

    private SharedPreferences settings() {
        return getSharedPreferences(VoiceFinderService.PREFS_SETTINGS, MODE_PRIVATE);
    }

    private void onPicked(Uri uri, String keyUri, String keyName) {
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
            // some providers don't support persistable grants; it may still work this session
        }
        settings().edit()
                .putString(keyUri, uri.toString())
                .putString(keyName, queryDisplayName(uri))
                .apply();
        refreshFileLabels();
    }

    private void clearPicked(String keyUri, String keyName) {
        String old = settings().getString(keyUri, null);
        if (old != null) {
            try {
                getContentResolver().releasePersistableUriPermission(Uri.parse(old),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
        }
        settings().edit().remove(keyUri).remove(keyName).apply();
        refreshFileLabels();
        Toast.makeText(this, "Reset.", Toast.LENGTH_SHORT).show();
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) return n;
            }
        } catch (Exception ignored) {
        }
        return "Selected file";
    }

    private void refreshFileLabels() {
        SharedPreferences s = settings();
        String alarm = s.getString(VoiceFinderService.KEY_ALARM_NAME, null);
        String music = s.getString(VoiceFinderService.KEY_MUSIC_NAME, null);
        tvAlarmFile.setText("Alarm: " + (alarm == null ? "system default" : alarm));
        tvMusicFile.setText("Music: " + (music == null ? "not selected" : music));
    }

    // ------------------------------------------------------------------ battery / full-screen settings

    private boolean isIgnoringBatteryOptimizations() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void refreshBatteryButton() {
        btnBattery.setVisibility(isIgnoringBatteryOptimizations() ? View.GONE : View.VISIBLE);
    }

    @android.annotation.SuppressLint("BatteryLife")
    private void requestIgnoreBatteryOptimizations() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this, "Couldn't open battery settings.", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void refreshFullScreenButton() {
        boolean needed = false;
        if (Build.VERSION.SDK_INT >= 34) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            needed = !nm.canUseFullScreenIntent();
        }
        btnFullScreen.setVisibility(needed ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------------ status UI

    private void render(int state, String message) {
        int color;
        switch (state) {
            case VoiceFinderService.STATE_LISTENING:
            case VoiceFinderService.STATE_LOADING:
                color = Color.parseColor("#00E5FF");
                break;
            case VoiceFinderService.STATE_MUSIC:
                color = Color.parseColor("#00E676");
                break;
            case VoiceFinderService.STATE_PAUSED:
                color = Color.parseColor("#FFB300");
                break;
            case VoiceFinderService.STATE_ALARM:
            case VoiceFinderService.STATE_ERROR:
                color = Color.parseColor("#FF1744");
                break;
            default:
                color = Color.parseColor("#9E9E9E");
        }
        tvDot.setTextColor(color);
        tvStatus.setText(message == null ? "" : message);

        boolean active = state != VoiceFinderService.STATE_STOPPED;
        btnStart.setEnabled(!active);
        btnStop.setEnabled(active);
        btnStopMusic.setVisibility(VoiceFinderService.musicPlaying && active ? View.VISIBLE : View.GONE);
    }

    private void refreshEngineStatus() {
        boolean bundled;
        try {
            String[] list = getAssets().list("model-en-us");
            bundled = list != null && list.length > 0;
        } catch (Exception e) {
            bundled = false;
        }

        String text;
        int color;
        if (!bundled || VoiceFinderService.modelStatus == VoiceFinderService.MODEL_MISSING) {
            text = "Voice engine: offline model NOT FOUND. Add it to assets/model-en-us (see SETUP.md).";
            color = Color.parseColor("#FF1744");
        } else if (VoiceFinderService.running && VoiceFinderService.modelStatus == VoiceFinderService.MODEL_READY) {
            text = "Voice engine: offline model READY (works without internet).";
            color = Color.parseColor("#00E5FF");
        } else if (VoiceFinderService.running && VoiceFinderService.modelStatus == VoiceFinderService.MODEL_LOADING) {
            text = "Voice engine: loading offline model...";
            color = Color.parseColor("#FFB300");
        } else {
            text = "Voice engine: offline model bundled. It loads when you start listening.";
            color = Color.parseColor("#BDBDBD");
        }
        tvEngine.setText(text);
        tvEngine.setTextColor(color);
    }
}
