package com.example.findmyphonevoice;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowManager;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.widget.Button;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

/**
 * Lumalabas kahit naka-lock ang screen. Ang malaking button ang nagpapahinto
 * ng alarm, vibration, at nagre-restore ng dating STREAM_ALARM volume (ginagawa ng service).
 */
public class AlarmAlertActivity extends AppCompatActivity {

    private final BroadcastReceiver stoppedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            finish(); // na-stop na ang alarm (hal. sa notification), isara ang screen
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        showOverLockScreen();
        setContentView(R.layout.activity_alarm_alert);

        TextView tvAlert = findViewById(R.id.tvAlert);
        Button btnStop = findViewById(R.id.btnStopAlarm);

        // Blinking visual alert
        AlphaAnimation blink = new AlphaAnimation(1f, 0.15f);
        blink.setDuration(500);
        blink.setRepeatMode(Animation.REVERSE);
        blink.setRepeatCount(Animation.INFINITE);
        tvAlert.startAnimation(blink);

        btnStop.setOnClickListener(v -> {
            startService(new Intent(this, VoiceFinderService.class)
                    .setAction(VoiceFinderService.ACTION_STOP_ALARM));
            finish();
        });

        // Huwag payagang i-back lang palabas; dapat pindutin ang STOP button.
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                // sinasadyang walang laman
            }
        });

        ContextCompat.registerReceiver(this, stoppedReceiver,
                new IntentFilter(VoiceFinderService.ACTION_ALARM_STOPPED),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!VoiceFinderService.alarmRinging) {
            finish(); // walang tumutunog na alarm, hindi na kailangan ang screen na ito
        }
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(stoppedReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                    | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
}
