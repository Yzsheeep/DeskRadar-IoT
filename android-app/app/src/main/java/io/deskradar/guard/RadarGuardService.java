package io.deskradar.guard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class RadarGuardService extends Service {

    public static final String PREFS_NAME = "deskradar_prefs";
    public static final String KEY_HOST = "mqtt_host";
    public static final String KEY_PORT = "mqtt_port";
    public static final String KEY_USER = "mqtt_user";
    public static final String KEY_PASS = "mqtt_pass";
    public static final String KEY_CLIENT_ID = "mqtt_client_id";

    public static final String TOPIC_STATUS = "deskradar/status";
    public static final String TOPIC_CMD = "deskradar/cmd";

    public static final String ACTION_START = "io.deskradar.guard.START";
    public static final String ACTION_STOP = "io.deskradar.guard.STOP";
    public static final String ACTION_CMD = "io.deskradar.guard.CMD";
    public static final String ACTION_TEST_ALERT = "io.deskradar.guard.TEST_ALERT";
    public static final String EXTRA_CMD_PAYLOAD = "cmd_payload";

    private static final String CHANNEL_GUARD = "radar_guard_service";
    private static final String CHANNEL_ALERT = "radar_intrusion_alert_v2";
    private static final int NOTIF_ID_GUARD = 1001;
    private static final int NOTIF_ID_ALERT = 2002;

    public static final class Snapshot {
        public volatile boolean serviceRunning = false;
        public volatile boolean brokerConnected = false;
        public volatile boolean authFailed = false;
        public volatile String connectionNote = "未启动守护服务";
        public volatile long lastPacketElapsedMs = 0L;
        public volatile long packetCount = 0L;

        public volatile int dist = 0;
        public volatile int rawState = 0;
        public volatile int alarm = 0;
        public volatile int armed = -1; // -1: 板端暂未上报armed字段, 0:已撤防, 1:倒计时中, 2:已布防
        public volatile int mode = 1;   // 1: 抗干扰双鉴模式(默认), 0: 高敏单雷达模式
        public volatile int serverRemainSec = -1;
        public volatile long armingEnteredElapsedMs = 0L;

        public boolean isBoardOnline() {
            return brokerConnected && lastPacketElapsedMs > 0L
                    && (SystemClock.elapsedRealtime() - lastPacketElapsedMs) <= 4500L;
        }

        public int getCountdownSec() {
            if (armed != 1) return 0;
            if (serverRemainSec > 0) return serverRemainSec;
            long elapsed = SystemClock.elapsedRealtime() - armingEnteredElapsedMs;
            long remainMs = 10000L - elapsed;
            if (remainMs <= 0L) return 1;
            return (int) ((remainMs + 999L) / 1000L);
        }

        public float getCountdownFraction() {
            if (armed != 1) return 0f;
            long elapsed = SystemClock.elapsedRealtime() - armingEnteredElapsedMs;
            float frac = 1.0f - (elapsed / 10000.0f);
            if (frac < 0.03f) return 0.03f;
            if (frac > 1.0f) return 1.0f;
            return frac;
        }
    }

    public static final Snapshot STATE = new Snapshot();
    private static final List<String> EVENT_LOGS = new ArrayList<>();
    private static final CopyOnWriteArrayList<Runnable> UI_LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile RadarGuardService activeInstance;

    private final ExecutorService ioPool = Executors.newCachedThreadPool();
    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private volatile Thread mqttLoopThread;
    private volatile MqttClient currentClient;
    private volatile boolean stopping = false;

    private int prevAlarm = 0;
    private int prevArmed = -2;
    private int prevMode = -2;
    private long lastAlertElapsedMs = 0L;

    public static void addUiListener(Runnable listener) {
        UI_LISTENERS.addIfAbsent(listener);
    }

    public static void removeUiListener(Runnable listener) {
        UI_LISTENERS.remove(listener);
    }

    public static synchronized List<String> getLogsSnapshot() {
        return new ArrayList<>(EVENT_LOGS);
    }

    public static synchronized void clearLogs() {
        EVENT_LOGS.clear();
        notifyUi();
    }

    public static synchronized void appendLog(String message) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(new Date());
        EVENT_LOGS.add(0, ts + "   " + message);
        while (EVENT_LOGS.size() > 40) {
            EVENT_LOGS.remove(EVENT_LOGS.size() - 1);
        }
        notifyUi();
    }

    private static void notifyUi() {
        MAIN_HANDLER.post(() -> {
            for (Runnable r : UI_LISTENERS) {
                r.run();
            }
        });
    }

    public static void sendCommandFromUi(Context ctx, String cmdPayload) {
        RadarGuardService svc = activeInstance;
        if (svc != null && STATE.serviceRunning) {
            svc.publishCommandAsync(cmdPayload);
        } else {
            Intent it = new Intent(ctx, RadarGuardService.class);
            it.setAction(ACTION_CMD);
            it.putExtra(EXTRA_CMD_PAYLOAD, cmdPayload);
            ctx.startService(it);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        ensureNotificationChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            appendLog("已手动停止后台守护服务");
            STATE.connectionNote = "已手动停止守护服务";
            stopGuardAndSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_TEST_ALERT.equals(action)) {
            appendLog("触发本地测试通知与震动");
            fireIntrusionNotification("测试告警：通知横幅与震动工作正常", true);
            return STATE.serviceRunning ? START_STICKY : START_NOT_STICKY;
        }

        if (ACTION_CMD.equals(action)) {
            String cmd = intent.getStringExtra(EXTRA_CMD_PAYLOAD);
            if (cmd != null && !cmd.isEmpty()) {
                publishCommandAsync(cmd);
            }
            if (!STATE.serviceRunning) {
                stopSelf();
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }

        startInForeground("正在连接 MQTT 服务器...");
        startOrRestartMqttLoop();
        return START_STICKY;
    }

    private void startInForeground(String statusLine) {
        try {
            Notification notif = buildGuardNotification(statusLine);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIF_ID_GUARD, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID_GUARD, notif);
            }
        } catch (Throwable t) {
            appendLog("前台通知启动异常: " + t.getMessage());
        }
    }

    private synchronized void startOrRestartMqttLoop() {
        final int myGen = sessionGen.incrementAndGet();
        stopping = false;
        STATE.serviceRunning = true;
        STATE.authFailed = false;

        // Close previous socket strictly on background thread to avoid NetworkOnMainThreadException!
        final MqttClient oldClient = currentClient;
        currentClient = null;
        if (oldClient != null) {
            ioPool.execute(oldClient::close);
        }
        final Thread oldThread = mqttLoopThread;
        mqttLoopThread = null;
        if (oldThread != null) {
            oldThread.interrupt();
        }

        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        final String host = prefs.getString(KEY_HOST, "").trim();
        final int port = prefs.getInt(KEY_PORT, 1883);
        final String user = prefs.getString(KEY_USER, "").trim();
        final String pass = prefs.getString(KEY_PASS, "");
        String cid = prefs.getString(KEY_CLIENT_ID, "");
        if (cid == null || cid.isEmpty()) {
            cid = "deskradar_app_" + UUID.randomUUID().toString().substring(0, 6);
            prefs.edit().putString(KEY_CLIENT_ID, cid).commit();
        }
        final String clientId = cid;

        if (host.isEmpty()) {
            STATE.brokerConnected = false;
            STATE.connectionNote = "请先填写 MQTT 服务器公网 IP";
            notifyUi();
            stopGuardAndSelf();
            return;
        }

        Thread worker = new Thread(() -> runReconnectLoop(myGen, host, port, clientId, user, pass),
                "mqtt-guard-loop-" + myGen);
        worker.setDaemon(true);
        mqttLoopThread = worker;
        worker.start();
    }

    private void runReconnectLoop(int myGen, String host, int port, String clientId, String user, String pass) {
        int attempt = 0;
        while (!stopping && myGen == sessionGen.get() && !Thread.currentThread().isInterrupted()) {
            attempt++;
            STATE.brokerConnected = false;
            STATE.connectionNote = attempt == 1
                    ? "正在连接 " + host + ":" + port + " ..."
                    : "正在重连 (第 " + attempt + " 次)...";
            updateGuardNotification(STATE.connectionNote);
            notifyUi();

            MqttClient client = new MqttClient(host, port, clientId, user, pass, new MqttClient.Listener() {
                @Override
                public void onConnected() {
                    if (myGen != sessionGen.get()) return;
                    STATE.brokerConnected = true;
                    STATE.authFailed = false;
                    STATE.connectionNote = "已连接 " + host + ":" + port;
                    appendLog("MQTT 已连接 (" + host + ":" + port + ")");
                    updateGuardNotification("守护中 · 等待设备上报");
                    notifyUi();
                }

                @Override
                public void onMessage(String topic, String payload) {
                    if (myGen != sessionGen.get()) return;
                    if (TOPIC_STATUS.equals(topic)) {
                        handleStatusPayload(payload);
                    }
                }

                @Override
                public void onDisconnected(String reason) {
                    if (myGen != sessionGen.get()) return;
                    STATE.brokerConnected = false;
                    STATE.connectionNote = reason;
                    notifyUi();
                }
            });

            currentClient = client;
            try {
                client.connectAndLoop(TOPIC_STATUS);
            } catch (Throwable e) {
                if (stopping || myGen != sessionGen.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                STATE.brokerConnected = false;
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();

                // Stop retrying immediately if credentials were rejected
                if (msg.contains("RC=4") || msg.contains("RC=5")) {
                    STATE.authFailed = true;
                    STATE.connectionNote = "账号或密码错误 (" + msg + ")";
                    appendLog("认证失败：" + msg + "，请检查用户名与密码");
                    stopGuardAndSelf();
                    return;
                }

                STATE.connectionNote = "连接失败: " + msg;
                if (attempt == 1 || attempt % 5 == 0) {
                    appendLog("连接异常: " + msg);
                }
                updateGuardNotification("连接断开，正在自动重连...");
                notifyUi();

                try {
                    long backoffMs = Math.min(10000L, 2000L * attempt);
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
    }

    private void handleStatusPayload(String payload) {
        try {
            JSONObject json = new JSONObject(payload);
            int dist = json.optInt("dist", 0);
            int state = json.optInt("state", 0);
            int alarm = json.optInt("alarm", 0);
            boolean hasArmed = json.has("armed");
            int armed = hasArmed ? json.optInt("armed", 2) : -1;
            int mode = json.has("mode") ? json.optInt("mode", 1) : STATE.mode;
            int remain = json.has("remain") ? json.optInt("remain", -1) : -1;

            long now = SystemClock.elapsedRealtime();
            if (armed == 1 && prevArmed != 1) {
                STATE.armingEnteredElapsedMs = now;
                appendLog("进入 10 秒离场倒计时");
            } else if (armed == 2 && prevArmed != 2 && prevArmed != -2) {
                appendLog("已进入布防警戒状态");
            } else if (armed == 0 && prevArmed != 0 && prevArmed != -2) {
                appendLog("已切换为撤防待机");
                cancelIntrusionNotification();
            }

            if (json.has("mode") && mode != prevMode && prevMode != -2) {
                appendLog(mode == 1 ? "已切换为抗干扰双鉴模式" : "已切换为高敏单雷达模式");
            }

            STATE.dist = dist;
            STATE.rawState = state;
            STATE.alarm = alarm;
            STATE.armed = armed;
            STATE.mode = mode;
            STATE.serverRemainSec = remain;
            STATE.lastPacketElapsedMs = now;
            STATE.packetCount++;

            String summary = buildGuardSummary(armed, alarm, dist);
            updateGuardNotification(summary);

            boolean effectiveArmed = (armed == -1 || armed == 2);
            if (effectiveArmed && alarm == 2) {
                boolean newlyEntered = (prevAlarm != 2);
                boolean reminderDue = (now - lastAlertElapsedMs) >= 20000L;
                if (newlyEntered || reminderDue) {
                    lastAlertElapsedMs = now;
                    String detail = "距离 " + dist + " cm · " + stateLabel(state);
                    appendLog("入侵告警 · " + detail);
                    fireIntrusionNotification("检测到防区入侵（" + detail + "）", true);
                }
            }

            prevAlarm = alarm;
            prevArmed = armed;
            if (json.has("mode")) {
                prevMode = mode;
            }
            notifyUi();
        } catch (Exception e) {
            appendLog("收到无法解析的数据: " + payload);
        }
    }

    public void publishCommandAsync(String cmdPayload) {
        ioPool.execute(() -> {
            MqttClient client = currentClient;
            if (client == null || !STATE.brokerConnected) {
                appendLog("指令发送失败：MQTT 尚未连接");
                return;
            }
            try {
                client.publish(TOPIC_CMD, cmdPayload);
                String label;
                if ("ARM:1".equals(cmdPayload)) label = "开启布防";
                else if ("ARM:0".equals(cmdPayload)) label = "解除布防";
                else if ("MODE:1".equals(cmdPayload)) {
                    STATE.mode = 1;
                    label = "切换抗干扰双鉴模式";
                } else if ("MODE:0".equals(cmdPayload)) {
                    STATE.mode = 0;
                    label = "切换高敏单雷达模式";
                } else {
                    label = cmdPayload;
                }
                appendLog("下发指令 · " + label);
                if ("ARM:0".equals(cmdPayload)) {
                    cancelIntrusionNotification();
                }
            } catch (Exception e) {
                appendLog("指令发送失败: " + e.getMessage());
            }
        });
    }

    private void stopGuardAndSelf() {
        stopping = true;
        sessionGen.incrementAndGet();
        STATE.serviceRunning = false;
        STATE.brokerConnected = false;
        final MqttClient c = currentClient;
        currentClient = null;
        if (c != null) {
            ioPool.execute(c::close);
        }
        Thread t = mqttLoopThread;
        mqttLoopThread = null;
        if (t != null) {
            t.interrupt();
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        stopSelf();
        notifyUi();
    }

    @Override
    public void onDestroy() {
        stopping = true;
        sessionGen.incrementAndGet();
        STATE.serviceRunning = false;
        STATE.brokerConnected = false;
        final MqttClient c = currentClient;
        currentClient = null;
        if (c != null) {
            ioPool.execute(c::close);
        }
        if (activeInstance == this) {
            activeInstance = null;
        }
        notifyUi();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureNotificationChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;

        NotificationChannel guardCh = new NotificationChannel(
                CHANNEL_GUARD,
                "后台实时守护连接",
                NotificationManager.IMPORTANCE_LOW
        );
        guardCh.setDescription("保持与阿里云 MQTT 服务器的实时低功耗长连接");
        guardCh.setShowBadge(false);
        nm.createNotificationChannel(guardCh);

        NotificationChannel alertCh = new NotificationChannel(
                CHANNEL_ALERT,
                "入侵紧急告警通知",
                NotificationManager.IMPORTANCE_HIGH
        );
        alertCh.setDescription("雷达检测到入侵时立即弹出锁屏/顶部横幅并震动提醒");
        alertCh.enableVibration(true);
        alertCh.setVibrationPattern(new long[]{0, 450, 160, 450, 160, 650});
        alertCh.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        alertCh.setSound(soundUri, attrs);
        nm.createNotificationChannel(alertCh);
    }

    private Notification buildGuardNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent stopIntent = new Intent(this, RadarGuardService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 2, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Icon stopIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel);
        return new Notification.Builder(this, CHANNEL_GUARD)
                .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                .setContentTitle("DeskRadar 安防哨兵守护中")
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(stopIcon, "退出守护", stopPi).build())
                .build();
    }

    private void updateGuardNotification(String text) {
        if (!STATE.serviceRunning) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID_GUARD, buildGuardNotification(text));
            }
        } catch (Throwable ignored) {
        }
    }

    private void fireIntrusionNotification(String content, boolean vibrateNow) {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "deskradar:alert");
                wl.acquire(3000L);
            }

            if (vibrateNow) {
                triggerStrongVibration();
            }

            Intent openIntent = new Intent(this, MainActivity.class);
            PendingIntent contentPi = PendingIntent.getActivity(
                    this, 10, openIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            Intent disarmIntent = new Intent(this, RadarGuardService.class)
                    .setAction(ACTION_CMD)
                    .putExtra(EXTRA_CMD_PAYLOAD, "ARM:0");
            PendingIntent disarmPi = PendingIntent.getService(
                    this, 11, disarmIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );

            Icon disarmIcon = Icon.createWithResource(this, android.R.drawable.ic_lock_idle_lock);
            Notification alertNotif = new Notification.Builder(this, CHANNEL_ALERT)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle("DeskRadar 入侵警报")
                    .setContentText(content)
                    .setStyle(new Notification.BigTextStyle().bigText(content + "\n点击查看实时遥测，或直接点击下方按钮远程撤防消音。"))
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .setContentIntent(contentPi)
                    .addAction(new Notification.Action.Builder(disarmIcon, "立即撤防", disarmPi).build())
                    .build();

            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID_ALERT, alertNotif);
            }
        } catch (Throwable t) {
            appendLog("弹出通知失败: " + t.getMessage());
        }
    }

    private void cancelIntrusionNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(NOTIF_ID_ALERT);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void triggerStrongVibration() {
        try {
            Vibrator vib;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) getSystemService(VIBRATOR_MANAGER_SERVICE);
                vib = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vib = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            }
            if (vib != null && vib.hasVibrator()) {
                long[] pattern = new long[]{0, 450, 160, 450, 160, 650};
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                vib.vibrate(VibrationEffect.createWaveform(pattern, -1), attrs);
            }
        } catch (Throwable ignored) {
        }
    }

    public static String stateLabel(int rawState) {
        switch (rawState) {
            case 0: return "无目标";
            case 1: return "运动目标";
            case 2: return "静止微动";
            case 3: return "运动+静止";
            default: return "底噪校准(" + rawState + ")";
        }
    }

    private static String buildGuardSummary(int armed, int alarm, int dist) {
        if (armed == 0) {
            return "已撤防 · 待机中";
        }
        if (armed == 1) {
            return "离场倒计时中 · 准备开启警戒";
        }
        if (alarm == 2) {
            return "入侵告警 · 目标距离 " + dist + " cm";
        }
        if (alarm == 1) {
            return "双鉴核验中 · 距离 " + dist + " cm";
        }
        return "双鉴警戒中 · 区域安全";
    }
}
