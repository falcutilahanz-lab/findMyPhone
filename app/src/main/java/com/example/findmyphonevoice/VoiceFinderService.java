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
import android.content.res.AssetFileDescriptor;
import android.content.res.AssetManager;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Locale;

/**
 * Foreground microphone service. Uses Vosk (fully offline) for continuous listening.
 *
 * Commands:
 *   "find my phone"            -> Jarvis confirmation clip, then max-volume alarm + vibration + alert screen
 *   "Jarvis, play/hit the music" -> Jarvis clip, then the music file you picked
 *   "Jarvis, stop the music"   -> stops the music
 */
public class VoiceFinderService extends Service {

    private static final String TAG = "VoiceFinderService";
    private static final String PKG = "com.example.findmyphonevoice";

    // ---- Actions ----
    public static final String ACTION_START = PKG + ".ACTION_START";
    public static final String ACTION_STOP = PKG + ".ACTION_STOP";
    public static final String ACTION_STOP_ALARM = PKG + ".ACTION_STOP_ALARM";
    public static final String ACTION_STOP_MUSIC = PKG + ".ACTION_STOP_MUSIC";
    public static final String ACTION_STATUS = PKG + ".STATUS";
    public static final String ACTION_ALARM_STOPPED = PKG + ".ALARM_STOPPED";
    public static final String EXTRA_STATE = "state";
    public static final String EXTRA_MESSAGE = "message";

    // ---- UI states ----
    public static final int STATE_STOPPED = 0;
    public static final int STATE_LISTENING = 1;
    public static final int STATE_LOADING = 2;
    public static final int STATE_PAUSED = 3;
    public static final int STATE_ALARM = 4;
    public static final int STATE_ERROR = 5;
    public static final int STATE_MUSIC = 6;

    // ---- Voice model status ----
    public static final int MODEL_UNKNOWN = 0;
    public static final int MODEL_LOADING = 1;
    public static final int MODEL_READY = 2;
    public static final int MODEL_MISSING = 3;

    // ---- Shared status (read by the activities) ----
    public static volatile boolean running = false;
    public static volatile boolean alarmRinging = false;
    public static volatile boolean musicPlaying = false;
    public static volatile int lastState = STATE_STOPPED;
    public static volatile String lastMessage = "Offline";
    public static volatile int modelStatus = MODEL_UNKNOWN;

    // ---- User-selected sounds (saved by MainActivity) ----
    public static final String PREFS_SETTINGS = "settings";
    public static final String KEY_ALARM_URI = "alarm_uri";
    public static final String KEY_ALARM_NAME = "alarm_name";
    public static final String KEY_MUSIC_URI = "music_uri";
    public static final String KEY_MUSIC_NAME = "music_name";

    // ---- Voice settings ----
    private static final String MODEL_ASSET_DIR = "model-en-us";
    private static final String MODEL_DIR_NAME = "vosk-model";
    private static final String MODEL_MARKER = ".ready_v1";
    private static final float SAMPLE_RATE = 16000.0f;

    /** Vosk only listens for these phrases; everything else becomes [unk]. */
    private static final String GRAMMAR = "[\"find my phone\", \"jarvis find my phone\", "
            + "\"where is my phone\", \"jarvis play the music\", \"jarvis hit the music\", "
            + "\"play the music\", \"hit the music\", \"jarvis stop the music\", "
            + "\"stop the music\", \"[unk]\"]";

    /** true = music command only works when you say "Jarvis" (needs "jarvis" in the model vocabulary). */
    private static final boolean REQUIRE_JARVIS_FOR_MUSIC = false;

    private static final long COOLDOWN_MS = 400;        // short delay before (re)starting the listener
    private static final long MONITOR_MS = 15000;       // how often we check pause conditions / health
    private static final long STALL_MS = 30000;         // no audio callbacks for this long = engine is frozen
    private static final long[] RETRY_DELAYS = {400, 2000, 5000, 15000};
    private static final int LOW_BATTERY_PERCENT = 20;

    private static final String MSG_LISTENING = "Standing by. Say \"Find my phone\" or \"Jarvis, play the music\".";
    private static final String MSG_MUSIC = "Playing your music. Say \"Jarvis, stop the music\" to stop it.";

    private static final int NOTIF_ID_SERVICE = 1001;
    private static final int NOTIF_ID_ALERT = 1002;
    private static final String CH_SERVICE = "voice_finder_service";
    private static final String CH_ALERT = "voice_finder_alert";

    private static final String PREFS_ALARM = "alarm_state";
    private static final String KEY_HAS_SAVED = "has_saved_volume";
    private static final String KEY_SAVED_VOLUME = "saved_alarm_volume";

    private static final int CMD_NONE = 0;
    private static final int CMD_FIND_PHONE = 1;
    private static final int CMD_PLAY_MUSIC = 2;
    private static final int CMD_STOP_MUSIC = 3;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioManager audioManager;

    private Model model;
    private Recognizer recognizer;
    private SpeechService speechService;
    private boolean engineActive = false;
    private long lastCallbackAt = 0;
    private int errorStreak = 0;

    private MediaPlayer clipPlayer;   // Jarvis voice clips
    private MediaPlayer alarmPlayer;  // looping alarm
    private MediaPlayer musicPlayer;  // user's music
    private Vibrator vibrator;
    private PowerManager.WakeLock wakeLock;   // wakes the screen
    private PowerManager.WakeLock cpuLock;    // keeps the CPU awake while listening

    private boolean alarmActive = false;
    private String lastNotifText = null;

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannels();
        restoreAlarmVolume(); // recovery if the process was killed during an alarm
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
        if (ACTION_STOP_MUSIC.equals(action)) {
            if (running) stopMusic(true);
            return START_NOT_STICKY;
        }

        // ACTION_START
        try {
            Notification n = buildServiceNotification("Initializing voice systems...");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID_SERVICE, n);
            }
        } catch (Exception e) {
            Log.e(TAG, "Could not start foreground service", e);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!running) {
            running = true;
            lastNotifText = "Initializing voice systems...";
            acquireCpuLock();
            publish(STATE_LOADING, "Initializing voice systems...");
            loadModelAsync();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        stopListeningEngine();
        releaseClip();
        stopMusic(false);
        stopAlarm(false);
        if (model != null) {
            try { model.close(); } catch (Exception ignored) { }
            model = null;
        }
        if (modelStatus != MODEL_MISSING) modelStatus = MODEL_UNKNOWN;
        releaseCpuLock();
        lastState = STATE_STOPPED;
        lastMessage = "Offline";
        Intent i = new Intent(ACTION_STATUS).setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, STATE_STOPPED);
        i.putExtra(EXTRA_MESSAGE, "Offline");
        sendBroadcast(i);
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------------ Vosk model

    private void loadModelAsync() {
        if (model != null) {
            kickMonitor(0);
            return;
        }
        modelStatus = MODEL_LOADING;
        new Thread(() -> {
            try {
                AssetManager am = getAssets();
                String[] probe = am.list(MODEL_ASSET_DIR);
                if (probe == null || probe.length == 0) {
                    handler.post(this::onModelMissing);
                    return;
                }
                File dir = new File(getFilesDir(), MODEL_DIR_NAME);
                File marker = new File(dir, MODEL_MARKER);
                if (!marker.exists()) {
                    deleteRecursive(dir);
                    copyAssetDir(am, MODEL_ASSET_DIR, dir);
                    //noinspection ResultOfMethodCallIgnored
                    marker.createNewFile();
                }
                final Model m = new Model(dir.getAbsolutePath());
                handler.post(() -> onModelLoaded(m));
            } catch (Exception e) {
                Log.e(TAG, "Model load failed", e);
                handler.post(() -> {
                    modelStatus = MODEL_MISSING;
                    publish(STATE_ERROR, "Voice model failed to load. Check the model folder (see SETUP.md).");
                });
            }
        }, "vosk-loader").start();
    }

    private void onModelLoaded(Model m) {
        if (!running) {
            try { m.close(); } catch (Exception ignored) { }
            return;
        }
        model = m;
        modelStatus = MODEL_READY;
        kickMonitor(0);
    }

    private void onModelMissing() {
        modelStatus = MODEL_MISSING;
        publish(STATE_ERROR, "Voice model not found. Add the Vosk model to assets/" + MODEL_ASSET_DIR + " (see SETUP.md).");
    }

    private static void copyAssetDir(AssetManager am, String assetPath, File dest) throws IOException {
        String[] children = am.list(assetPath);
        if (children != null && children.length > 0) {
            if (!dest.exists() && !dest.mkdirs()) throw new IOException("Cannot create " + dest);
            for (String c : children) copyAssetDir(am, assetPath + "/" + c, new File(dest, c));
            return;
        }
        InputStream in;
        try {
            in = am.open(assetPath);
        } catch (FileNotFoundException e) { // empty directory
            //noinspection ResultOfMethodCallIgnored
            dest.mkdirs();
            return;
        }
        File parent = dest.getParentFile();
        if (parent != null) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        try (InputStream i = in; OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = i.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursive(k);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ------------------------------------------------------------------ monitor (pause rules + health)

    private final Runnable monitor = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            long next = MONITOR_MS;

            if (alarmActive || clipPlayer != null || model == null) {
                // Busy with the alarm / a Jarvis clip, or the model is still loading.
                if (model != null) kickMonitor(next);
                return;
            }

            String reason = pauseReason();
            if (reason != null) {
                stopListeningEngine(); // release the mic while paused
                publish(STATE_PAUSED, reason);
                kickMonitor(next);
                return;
            }

            // Health check: Vosk delivers a callback about every 100 ms. Silence = frozen engine.
            if (engineActive && SystemClock.elapsedRealtime() - lastCallbackAt > STALL_MS) {
                Log.w(TAG, "Voice engine stalled, restarting...");
                stopListeningEngine();
            }

            if (!engineActive) {
                if (!startListeningEngine()) next = nextRetryDelay();
            }
            kickMonitor(next);
        }
    };

    private void kickMonitor(long delayMs) {
        handler.removeCallbacks(monitor);
        handler.postDelayed(monitor, delayMs);
    }

    private long nextRetryDelay() {
        long d = RETRY_DELAYS[Math.min(errorStreak, RETRY_DELAYS.length - 1)];
        errorStreak++;
        return d;
    }

    /** Smart auto-pause: low battery, active call, or OTHER apps playing media. */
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
                    return "Paused: battery low (" + pct + "%). Conserving power.";
                }
            }
        }
        int mode = audioManager.getMode();
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
                || mode == AudioManager.MODE_RINGTONE) {
            return "Paused: a call is active.";
        }
        if (!musicPlaying && audioManager.isMusicActive()) { // our own music doesn't count
            return "Paused: media is playing on the phone.";
        }
        return null;
    }

    // ------------------------------------------------------------------ listening engine (Vosk)

    private boolean startListeningEngine() {
        if (model == null) return false;
        try {
            recognizer = new Recognizer(model, SAMPLE_RATE, GRAMMAR);
            speechService = new SpeechService(recognizer, SAMPLE_RATE);
            engineActive = true;
            lastCallbackAt = SystemClock.elapsedRealtime();
            if (!speechService.startListening(voskListener)) {
                throw new IOException("startListening returned false");
            }
            if (musicPlaying) publish(STATE_MUSIC, MSG_MUSIC);
            else publish(STATE_LISTENING, MSG_LISTENING);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Could not start listening", e);
            stopListeningEngine();
            publish(STATE_ERROR, "Microphone unavailable. Retrying...");
            return false;
        }
    }

    private void stopListeningEngine() {
        engineActive = false;
        if (speechService != null) {
            try {
                speechService.stop();
                speechService.shutdown();
            } catch (Exception ignored) { }
            speechService = null;
        }
        if (recognizer != null) {
            try { recognizer.close(); } catch (Exception ignored) { }
            recognizer = null;
        }
    }

    private final RecognitionListener voskListener = new RecognitionListener() {
        @Override public void onPartialResult(String hypothesis) { handleHypothesis(hypothesis); }
        @Override public void onResult(String hypothesis) { handleHypothesis(hypothesis); }
        @Override public void onFinalResult(String hypothesis) { handleHypothesis(hypothesis); }

        @Override
        public void onError(Exception exception) {
            Log.e(TAG, "Vosk error", exception);
            if (!running || !engineActive) return;
            stopListeningEngine();
            kickMonitor(nextRetryDelay());
        }

        @Override
        public void onTimeout() {
            if (!running || !engineActive) return;
            stopListeningEngine();
            kickMonitor(COOLDOWN_MS);
        }
    };

    private void handleHypothesis(String json) {
        if (!engineActive || !running) return;
        lastCallbackAt = SystemClock.elapsedRealtime(); // engine is alive
        errorStreak = 0;
        if (alarmActive || clipPlayer != null || json == null) return;
        // Cheap pre-filter: skip JSON parsing unless a keyword is present.
        if (json.indexOf("music") < 0 && json.indexOf("phone") < 0) return;

        String text;
        try {
            JSONObject o = new JSONObject(json);
            text = o.has("text") ? o.getString("text") : o.optString("partial", "");
        } catch (Exception e) {
            return;
        }

        switch (parseCommand(text)) {
            case CMD_FIND_PHONE:
                onFindPhoneCommand();
                break;
            case CMD_PLAY_MUSIC:
                if (!musicPlaying) onPlayMusicCommand();
                break;
            case CMD_STOP_MUSIC:
                if (musicPlaying) stopMusic(true);
                break;
            default:
                break;
        }
    }

    private int parseCommand(String text) {
        if (text == null) return CMD_NONE;
        String t = text.toLowerCase(Locale.ROOT).trim();
        if (t.isEmpty()) return CMD_NONE;
        boolean jarvis = t.contains("jarvis");
        if (t.contains("stop") && t.contains("music")) return CMD_STOP_MUSIC;
        if (t.contains("music") && (t.contains("play") || t.contains("hit"))) {
            return (!REQUIRE_JARVIS_FOR_MUSIC || jarvis) ? CMD_PLAY_MUSIC : CMD_NONE;
        }
        if (t.contains("find my phone") || t.contains("where is my phone")) return CMD_FIND_PHONE;
        return CMD_NONE;
    }

    // ------------------------------------------------------------------ Jarvis voice clips

    /** Plays a bundled voice clip, then runs onDone (also if the clip fails). */
    private void playClip(int rawRes, int usage, Runnable onDone) {
        releaseClip();
        final MediaPlayer mp = new MediaPlayer();
        clipPlayer = mp;
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            AssetFileDescriptor afd = getResources().openRawResourceFd(rawRes);
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
            mp.setOnCompletionListener(p -> {
                if (clipPlayer == p) {
                    releaseClip();
                    onDone.run();
                }
            });
            mp.setOnErrorListener((p, what, extra) -> {
                if (clipPlayer == p) {
                    releaseClip();
                    onDone.run();
                }
                return true;
            });
            mp.prepare();
            mp.start();
        } catch (Exception e) {
            Log.e(TAG, "Clip failed", e);
            releaseClip();
            onDone.run();
        }
    }

    private void releaseClip() {
        if (clipPlayer != null) {
            MediaPlayer mp = clipPlayer;
            clipPlayer = null;
            try { if (mp.isPlaying()) mp.stop(); } catch (Exception ignored) { }
            try { mp.release(); } catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------------ command: FIND MY PHONE

    private void onFindPhoneCommand() {
        if (alarmActive) return;
        alarmActive = true;
        alarmRinging = true;
        handler.removeCallbacks(monitor);
        stopMusic(false);
        stopListeningEngine(); // free the mic
        publish(STATE_ALARM, "Command confirmed. Locating your phone...");

        saveAndMaximizeAlarmVolume();
        wakeScreen();
        launchAlertScreen();

        // Jarvis confirmation first, then the alarm itself.
        playClip(R.raw.jarvis_confirmation_alarm, AudioAttributes.USAGE_ALARM, this::beginAlarmLoop);
    }

    private void beginAlarmLoop() {
        if (!alarmActive) return;
        startAlarmSound();
        startVibration();
    }

    private void saveAndMaximizeAlarmVolume() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_ALARM, MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_HAS_SAVED, false)) { // never overwrite the original volume
                prefs.edit()
                        .putInt(KEY_SAVED_VOLUME, audioManager.getStreamVolume(AudioManager.STREAM_ALARM))
                        .putBoolean(KEY_HAS_SAVED, true)
                        .commit();
            }
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM,
                    audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0);
        } catch (Exception e) {
            Log.e(TAG, "Could not set alarm volume", e);
        }
    }

    private void restoreAlarmVolume() {
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_ALARM, MODE_PRIVATE);
            if (prefs.getBoolean(KEY_HAS_SAVED, false)) {
                int saved = prefs.getInt(KEY_SAVED_VOLUME, -1);
                if (saved >= 0) audioManager.setStreamVolume(AudioManager.STREAM_ALARM, saved, 0);
                prefs.edit().clear().commit();
            }
        } catch (Exception e) {
            Log.e(TAG, "Could not restore alarm volume", e);
        }
    }

    private Uri savedUri(String key) {
        String s = getSharedPreferences(PREFS_SETTINGS, MODE_PRIVATE).getString(key, null);
        return s == null ? null : Uri.parse(s);
    }

    private void startAlarmSound() {
        ArrayList<Uri> candidates = new ArrayList<>();
        candidates.add(savedUri(KEY_ALARM_URI)); // the file you picked
        candidates.add(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM));
        candidates.add(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE));
        candidates.add(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION));

        for (Uri uri : candidates) {
            if (uri == null) continue;
            MediaPlayer mp = new MediaPlayer();
            try {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM) // = STREAM_ALARM
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
                mp.setDataSource(this, uri);
                mp.setLooping(true);
                mp.prepare();
                mp.start();
                alarmPlayer = mp;
                return;
            } catch (Exception e) {
                Log.w(TAG, "Alarm sound failed: " + uri, e);
                try { mp.release(); } catch (Exception ignored) { }
            }
        }
        Log.e(TAG, "No playable alarm sound");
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

        // Full-screen intent notification: opens the alert screen even when locked / in background.
        Notification n = new NotificationCompat.Builder(this, CH_ALERT)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("ALERT: Locating your phone")
                .setContentText("Tap to open and stop the alarm")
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
            Log.w(TAG, "Direct launch blocked; relying on the full-screen notification");
        }
    }

    /** Stops the alarm and restores the previous volume. resume=true goes back to listening. */
    private void stopAlarm(boolean resume) {
        boolean wasActive = alarmActive;
        alarmActive = false;
        alarmRinging = false;

        releaseClip();
        if (alarmPlayer != null) {
            try { if (alarmPlayer.isPlaying()) alarmPlayer.stop(); } catch (Exception ignored) { }
            try { alarmPlayer.release(); } catch (Exception ignored) { }
            alarmPlayer = null;
        }
        if (vibrator != null) {
            try { vibrator.cancel(); } catch (Exception ignored) { }
            vibrator = null;
        }
        if (wakeLock != null) {
            try { if (wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
            wakeLock = null;
        }
        restoreAlarmVolume();

        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.cancel(NOTIF_ID_ALERT);
        sendBroadcast(new Intent(ACTION_ALARM_STOPPED).setPackage(getPackageName()));

        if (resume && running && wasActive) {
            publish(STATE_LOADING, "Alarm stopped. Returning to standby...");
            kickMonitor(COOLDOWN_MS);
        }
    }

    // ------------------------------------------------------------------ command: PLAY THE MUSIC

    private void onPlayMusicCommand() {
        if (alarmActive || musicPlaying || clipPlayer != null) return;

        if (savedUri(KEY_MUSIC_URI) == null) {
            publish(STATE_ERROR, "No music selected. Open the app and choose a track.");
            handler.postDelayed(() -> {
                if (running && engineActive && !alarmActive && !musicPlaying) {
                    publish(STATE_LISTENING, MSG_LISTENING);
                }
            }, 4000);
            return;
        }

        stopListeningEngine(); // don't let the mic hear Jarvis' own voice
        handler.removeCallbacks(monitor);
        publish(STATE_MUSIC, "Command confirmed. Starting your music...");
        playClip(R.raw.jarvis_confirmation_alarm, AudioAttributes.USAGE_MEDIA, this::startMusic);
    }

    private void startMusic() {
        if (!running || alarmActive) return;
        Uri uri = savedUri(KEY_MUSIC_URI);
        MediaPlayer mp = new MediaPlayer();
        try {
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            mp.setDataSource(this, uri);
            mp.setLooping(true);
            mp.prepare();
            mp.start();
            musicPlayer = mp;
            musicPlaying = true;
            publish(STATE_MUSIC, MSG_MUSIC);
        } catch (Exception e) {
            Log.e(TAG, "Music failed", e);
            try { mp.release(); } catch (Exception ignored) { }
            publish(STATE_ERROR, "Couldn't play the selected music. Please choose it again.");
        }
        kickMonitor(COOLDOWN_MS); // resume listening (so "stop the music" works)
    }

    private void stopMusic(boolean resume) {
        if (musicPlayer != null) {
            try { if (musicPlayer.isPlaying()) musicPlayer.stop(); } catch (Exception ignored) { }
            try { musicPlayer.release(); } catch (Exception ignored) { }
            musicPlayer = null;
        }
        boolean was = musicPlaying;
        musicPlaying = false;
        if (was && running && !alarmActive) {
            publish(engineActive ? STATE_LISTENING : STATE_LOADING,
                    engineActive ? MSG_LISTENING : "Music stopped. Resuming standby...");
            if (resume) kickMonitor(COOLDOWN_MS);
        }
    }

    // ------------------------------------------------------------------ CPU lock

    /** Keeps the CPU awake so continuous listening doesn't freeze when the screen is off. */
    private void acquireCpuLock() {
        try {
            if (cpuLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FindMyPhone:listen");
                cpuLock.setReferenceCounted(false);
            }
            if (!cpuLock.isHeld()) cpuLock.acquire();
        } catch (Exception e) {
            Log.e(TAG, "CPU lock error", e);
        }
    }

    private void releaseCpuLock() {
        try {
            if (cpuLock != null && cpuLock.isHeld()) cpuLock.release();
        } catch (Exception ignored) { }
        cpuLock = null;
    }

    // ------------------------------------------------------------------ notifications / status

    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        NotificationChannel service = new NotificationChannel(CH_SERVICE,
                "Voice listening", NotificationManager.IMPORTANCE_LOW);
        service.setDescription("Persistent notification while the assistant is listening");
        nm.createNotificationChannel(service);

        NotificationChannel alert = new NotificationChannel(CH_ALERT,
                "Alarm alert", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("Appears when the find-my-phone alarm is triggered");
        alert.setSound(null, null); // MediaPlayer makes the sound, not the notification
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

        NotificationCompat.Builder b = new NotificationCompat.Builder(this, CH_SERVICE)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Find My Phone Using Voice")
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true);

        if (musicPlaying) {
            PendingIntent stopMusicPi = PendingIntent.getService(this, 3,
                    new Intent(this, VoiceFinderService.class).setAction(ACTION_STOP_MUSIC),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(0, "STOP MUSIC", stopMusicPi);
        }
        b.addAction(0, "STOP", stop);
        return b.build();
    }

    private void publish(int state, String message) {
        lastState = state;
        lastMessage = message;

        Intent i = new Intent(ACTION_STATUS).setPackage(getPackageName());
        i.putExtra(EXTRA_STATE, state);
        i.putExtra(EXTRA_MESSAGE, message);
        sendBroadcast(i);

        // Only touch the notification when its text actually changes (saves battery).
        if (running && !message.equals(lastNotifText)) {
            lastNotifText = message;
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID_SERVICE, buildServiceNotification(message));
        }
    }
}
