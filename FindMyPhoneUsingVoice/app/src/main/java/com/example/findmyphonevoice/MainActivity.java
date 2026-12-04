package com.example.findmyphonevoice;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.speech.SpeechRecognizer;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

public class MainActivity extends AppCompatActivity {

    private TextView tvDot, tvStatus, tvOffline;
    private Button btnStart, btnStop, btnOfflinePack, btnFullScreen;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (hasAllPermissions()) {
                    startVoiceService();
                } else {
                    Toast.makeText(this,
                            "Kailangan ang Microphone at Notification permission para gumana.",
                            Toast.LENGTH_LONG).show();
                    render(VoiceFinderService.STATE_ERROR, "Kulang ang permissions");
                }
            });

    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            render(intent.getIntExtra(VoiceFinderService.EXTRA_STATE, VoiceFinderService.STATE_STOPPED),
                    intent.getStringExtra(VoiceFinderService.EXTRA_MESSAGE));
            refreshOfflineStatus();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvDot = findViewById(R.id.tvDot);
        tvStatus = findViewById(R.id.tvStatus);
        tvOffline = findViewById(R.id.tvOffline);
        btnStart = findViewById(R.id.btnStart);
        btnStop = findViewById(R.id.btnStop);
        btnOfflinePack = findViewById(R.id.btnOfflinePack);
        btnFullScreen = findViewById(R.id.btnFullScreen);

        btnStart.setOnClickListener(v -> {
            if (hasAllPermissions()) {
                startVoiceService();
            } else {
                permissionLauncher.launch(requiredPermissions());
            }
        });

        btnStop.setOnClickListener(v ->
                stopService(new Intent(this, VoiceFinderService.class)));

        btnOfflinePack.setOnClickListener(v -> showOfflinePackDialog());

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
            render(VoiceFinderService.STATE_STOPPED, "Naka-stop");
        }
        refreshOfflineStatus();
        refreshFullScreenButton();
    }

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
        render(VoiceFinderService.STATE_COOLDOWN, "Nagsisimula...");
    }

    private void render(int state, String message) {
        int color;
        switch (state) {
            case VoiceFinderService.STATE_LISTENING:
            case VoiceFinderService.STATE_COOLDOWN:
                color = Color.parseColor("#00C853");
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
    }

    private void refreshOfflineStatus() {
        String text;
        int color;
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            text = "Offline readiness: WALANG speech recognition service sa device na ito";
            color = Color.parseColor("#FF1744");
        } else if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            text = "Offline readiness: HANDA (on-device recognizer available)";
            color = Color.parseColor("#00C853");
        } else if (VoiceFinderService.lastOffline == VoiceFinderService.OFFLINE_MISSING) {
            text = "Offline readiness: KULANG ang offline speech pack. I-download ito.";
            color = Color.parseColor("#FF1744");
        } else if (VoiceFinderService.lastOffline == VoiceFinderService.OFFLINE_READY) {
            text = "Offline readiness: HANDA";
            color = Color.parseColor("#00C853");
        } else {
            text = "Offline readiness: Hindi pa matiyak. I-start para ma-test; kung may error, i-download ang offline pack.";
            color = Color.parseColor("#FFB300");
        }
        tvOffline.setText(text);
        tvOffline.setTextColor(color);
    }

    private void refreshFullScreenButton() {
        boolean needed = false;
        if (Build.VERSION.SDK_INT >= 34) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            needed = !nm.canUseFullScreenIntent();
        }
        btnFullScreen.setVisibility(needed ? android.view.View.VISIBLE : android.view.View.GONE);
    }

    private void showOfflinePackDialog() {
        new AlertDialog.Builder(this)
                .setTitle("I-download ang Offline Speech Pack")
                .setMessage("1. Buksan ang Settings > Google > Settings for Google apps > "
                        + "Search, Assistant & Voice > Voice > Offline speech recognition.\n\n"
                        + "2. I-download ang English (US) (at Filipino kung meron).\n\n"
                        + "3. Bumalik dito at pindutin ang START.\n\n"
                        + "Maaaring iba ang pangalan ng menu depende sa brand at Android version. "
                        + "Gawin ito habang may internet; pagkatapos ay offline na ang recognition.")
                .setPositiveButton("Buksan ang Settings", (d, w) -> openVoiceSettings())
                .setNegativeButton("Sara", null)
                .show();
    }

    private void openVoiceSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, "Hindi mabuksan ang Settings.", Toast.LENGTH_LONG).show();
            }
        }
    }
}
