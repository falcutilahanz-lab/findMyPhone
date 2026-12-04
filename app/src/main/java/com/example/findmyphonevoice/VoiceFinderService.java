package com.example.findmyphonevoice;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import java.util.ArrayList;
import java.util.Locale;

public class VoiceFinderService extends Service {

    private static final String TAG = "VoiceFinderService";
    private static final String PKG = "com.example.findmyphonevoice";

    public static final String ACTION_START = PKG + ".ACTION_START";
    public static final String ACTION_STOP = PKG + ".ACTION_STOP";
    public static final String ACTION_STOP_ALARM = PKG + ".ACTION_STOP_ALARM";
    public static final String ACTION_STATUS = PKG + ".STATUS";
    public static final String ACTION_ALARM_STOPPED = PKG + ".ALARM_STOPPED";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MESSAGE = "message";

    public static final int STATE_STOPPED = 0;
    public static final int STATE_LISTENING = 1;
    public static final int STATE_COOLDOWN = 2;
    public static final int STATE_PAUSED = 3;
    public static final int STATE_ALARM = 4;
    public static final int STATE_ERROR = 5;

    public static final int OFFLINE_UNKNOWN = 0;
    public static final int OFFLINE_READY = 1;
    public static final int OFFLINE_MISSING = 2;

    public static volatile boolean running = false;
    public static volatile boolean alarmRinging = false;
    public static volatile int lastState = STATE_STOPPED;
    public static volatile String lastMessage = "Naka-stop";
    public static volatile int lastOffline = OFFLINE_UNKNOWN;

    private static final String[] TRIGGER_PHRASES = {
            "jarvis alarm", "jarvis",
            "find my phone", "where is my phone", "where's my phone", "locate my phone",
            "hanapin ang phone", "hanapin ang cellphone"
    };
    private static final String RECOGNITION_LANGUAGE = "en-US";

    private static final long COOLDOWN_MS = 1500;
    private static final long ERROR_COOLDOWN_MS = 15000;
    private static final long PAUSE_RECHECK_MS = 15000;
    private static final int LOW_BATTERY_PERCENT = 20;

    private static final int NOTIF_ID_SERVICE = 1001;
    private static final int NOTIF_ID_ALERT = 1002;
    private static final String CH_SERVICE = "voice_finder_service";
    private static final String CH_ALERT = "voice_finder_alert";

    private static final String PREFS = "alarm_state";
    private static final String KEY_HAS_SAVED = "has_saved_volume";
    private static final String KEY_SAVED_VOLUME = "saved_alarm_volume";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioManager audioManager;
    private SpeechRecognizer recognizer;
    private MediaPlayer player;
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;

    private boolean alarmActive = false;
    private int lastNotifGroup = STATE_LISTENING;

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannels();
        restoreAlarmVolume();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_STOP_ALARM.equals(action)) {
            if (running) {
                stopAlarm(true);
            } else {
                stopAlarm(false);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        try {
            Notification n = buildServiceNotification("Nakikinig para sa \"jarvis alarm\"");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID_SERVICE, n);
            }
        } catch (Exception e) {
            Log.e(TAG, "Hindi makapag-start ng foreground service", e);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!running) {
            running = true;
            lastNotifGroup = STATE_LISTENING;
            publish(STATE_COOLDOWN, "Nagsisimula...");
            handler.removeCallbacks(cycle);
            handler.post(cycle);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        destroyRecognizer();
        stopAlarm(false);
        lastState = STATE_STOPPED;
        lastMessage = "Naka-stop";
        Intent i = new Intent(ACTION_STATUS).setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, STATE_STOPPED);
        i.putExtra(EXTRA_MESSAGE, "Naka-stop");
        sendBroadcast(i);
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private final Runnable cycle = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (alarmActive) {
                handler.postDelayed(this, PAUSE_RECHECK_MS);
                return;
            }
            String reason = pauseReason();
            if (reason != null) {
                destroyRecognizer();
                publish(STATE_PAUSED, reason);
                handler.postDelayed(this, PAUSE_RECHECK_MS);
                return;
            }
            startListening();
        }
    };

    private void scheduleNext(long delayMs) {
        if (!running || alarmActive) return;
        publish(STATE_COOLDOWN, "Pahinga sandali (tipid-baterya)");
        handler.removeCallbacks(cycle);
        handler.postDelayed(cycle, delayMs);
    }

    private String pauseReason() {
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b != null) {
            int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (level >= 0 && scale > 0) {
                int pct = level * 100 / scale;
                if (pct < LOW_BATTERY_PERCENT && !charging) {
                    return "Naka-pause: mababa ang baterya (" + pct + "%)";
                }
            }
        }
        int mode = audioManager.getMode();
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_RINGTONE) {
            return "Naka-pause: may active call";
        }
        if (audioManager.isMusicActive()) {
            return "Naka-pause: may nagpe-play na media";
        }
        return null;
    }

    private void startListening() {
        try {
            if (recognizer == null) {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                    publish(STATE_ERROR, "Walang speech recognition service sa device na ito");
                    handler.postDelayed(cycle, ERROR_COOLDOWN_MS);
                    return;
                }
                recognizer = createRecognizer();
                recognizer.setRecognitionListener(listener);
            }

            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, RECOGNITION_LANGUAGE);
            i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            recognizer.startListening(i);
        } catch (Exception e) {
            Log.e(TAG, "startListening failed", e);
            destroyRecognizer();
            publish(STATE_ERROR, "Error sa speech recognizer, susubukan ulit...");
            handler.postDelayed(cycle, ERROR_COOLDOWN_MS);
        }
    }

    private SpeechRecognizer createRecognizer() {
        if (Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            lastOffline = OFFLINE_READY;
            return SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
        }
        return SpeechRecognizer.createSpeechRecognizer(this);
    }

    private void destroyRecognizer() {
        if (recognizer != null) {
            try {
                recognizer.cancel();
                recognizer.destroy();
            } catch (Exception ignored) {
            }
            recognizer = null;
        }
    }

    private boolean matchesTrigger(Bundle bundle) {
        if (bundle == null) return false;
        ArrayList<String> list = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (list == null) return false;
        for (String s : list) {
            if (s == null) continue;
            String norm = s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N} ]", " ").trim();
            for (String phrase : TRIGGER_PHRASES) {
                if (norm.contains(phrase)) return true;
            }
        }
        return false;
    }

    private final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle params) {
            if (running && !alarmActive) publish(STATE_LISTENING, "Nakikinig... sabihin: \"Jarvis alarm\"");
        }
        @Override public void onBeginningOfSpeech() { }
        @Override public void onRmsChanged(float rmsdB) { }
        @Override public void onBufferReceived(byte[] buffer) { }
        @Override public void onEndOfSpeech() { }
        @Override public void onEvent(int eventType, Bundle params) { }

        @Override
        public void onPartialResults(Bundle partialResults) {
            if (running && !alarmActive && matchesTrigger(partialResults)) triggerAlarm();
        }

        @Override
        public void onResults(Bundle results) {
            if (!running || alarmActive) return;
            if (matchesTrigger(results)) {
                triggerAlarm();
            } else {
                scheduleNext(COOLDOWN_MS);
            }
        }

        @Override
        public void onError(int error) {
            if (!running || alarmActive) return;
            long delay = COOLDOWN_MS;
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    destroyRecognizer();
                    delay = 3000;
                    break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    publish(STATE_ERROR, "Walang RECORD_AUDIO permission");
                    stopSelf();
                    return;
                case 12:
                case 13:
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                case SpeechRecognizer.ERROR_SERVER:
                    lastOffline = OFFLINE_MISSING;
                    destroyRecognizer();
                    publish(STATE_ERROR, "Kailangan ng Offline Speech pack (i-download sa Settings)");
                    handler.removeCallbacks(cycle);
                    handler.postDelayed(cycle, ERROR_COOLDOWN_MS);
                    return;
                default:
                    destroyRecognizer();
                    delay = 5000;
                    break;
            }
            scheduleNext(delay);
        }
    };

    private void triggerAlarm() {
        if (alarmActive) return;
        alarmActive = true;
        alarmRinging = true;
        handler.removeCallbacks(cycle);
        destroyRecognizer();
        publish(STATE_ALARM, "ALARM! Hinahanap ang phone...");

        saveAndMaximizeAlarmVolume();
        startAlarmSound();
        startVibration();
        wakeScreen();
        launchAlertScreen();
    }

    private void saveAndMaximizeAlarmVolume() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_HAS_SAVED, false)) {
                prefs.edit()
                        .putInt(KEY_SAVED_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
                        .putBoolean(KEY_HAS_SAVED, true)
                        .commit();
            }
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM,
                    audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        } catch (Exception e) {
            Log.e(TAG, "Hindi ma-set ang alarm volume", e);
        }
    }

    private void restoreAlarmVolume() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (prefs.getBoolean(KEY_HAS_SAVED, false)) {
                int saved = prefs.getInt(KEY_SAVED_VOLUME, -1);
                if (saved >= 0) audioManager.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0);
                prefs.edit().clear().commit();
            }
        } catch (Exception e) {
            Log.e(TAG, "Hindi maibalik ang alarm volume", e);
        }
    }

    private void startAlarmSound() {
        int[] types = {RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE,
                RingtoneManager.TYPE_NOTIFICATION};
        for (int type : types) {
            Uri uri = RingtoneManager.getDefaultUri(type);
            if (uri == null) continue;
            MediaPlayer mp = new MediaPlayer();
            try {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build());
                mp.setDataSource(this, uri);
                mp.setLooping(true);
                mp.prepare();
                mp.start();
                player = mp;
                return;
            } catch (Exception e) {
                Log.w(TAG, "Hindi mapatugtog ang sound type " + type, e);
                try { mp.release(); } catch (Exception ignored) { }
            }
        }
        Log.e(TAG, "Walang mapatugtog na alarm sound");
    }

    @SuppressWarnings("deprecation")
    private void startVibration() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) return;
            long[] pattern = {0, 800, 400, 800, 400};
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, 0),
                        new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build());
            } else {
                vibrator.vibrate(pattern, 0);
            }
        } catch (Exception e) {
            Log.e(TAG, "Vibration error", e);
        }
    }

    @SuppressWarnings("deprecation")
    private void wakeScreen() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP
                    | PowerManager.ON_AFTER_RELEASE, "FindMyPhone:alarm");
            wakeLock.acquire(60_000);
        } catch (Exception e) {
            Log.e(TAG, "WakeLock error", e);
        }
    }

    private void launchAlertScreen() {
        Intent alert = new Intent(this, AlarmAlertActivity.class);
        alert.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
        PendingIntent pi = PendingIntent.getActivity(this, 2, alert,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new NotificationCompat.Builder(this, CH_ALERT)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("ALARM: Hanapin ang phone!")
                .setContentText("I-tap para buksan at patayin ang alarm")
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .build();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID_ALERT, n);

        try {
            startActivity(alert);
        } catch (Exception e) {
            Log.w(TAG, "Direct activity launch blocked, umaasa sa full-screen notification");
        }
    }

    private void stopAlarm(boolean resume) {
        boolean wasActive = alarmActive;
        alarmActive = false;
        alarmRinging = false;

        if (player != null) {
            try {
                if (player.isPlaying()) player.stop();
            } catch (Exception ignored) { }
            try { player.release(); } catch (Exception ignored) { }
            player = null;
        }
        if (vibrator != null) {
            try { vibrator.cancel(); } catch (Exception ignored) { }
            vibrator = null;
        }
        if (wakeLock != null) {
            try {
                if (wakeLock.isHeld()) wakeLock.release();
            } catch (Exception ignored) { }
            wakeLock = null;
        }
        restoreAlarmVolume();

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.cancel(NOTIF_ID_ALERT);
        sendBroadcast(new Intent(ACTION_ALARM_STOPPED).setPackage(getPackageName()));

        if (resume && running && wasActive) {
            publish(STATE_COOLDOWN, "Alarm pinahinto. Babalik sa pakikinig...");
            handler.removeCallbacks(cycle);
            handler.postDelayed(cycle, COOLDOWN_MS * 2);
        }
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        NotificationChannel service = new NotificationChannel(CH_SERVICE,
                "Voice listening", NotificationManager.IMPORTANCE_LOW);
        service.setDescription("Persistent notification habang nakikinig ang app");
        nm.createNotificationChannel(service);

        NotificationChannel alert = new NotificationChannel(CH_ALERT,
                "Alarm alert", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("Lumalabas kapag na-trigger ang find-my-phone alarm");
        alert.setSound(null, null);
        alert.enableVibration(false);
        alert.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(alert);
    }

    private Notification buildServiceNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, VoiceFinderService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new NotificationCompat.Builder(this, CH_SERVICE)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Find My Phone Using Voice")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "STOP", stop)
                .build();
    }

    private void publish(int state, String message) {
        lastState = state;
        lastMessage = message;

        Intent i = new Intent(ACTION_STATUS).setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, state);
        i.putExtra(EXTRA_MESSAGE, message);
        sendBroadcast(i);

        int group = (state == STATE_PAUSED || state == STATE_ALARM || state == STATE_ERROR)
                ? state : STATE_LISTENING;
        if (running && group != lastNotifGroup) {
            lastNotifGroup = group;
            String text = group == STATE_LISTENING ? "Nakikinig para sa \"jarvis alarm\"" : message;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID_SERVICE, buildServiceNotification(text));
        }
    }
}
