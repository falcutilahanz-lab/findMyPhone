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

public class AlarmAlertActivity extends AppCompatActivity {

    private final BroadcastReceiver stoppedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            finish();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        showOverLockScreen();
        setContentView(R.layout.activity_alarm_alert);

        TextView tvAlert = findViewById(R.id.tvAlert);
        Button btnStop = findViewById(R.id.btnStopAlarm);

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

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                // Prevent accidental back dismissal while alarm rings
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
            finish();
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
