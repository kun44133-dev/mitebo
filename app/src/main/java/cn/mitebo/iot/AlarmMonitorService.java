package cn.mitebo.iot;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AlarmMonitorService extends Service {
    private static final String BASE_URL = "http://iot.mitebo.cn/prod-api";
    private static final String PREFS = "mitebo_iot";
    private static final String PREF_ALARM_SOUND_URI = "alarm_sound_uri";
    private static final String PREF_ALARM_SOUND_ENABLED = "alarm_sound_enabled";
    private static final String PREF_ALARM_TTS_ENABLED = "alarm_tts_enabled";
    private static final String PREF_ALARM_VIBRATION_ENABLED = "alarm_vibration_enabled";
    private static final String PREF_OFFLINE_MOULD_ALARM_SOUND = "offline_mould_alarm_sound";
    private static final String PREF_BACKGROUND_ALARM_MONITOR = "background_alarm_monitor";
    private static final String PREF_OFFLINE_ALARM_MOULD_IDS = "offline_alarm_mould_ids";
    private static final String ALARM_CHANNEL_ID = "alarm_badge";
    private static final String MONITOR_CHANNEL_ID = "alarm_monitor";
    private static final int ALARM_NOTIFICATION_ID = 1024;
    private static final int MONITOR_NOTIFICATION_ID = 1025;
    private static final int ALARM_PAGE_SIZE = 100;
    private static final int MAX_ALARM_PAGE_COUNT = 1;
    private static final long POLL_MS = 5000;
    private static final Pattern SPEECH_CODE_TAIL = Pattern.compile("([A-Za-z]?\\d{2,5})$");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean polling = false;
    private boolean requestInFlight = false;
    private int pollGeneration = 0;
    private int activeAlarmCount = 0;
    private int audibleAlarmCount = 0;
    private String lastAudibleAlarmKey = "";
    private String lastSpokenAlarmKey = "";
    private Ringtone activeRingtone;
    private boolean alarmSoundLooping = false;
    private boolean alarmVibrationLooping = false;
    private TextToSpeech alarmTts;
    private boolean alarmTtsReady = false;
    private String pendingAlarmSpeechText = "";
    private int pendingAlarmSpeechRepeatCount = 1;
    private PowerManager.WakeLock speechWakeLock;

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            pollAlarmState();
        }
    };

    private final Runnable soundRepeater = new Runnable() {
        @Override
        public void run() {
            if (!alarmSoundLooping || audibleAlarmCount <= 0) {
                stopAlarmSoundLoop();
                return;
            }
            try {
                if (activeRingtone != null && !activeRingtone.isPlaying()) {
                    activeRingtone.play();
                }
            } catch (Exception ignored) {
            }
            handler.postDelayed(this, 3000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        clearLegacyOfflineMouldCache();
        ensureChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String token = token();
        if (isAppExpired() || token.length() == 0 || !backgroundAlarmMonitorEnabled()) {
            invalidatePolling();
            clearAlarmNotification();
            stopAlarmSoundLoop();
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(MONITOR_NOTIFICATION_ID, monitorNotification());
        } catch (SecurityException ignored) {
            invalidatePolling();
            stopSelf();
            return START_NOT_STICKY;
        } catch (RuntimeException ignored) {
            invalidatePolling();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!polling) {
            polling = true;
            requestInFlight = false;
            pollGeneration++;
            pollAlarmState();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        invalidatePolling();
        stopAlarmSoundLoop();
        shutdownAlarmTts();
        super.onDestroy();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        stopMonitoringService();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void pollAlarmState() {
        if (!polling || requestInFlight) {
            return;
        }
        String tokenSnapshot = token();
        if (isAppExpired() || tokenSnapshot.length() == 0 || !backgroundAlarmMonitorEnabled()) {
            stopMonitoringService();
            return;
        }
        // 后台轮询只读取告警列表，不刷新设备压力，避免后台任务影响静止压力采集和锁定。
        requestInFlight = true;
        int generation = pollGeneration;
        new Thread(() -> {
            AlarmPollResult pollResult = new AlarmPollResult(activeAlarmCount, audibleAlarmCount, null, null, "");
            boolean ok = false;
            try {
                JSONArray rows = fetchAlarmRows(tokenSnapshot);
                pollResult = analyzeAlarmRows(rows);
                ok = true;
            } catch (Exception ignored) {
            }
            AlarmPollResult finalPollResult = pollResult;
            boolean finalOk = ok;
            handler.post(() -> {
                if (generation != pollGeneration) {
                    return;
                }
                requestInFlight = false;
                if (!polling) {
                    return;
                }
                String currentToken = token();
                if (isAppExpired() || currentToken.length() == 0 || !backgroundAlarmMonitorEnabled()) {
                    stopMonitoringService();
                    return;
                }
                if (!tokenSnapshot.equals(currentToken)) {
                    handler.removeCallbacks(pollRunnable);
                    handler.post(pollRunnable);
                    return;
                }
                if (finalOk) {
                    applyAlarmState(finalPollResult);
                }
                handler.removeCallbacks(pollRunnable);
                handler.postDelayed(pollRunnable, POLL_MS);
            });
        }, "alarm-monitor-poll").start();
    }

    private void invalidatePolling() {
        polling = false;
        requestInFlight = false;
        pollGeneration++;
        handler.removeCallbacks(pollRunnable);
    }

    private void stopMonitoringService() {
        invalidatePolling();
        clearAlarmNotification();
        stopAlarmSoundLoop();
        shutdownAlarmTts();
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private JSONArray fetchAlarmRows(String token) throws Exception {
        JSONArray allRows = new JSONArray();
        int pageNum = 1;
        while (true) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(BASE_URL + "/yujing/alarm/list?pageNum=" + pageNum + "&pageSize=" + ALARM_PAGE_SIZE).openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(12000);
                connection.setReadTimeout(12000);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Authorization", "Bearer " + token);
                int code = connection.getResponseCode();
                InputStream stream = code >= 200 && code < 400 ? connection.getInputStream() : connection.getErrorStream();
                String body = readAll(connection, stream);
                if (code < 200 || code >= 400) {
                    throw new Exception("alarm request failed");
                }
                JSONObject json = new JSONObject(body);
                JSONArray rows = json.optJSONArray("rows");
                appendRows(allRows, rows);
                if (rows == null || rows.length() < ALARM_PAGE_SIZE || pageNum >= MAX_ALARM_PAGE_COUNT) {
                    return allRows;
                }
                pageNum++;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
    }

    private void appendRows(JSONArray target, JSONArray source) {
        if (target == null || source == null) {
            return;
        }
        for (int i = 0; i < source.length(); i++) {
            Object item = source.opt(i);
            if (item != null) {
                target.put(item);
            }
        }
    }

    private boolean isAppExpired() {
        return AppExpiryPolicy.isExpired(this);
    }

    private int countActiveAlarms(JSONArray rows) {
        int count = 0;
        if (rows == null) {
            return 0;
        }
        for (int i = 0; i < rows.length(); i++) {
            JSONObject alarm = rows.optJSONObject(i);
            if (alarm == null) {
                continue;
            }
            String state = firstValue(alarm, "state", "status", "type");
            if (state.length() == 0 || !isAlarmCleared(state)) {
                count += activeAlarmUnitCount(alarm);
            }
        }
        return count;
    }

    private int countAudibleAlarms(JSONArray rows) {
        int count = 0;
        if (rows == null) {
            return 0;
        }
        // 离线模具开关只控制是否响铃；未消除告警仍由 countActiveAlarms 计入角标。
        for (int i = 0; i < rows.length(); i++) {
            JSONObject alarm = rows.optJSONObject(i);
            if (alarm == null || (isOfflineSensorAlarm(alarm) && !offlineMouldAlarmSoundEnabled())) {
                continue;
            }
            String state = firstValue(alarm, "state", "status", "type");
            if (state.length() == 0 || !isAlarmCleared(state)) {
                count++;
            }
        }
        return count;
    }

    private AlarmPollResult analyzeAlarmRows(JSONArray rows) {
        int activeCount = 0;
        int audibleCount = 0;
        JSONObject latestActiveAlarm = null;
        JSONObject latestAudibleAlarm = null;
        String latestAudibleKey = "";
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                JSONObject alarm = rows.optJSONObject(i);
                if (alarm == null || !isActiveAlarm(alarm)) {
                    continue;
                }
                activeCount += activeAlarmUnitCount(alarm);
                if (latestActiveAlarm == null) {
                    latestActiveAlarm = alarm;
                }
                if (!shouldAlarmMakeSound(alarm)) {
                    continue;
                }
                audibleCount++;
                if (latestAudibleAlarm == null) {
                    latestAudibleAlarm = alarm;
                    latestAudibleKey = alarmKey(alarm);
                }
            }
        }
        return new AlarmPollResult(activeCount, audibleCount, latestActiveAlarm, latestAudibleAlarm, latestAudibleKey);
    }

    private boolean isActiveAlarm(JSONObject alarm) {
        String state = firstValue(alarm, "state", "status", "type");
        return state.length() == 0 || !isAlarmCleared(state);
    }

    private int activeAlarmUnitCount(JSONObject alarm) {
        JSONArray details = alarmDetails(alarm);
        if (details == null || details.length() == 0) {
            return 1;
        }
        Set<String> sensorKeys = new HashSet<>();
        int anonymousCount = 0;
        for (int i = 0; i < details.length(); i++) {
            JSONObject detail = details.optJSONObject(i);
            if (detail == null) {
                continue;
            }
            String key = firstValue(detail, "id", "deviceId", "sensorId", "number",
                    "deviceNumber", "mac", "macAddress");
            if (key.length() == 0) {
                anonymousCount++;
            } else {
                sensorKeys.add(key);
            }
        }
        return Math.max(1, sensorKeys.size() + anonymousCount);
    }

    private boolean shouldAlarmMakeSound(JSONObject alarm) {
        return alarm != null && (!isOfflineSensorAlarm(alarm) || offlineMouldAlarmSoundEnabled());
    }

    private boolean isOfflineSensorAlarm(JSONObject alarm) {
        if (alarm == null) {
            return false;
        }
        String text = (alarm.optString("title") + " "
                + alarm.optString("name") + " "
                + alarm.optString("type") + " "
                + alarm.optString("state") + " "
                + alarm.optString("status") + " "
                + alarm.optString("msg") + " "
                + alarm.optString("message") + " "
                + alarm.optString("remark") + " "
                + alarm.optString("detail")).toLowerCase();
        if (text.contains("离线")
                || text.contains("掉线")
                || text.contains("断线")
                || text.contains("offline")) {
            return true;
        }
        String mouldId = alarmMouldId(alarm);
        return mouldId.length() > 0 && isKnownOfflineMould(mouldId);
    }

    private String alarmMouldId(JSONObject alarm) {
        if (alarm == null) {
            return "";
        }
        String mouldId = firstValue(alarm, "mouldId", "mould_id");
        JSONObject mould = alarm.optJSONObject("mould");
        if (mouldId.length() == 0 && mould != null) {
            mouldId = mould.optString("id");
        }
        JSONArray details = alarmDetails(alarm);
        if (mouldId.length() == 0 && details != null) {
            for (int i = 0; i < details.length(); i++) {
                JSONObject detail = details.optJSONObject(i);
                if (detail == null) {
                    continue;
                }
                mouldId = firstValue(detail, "mouldId", "mould_id");
                JSONObject detailMould = detail.optJSONObject("mould");
                if (mouldId.length() == 0 && detailMould != null) {
                    mouldId = detailMould.optString("id");
                }
                if (mouldId.length() > 0) {
                    break;
                }
            }
        }
        return mouldId;
    }

    private JSONArray alarmDetails(JSONObject alarm) {
        Object value = alarm == null ? null : alarm.opt("detail");
        if (value instanceof JSONArray) {
            return (JSONArray) value;
        }
        if (value instanceof JSONObject) {
            JSONArray array = new JSONArray();
            array.put(value);
            return array;
        }
        String text = alarm == null ? "" : alarm.optString("detail");
        if (text.length() == 0 || "null".equals(text)) {
            return null;
        }
        try {
            Object parsed = new JSONTokener(text).nextValue();
            if (parsed instanceof JSONArray) {
                return (JSONArray) parsed;
            }
            if (parsed instanceof JSONObject) {
                JSONArray array = new JSONArray();
                array.put(parsed);
                return array;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private boolean isKnownOfflineMould(String mouldId) {
        String accountKey = offlineAlarmMouldIdsKey();
        if (accountKey.length() == 0) {
            return false;
        }
        String saved = prefs().getString(accountKey, "");
        if (saved.length() == 0) {
            return false;
        }
        String[] ids = saved.split(",");
        for (String id : ids) {
            if (mouldId.equals(id.trim())) {
                return true;
            }
        }
        return false;
    }

    private String offlineAlarmMouldIdsKey() {
        String account = currentAccountName();
        if (account.length() == 0) {
            return "";
        }
        String safe = account.replaceAll("[^A-Za-z0-9_@.-]", "_");
        return PREF_OFFLINE_ALARM_MOULD_IDS + "_" + safe + "_" + Integer.toHexString(account.hashCode());
    }

    private void clearLegacyOfflineMouldCache() {
        prefs().edit()
                .remove(PREF_OFFLINE_ALARM_MOULD_IDS)
                .remove(PREF_OFFLINE_ALARM_MOULD_IDS + "_guest")
                .apply();
    }

    private String currentAccountName() {
        return prefs().getString("saved_username", "").trim();
    }

    private void applyAlarmState(AlarmPollResult result) {
        if (result == null) {
            return;
        }
        int oldAudibleCount = audibleAlarmCount;
        String oldAudibleKey = lastAudibleAlarmKey;
        activeAlarmCount = Math.max(0, result.activeCount);
        audibleAlarmCount = Math.max(0, result.audibleCount);
        lastAudibleAlarmKey = result.latestAudibleKey;
        boolean newAudibleAlarm = audibleAlarmCount > oldAudibleCount
                || (audibleAlarmCount >= oldAudibleCount && oldAudibleCount > 0 && result.latestAudibleKey.length() > 0 && !result.latestAudibleKey.equals(oldAudibleKey));
        if (activeAlarmCount > 0) {
            showAlarmNotification(activeAlarmCount, result.latestActiveAlarm);
            if (audibleAlarmCount > 0) {
                if (alarmTtsEnabled()) {
                    stopAlarmSoundLoop();
                    if (newAudibleAlarm) {
                        speakAlarm(result.latestAudibleAlarm, result.latestAudibleKey);
                    }
                } else {
                    startAlarmSoundLoop();
                }
            } else {
                stopAlarmSoundLoop();
                stopAlarmSpeech();
            }
        } else {
            clearAlarmNotification();
            stopAlarmSoundLoop();
            stopAlarmSpeech();
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(MONITOR_NOTIFICATION_ID, monitorNotification());
            } catch (SecurityException ignored) {
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void startAlarmSoundLoop() {
        if (!alarmSoundEnabled() || alarmSoundLooping) {
            return;
        }
        try {
            Uri uri = selectedAlarmSoundUri();
            if (uri == null) {
                return;
            }
            alarmSoundLooping = true;
            AlarmAlertController.start(getApplicationContext(), uri, alarmVibrationEnabled());
        } catch (Exception ignored) {
            alarmSoundLooping = false;
            stopAlarmVibrationLoop();
        }
    }

    private void speakAlarm(JSONObject alarm, String key) {
        if (!alarmTtsEnabled() || alarm == null || key == null || key.length() == 0 || key.equals(lastSpokenAlarmKey)) {
            return;
        }
        lastSpokenAlarmKey = key;
        String text = alarmSpeechText(alarm);
        if (text.length() == 0) {
            return;
        }
        holdSpeechWakeLock();
        AlarmAlertController.vibrateOnce(getApplicationContext(), alarmVibrationEnabled());
        speakAlarmText(text, 3);
    }

    private void speakAlarmText(String text, int repeatCount) {
        int safeRepeatCount = Math.max(1, repeatCount);
        if (alarmTts == null) {
            pendingAlarmSpeechText = text;
            pendingAlarmSpeechRepeatCount = safeRepeatCount;
            alarmTts = new TextToSpeech(getApplicationContext(), status -> {
                alarmTtsReady = status == TextToSpeech.SUCCESS;
                if (alarmTtsReady) {
                    try {
                        int lang = alarmTts.setLanguage(Locale.CHINA);
                        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                            lang = alarmTts.setLanguage(Locale.CHINESE);
                        }
                        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) {
                            handleAlarmTtsUnavailable();
                            return;
                        }
                        alarmTts.setSpeechRate(0.95f);
                    } catch (Exception ignored) {
                        handleAlarmTtsUnavailable();
                        return;
                    }
                    if (pendingAlarmSpeechText.length() > 0) {
                        String pending = pendingAlarmSpeechText;
                        int pendingRepeatCount = pendingAlarmSpeechRepeatCount;
                        pendingAlarmSpeechText = "";
                        pendingAlarmSpeechRepeatCount = 1;
                        speakAlarmText(pending, pendingRepeatCount);
                    }
                } else {
                    pendingAlarmSpeechText = "";
                    pendingAlarmSpeechRepeatCount = 1;
                    handleAlarmTtsUnavailable();
                }
            });
            return;
        }
        if (!alarmTtsReady) {
            pendingAlarmSpeechText = text;
            pendingAlarmSpeechRepeatCount = safeRepeatCount;
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                for (int i = 0; i < safeRepeatCount; i++) {
                    int queueMode = i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD;
                    int result = alarmTts.speak(text, queueMode, null, "alarm_monitor_tts_" + System.currentTimeMillis() + "_" + i);
                    if (result == TextToSpeech.ERROR) {
                        handleAlarmTtsUnavailable();
                        break;
                    }
                }
            } else {
                for (int i = 0; i < safeRepeatCount; i++) {
                    int queueMode = i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD;
                    int result = alarmTts.speak(text, queueMode, null);
                    if (result == TextToSpeech.ERROR) {
                        handleAlarmTtsUnavailable();
                        break;
                    }
                }
            }
        } catch (Exception ignored) {
            handleAlarmTtsUnavailable();
        }
    }

    private void handleAlarmTtsUnavailable() {
        pendingAlarmSpeechText = "";
        pendingAlarmSpeechRepeatCount = 1;
        prefs().edit()
                .putBoolean(PREF_ALARM_TTS_ENABLED, false)
                .putBoolean(PREF_ALARM_SOUND_ENABLED, true)
                .apply();
        releaseSpeechWakeLock();
        startAlarmSoundLoop();
    }

    private void stopAlarmSoundLoop() {
        handler.removeCallbacks(soundRepeater);
        alarmSoundLooping = false;
        AlarmAlertController.stop(getApplicationContext());
        if (activeRingtone != null) {
            try {
                if (activeRingtone.isPlaying()) {
                    activeRingtone.stop();
                }
            } catch (Exception ignored) {
            }
            activeRingtone = null;
        }
    }

    private void stopAlarmSpeech() {
        pendingAlarmSpeechText = "";
        pendingAlarmSpeechRepeatCount = 1;
        if (alarmTts != null) {
            try {
                alarmTts.stop();
            } catch (Exception ignored) {
            }
        }
        releaseSpeechWakeLock();
    }

    private void shutdownAlarmTts() {
        stopAlarmSpeech();
        if (alarmTts != null) {
            try {
                alarmTts.shutdown();
            } catch (Exception ignored) {
            }
            alarmTts = null;
        }
        alarmTtsReady = false;
    }

    private void holdSpeechWakeLock() {
        try {
            PowerManager powerManager = (PowerManager) getSystemService(POWER_SERVICE);
            if (powerManager == null) {
                return;
            }
            if (speechWakeLock == null) {
                speechWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mitebo:alarm-tts");
                speechWakeLock.setReferenceCounted(false);
            }
            speechWakeLock.acquire(30000);
        } catch (Exception ignored) {
        }
    }

    private void releaseSpeechWakeLock() {
        try {
            if (speechWakeLock != null && speechWakeLock.isHeld()) {
                speechWakeLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void startAlarmVibrationLoop() {
        if (!alarmVibrationEnabled() || alarmVibrationLooping) {
            return;
        }
        alarmVibrationLooping = true;
        AlarmAlertController.startVibrationLoop(getApplicationContext());
    }

    private void stopAlarmVibrationLoop() {
        alarmVibrationLooping = false;
        AlarmAlertController.stopVibrationLoop(getApplicationContext());
    }

    private Notification monitorNotification() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                1,
                intent,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT
        );
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, MONITOR_CHANNEL_ID)
                : new Notification.Builder(this);
        String text = activeAlarmCount > 0 ? "未消除告警 " + activeAlarmCount + " 条，正在提醒" : "正在后台监控告警";
        builder.setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle("密特堡告警监控")
                .setContentText(text)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setShowWhen(false);
        return builder.build();
    }

    private void showAlarmNotification(int count, JSONObject latestAlarm) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null || !canPostNotifications()) {
            return;
        }
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE : PendingIntent.FLAG_UPDATE_CURRENT
        );
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, ALARM_CHANNEL_ID)
                : new Notification.Builder(this);
        String title = "有 " + count + " 条未消除告警";
        String detail = alarmNotificationDetail(latestAlarm);
        String content = detail.length() == 0 ? title : detail;
        builder.setSmallIcon(R.drawable.ic_alarm)
                .setContentTitle(title)
                .setContentText(content)
                .setStyle(new Notification.BigTextStyle().bigText(content))
                .setNumber(count)
                .setContentIntent(pendingIntent)
                .setAutoCancel(false)
                .setOngoing(false)
                .setShowWhen(false)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_ALARM);
        if (Build.VERSION.SDK_INT >= 26) {
            builder.setBadgeIconType(Notification.BADGE_ICON_SMALL);
        }
        try {
            manager.notify(ALARM_NOTIFICATION_ID, builder.build());
        } catch (SecurityException ignored) {
        } catch (RuntimeException ignored) {
        }
    }

    private String alarmNotificationDetail(JSONObject alarm) {
        if (alarm == null) {
            return "";
        }
        JSONArray details = alarmDetails(alarm);
        JSONObject sensor = details == null || details.length() == 0 ? null : details.optJSONObject(0);
        String mould = alarmNotificationMouldName(alarm, sensor);
        String sensorName = alarmNotificationSensorName(alarm, sensor);
        String pressure = alarmNotificationPressure(alarm, sensor);
        StringBuilder builder = new StringBuilder();
        if (mould.length() > 0 && !"-".equals(mould)) {
            builder.append(mould);
        }
        if (sensorName.length() > 0 && !"未知传感器".equals(sensorName)) {
            if (builder.length() > 0) {
                builder.append("  ");
            }
            builder.append(sensorName);
        }
        if (pressure.length() > 0) {
            if (builder.length() > 0) {
                builder.append("  ");
            }
            builder.append("触发压力：").append(pressureWithUnit(pressure));
        }
        return builder.toString();
    }

    private String alarmNotificationMouldName(JSONObject alarm, JSONObject sensor) {
        JSONObject mould = alarm == null ? null : alarm.optJSONObject("mould");
        if (mould == null && sensor != null) {
            mould = sensor.optJSONObject("mould");
        }
        if (mould != null) {
            String number = firstValue(mould, "number", "mouldNumber");
            if (number.length() > 0) {
                return clean(number);
            }
            String name = firstValue(mould, "name", "mouldName");
            if (name.length() > 0) {
                return clean(name);
            }
        }
        String number = alarm == null ? "" : firstValue(alarm, "mouldNumber", "mould_number");
        String fallback = number.length() > 0 ? number : (alarm == null ? "" : firstValue(alarm, "mouldName", "mould_name"));
        return fallback.length() == 0 ? "" : clean(fallback);
    }

    private String alarmNotificationSensorName(JSONObject alarm, JSONObject sensor) {
        String name = sensor == null ? "" : firstValue(sensor, "name", "deviceName");
        if (name.length() == 0) {
            name = alarm == null ? "" : firstValue(alarm, "deviceName", "sensorName", "name");
        }
        if (name.length() > 0) {
            return clean(name);
        }
        String fallback = sensor == null ? "" : firstValue(sensor, "number", "deviceNumber", "mac", "macAddress");
        if (fallback.length() == 0 && alarm != null) {
            fallback = firstValue(alarm, "deviceNumber", "number", "mac", "macAddress");
        }
        return fallback.length() == 0 ? "未知传感器" : clean(fallback);
    }

    private String alarmNotificationPressure(JSONObject alarm, JSONObject sensor) {
        String pressure = sensor == null ? "" : firstValue(sensor, "pressure", "realPressure", "value");
        if (pressure.length() == 0 && alarm != null) {
            pressure = firstValue(alarm, "pressure", "realPressure", "value");
        }
        return pressure;
    }

    private void clearAlarmNotification() {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(ALARM_NOTIFICATION_ID);
        }
    }

    private Uri selectedAlarmSoundUri() {
        if (!alarmSoundEnabled()) {
            return null;
        }
        String saved = prefs().getString(PREF_ALARM_SOUND_URI, null);
        if (saved != null) {
            if (saved.length() == 0) {
                return null;
            }
            return Uri.parse(saved);
        }
        Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (uri == null) {
            uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        }
        return uri;
    }

    private String alarmSpeechText(JSONObject alarm) {
        JSONArray details = alarmDetails(alarm);
        JSONObject sensor = details == null || details.length() == 0 ? null : details.optJSONObject(0);
        String mould = alarmSpeechMouldName(alarm, sensor);
        if (mould.length() == 0 || "-".equals(mould)) {
            mould = "未知模具";
        }
        String sensorName = alarmSpeechSensorName(alarm, sensor);
        if (sensorName.length() == 0 || "未知传感器".equals(sensorName)) {
            sensorName = alarmSpeechSensorFallback(alarm, sensor);
        }
        String type = alarmSpeechType(alarm, sensor);
        String pressure = sensor == null ? "" : firstValue(sensor, "pressure", "realPressure", "value");
        if (pressure.length() == 0) {
            pressure = firstValue(alarm, "pressure", "realPressure", "value");
        }
        StringBuilder builder = new StringBuilder();
        builder.append("模具 ").append(mould).append("，");
        if (sensorName.length() > 0) {
            builder.append(sensorName);
        }
        builder.append(type);
        if (!"电量低".equals(type) && pressure.length() > 0) {
            builder.append("，报警压力 ").append(pressureWithUnit(pressure));
        }
        return builder.toString();
    }

    private String alarmSpeechMouldName(JSONObject alarm, JSONObject sensor) {
        JSONObject mould = alarm == null ? null : alarm.optJSONObject("mould");
        if (mould == null && sensor != null) {
            mould = sensor.optJSONObject("mould");
        }
        if (mould != null) {
            String number = firstValue(mould, "number", "mouldNumber");
            if (number.length() > 0) {
                return readableCodeTail(number);
            }
            String name = firstValue(mould, "name", "mouldName");
            if (name.length() > 0) {
                return readableNameForSpeech(name);
            }
        }
        String fallback = alarm == null ? "" : firstValue(alarm, "mouldNumber", "mould_number", "mouldName", "mould_name");
        return fallback.length() == 0 ? "" : readableNameForSpeech(fallback);
    }

    private String alarmSpeechSensorName(JSONObject alarm, JSONObject sensor) {
        String value = sensor == null ? "" : firstValue(sensor, "name", "deviceName");
        if (value.length() == 0) {
            value = alarm == null ? "" : firstValue(alarm, "deviceName", "sensorName", "name");
            if (isAlarmSpeechTypeLabel(value)) {
                return "";
            }
        }
        String readable = readableNameForSpeech(value);
        if (readable.length() > 0 && !"-".equals(readable)) {
            return readable;
        }
        return "";
    }

    private boolean isAlarmSpeechTypeLabel(String value) {
        String text = clean(value).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return "超压".equals(text)
                || "超压报警".equals(text)
                || "超压告警".equals(text)
                || "压力高".equals(text)
                || "压力上限报警".equals(text)
                || "低压".equals(text)
                || "低压报警".equals(text)
                || "低压告警".equals(text)
                || "压力低".equals(text)
                || "压力下限报警".equals(text)
                || "overpressure".equals(text);
    }

    private String alarmSpeechSensorFallback(JSONObject alarm, JSONObject sensor) {
        String value = sensor == null ? "" : firstValue(sensor, "number", "deviceNumber", "mac", "macAddress");
        if (value.length() == 0) {
            value = firstValue(alarm, "deviceNumber", "number", "mac", "macAddress");
        }
        String tail = readableCodeTail(value);
        return tail.length() == 0 || "-".equals(tail) ? "传感器" : "传感器尾号" + tail;
    }

    private String alarmSpeechType(JSONObject alarm, JSONObject sensor) {
        String text = ((alarm == null ? "" : alarm.optString("title")) + " "
                + (alarm == null ? "" : alarm.optString("name")) + " "
                + (alarm == null ? "" : alarm.optString("message")) + " "
                + (sensor == null ? "" : sensor.optString("remark"))).toLowerCase();
        if (text.contains("电量") || text.contains("battery")) {
            return "电量低";
        }
        if (text.contains("上限")
                || text.contains("超压")
                || text.contains("高压")
                || text.contains("压力高")
                || text.contains("upper")
                || text.contains("overpressure")) {
            return "压力高";
        }
        return "压力低";
    }

    private String pressureWithUnit(String pressure) {
        String value = pressure == null ? "" : pressure.trim();
        return value.length() == 0 ? "" : value + " bar";
    }

    private String readableNameForSpeech(String value) {
        String cleaned = clean(value).trim();
        if (cleaned.length() == 0 || "-".equals(cleaned)) {
            return "";
        }
        String chinesePart = chineseSpeechPart(cleaned);
        if (chinesePart.length() > 0) {
            return chinesePart;
        }
        return readableCodeTail(cleaned);
    }

    private String chineseSpeechPart(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = value.trim();
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (isChineseChar(c)) {
                return cleaned.substring(i).replaceAll("\\s+", "");
            }
        }
        return "";
    }

    private boolean isChineseChar(char c) {
        return c >= '\u4e00' && c <= '\u9fff';
    }

    private String readableCodeTail(String value) {
        String cleaned = clean(value).trim();
        if (cleaned.length() == 0 || "-".equals(cleaned)) {
            return "";
        }
        String normalized = cleaned.replaceAll("[^A-Za-z0-9]+", "");
        Matcher matcher = SPEECH_CODE_TAIL.matcher(normalized);
        if (matcher.find()) {
            return matcher.group(1).toUpperCase(Locale.US);
        }
        if (normalized.length() > 6) {
            return normalized.substring(normalized.length() - 6).toUpperCase(Locale.US);
        }
        return normalized.toUpperCase(Locale.US);
    }

    private String alarmKey(JSONObject alarm) {
        String id = firstValue(alarm, "id", "alarmId", "warnId", "recordId");
        if (id.length() > 0) {
            return id;
        }
        String time = firstValue(alarm, "createTime", "create_time", "alarmTime", "updateTime");
        String device = firstValue(alarm, "deviceId", "deviceNumber", "number", "mac", "macAddress");
        String state = firstValue(alarm, "state", "status", "type");
        return time + "|" + device + "|" + state;
    }

    private boolean alarmSoundEnabled() {
        return prefs().getBoolean(PREF_ALARM_SOUND_ENABLED, true);
    }

    private boolean alarmTtsEnabled() {
        return prefs().getBoolean(PREF_ALARM_TTS_ENABLED, false);
    }

    private boolean alarmVibrationEnabled() {
        return prefs().getBoolean(PREF_ALARM_VIBRATION_ENABLED, true);
    }

    private boolean offlineMouldAlarmSoundEnabled() {
        return prefs().getBoolean(PREF_OFFLINE_MOULD_ALARM_SOUND, false);
    }

    private boolean backgroundAlarmMonitorEnabled() {
        return prefs().getBoolean(PREF_BACKGROUND_ALARM_MONITOR, false);
    }

    private boolean canPostNotifications() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private String token() {
        return SecurePreferences.get(this, PREFS, "token", "");
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        if (manager.getNotificationChannel(ALARM_CHANNEL_ID) == null) {
            NotificationChannel alarm = new NotificationChannel(ALARM_CHANNEL_ID, "告警角标", NotificationManager.IMPORTANCE_LOW);
            alarm.setShowBadge(true);
            alarm.setDescription("用于在桌面图标上显示未消除告警数量");
            manager.createNotificationChannel(alarm);
        }
        if (manager.getNotificationChannel(MONITOR_CHANNEL_ID) == null) {
            NotificationChannel monitor = new NotificationChannel(MONITOR_CHANNEL_ID, "后台告警监控", NotificationManager.IMPORTANCE_LOW);
            monitor.setShowBadge(false);
            monitor.setDescription("用于保持后台告警实时监控");
            manager.createNotificationChannel(monitor);
        }
    }

    private String firstValue(JSONObject object, String... keys) {
        if (object == null) {
            return "";
        }
        for (String key : keys) {
            String value = object.optString(key);
            if (value.length() > 0 && !"null".equals(value)) {
                return value;
            }
        }
        return "";
    }

    private String clean(String value) {
        if (value == null || value.length() == 0 || "null".equals(value)) {
            return "-";
        }
        return value;
    }

    private boolean isAlarmCleared(String status) {
        if (status == null) {
            return false;
        }
        String value = status.trim();
        return "1".equals(value)
                || "已消除".equals(value)
                || "已消警".equals(value)
                || "cleared".equalsIgnoreCase(value)
                || "resolved".equalsIgnoreCase(value)
                || "true".equalsIgnoreCase(value);
    }

    private String readAll(HttpURLConnection connection, InputStream stream) throws Exception {
        return ResponseSizeLimiter.readUtf8(connection, stream);
    }

    private static class AlarmPollResult {
        final int activeCount;
        final int audibleCount;
        final JSONObject latestActiveAlarm;
        final JSONObject latestAudibleAlarm;
        final String latestAudibleKey;

        AlarmPollResult(int activeCount, int audibleCount, JSONObject latestActiveAlarm, JSONObject latestAudibleAlarm, String latestAudibleKey) {
            this.activeCount = activeCount;
            this.audibleCount = audibleCount;
            this.latestActiveAlarm = latestActiveAlarm;
            this.latestAudibleAlarm = latestAudibleAlarm;
            this.latestAudibleKey = latestAudibleKey == null ? "" : latestAudibleKey;
        }
    }
}
