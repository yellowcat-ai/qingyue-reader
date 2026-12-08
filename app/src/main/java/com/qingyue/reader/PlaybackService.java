package com.qingyue.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * 听书前台服务：锁屏 / 切后台时保持朗读继续。
 *
 * 做三件事：
 *  1) startForeground —— 让进程不被系统回收，通知栏显示「正在朗读」并可一键停止
 *  2) PARTIAL_WAKE_LOCK —— 锁屏后 CPU 不休眠，联网合成（Edge TTS）与 MediaPlayer 才能继续跑
 *  3) WifiLock —— 避免锁屏后 WiFi 被省电策略降频导致合成超时
 *
 * 服务本身不持有播放器：播放状态由 NativeTTS 单例持有，这里只做保活与通知。
 */
public class PlaybackService extends Service {

    private static final String TAG = "PlaybackService";
    private static final String CHANNEL_ID = "qingyue_playback";
    private static final int NOTI_ID = 1001;

    public static final String ACTION_START = "com.qingyue.reader.action.PLAY_START";
    public static final String ACTION_UPDATE = "com.qingyue.reader.action.PLAY_UPDATE";
    public static final String ACTION_STOP = "com.qingyue.reader.action.PLAY_STOP";
    public static final String ACTION_PAUSE = "com.qingyue.reader.action.PLAY_PAUSE";
    public static final String ACTION_RESUME = "com.qingyue.reader.action.PLAY_RESUME";
    public static final String ACTION_NEXT = "com.qingyue.reader.action.PLAY_NEXT";
    public static final String ACTION_PREV = "com.qingyue.reader.action.PLAY_PREV";

    public static final String EXTRA_TITLE = "title";     // 书名 · 章节
    public static final String EXTRA_TEXT = "text";       // 当前句 / 进度
    public static final String EXTRA_PLAYING = "playing"; // 是否正在播放（否则为暂停）

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    /** 媒体会话：让通知成为「媒体通知」，锁屏 / 蓝牙耳机线控可统一控制 */
    private MediaSession mediaSession;
    /** 通知要展示的专辑图（用应用图标即可，避免额外资源） */
    private Bitmap albumArt;

    /**
     * 耳机拔出 / 蓝牙耳机断开监听。
     *
     * 系统在「正在通过耳机出声的媒体应用」失去输出设备时会广播 ACTION_AUDIO_BECOMING_NOISY，
     * 但它**不会**替应用暂停播放，必须应用自己处理，否则声音会突然从外放放出来
     * （地铁/办公室场景非常尴尬）。Edge / 百度 / 系统语音都是媒体流，
     * 一个接收器就能全部覆盖。
     */
    private BroadcastReceiver noisyReceiver;

    /** 前台服务是否真的生效（失败时锁屏大概率被冻结，用于诊断） */
    public static volatile boolean foregroundOk = false;
    public static volatile String lastError = "";

    /* ---------------- 对外静态入口 ---------------- */

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, PlaybackService.class).setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "start: " + t);
        }
    }

    /** 更新通知内容（每次换句调用一次，节流交给调用方） */
    public static void update(Context ctx, String title, String text, boolean playing) {
        try {
            Intent i = new Intent(ctx, PlaybackService.class)
                    .setAction(ACTION_UPDATE)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_PLAYING, playing);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "update: " + t);
        }
    }

    public static void stop(Context ctx) {
        try {
            Intent i = new Intent(ctx, PlaybackService.class).setAction(ACTION_STOP);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "stop: " + t);
        }
    }

    /* ---------------- 生命周期 ---------------- */

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 系统重建服务（intent 为空）时播放状态已随进程消失，没有续播的意义
        if (intent == null) { stopSelfSafely(); return START_NOT_STICKY; }
        String action = String.valueOf(intent.getAction());

        if (ACTION_STOP.equals(action)) {
            // 通知栏「停止」按钮：同步让播放层停下来，再退出服务
            try {
                NativeTTS t = NativeTTS.instance();
                if (t != null) t.stopQueueFromService();   // 注意：不能调 stopQueue()，否则会再次回调本服务形成死循环
            } catch (Throwable ignore) { }
            // 即便只是来停止，也必须先 startForeground 满足「5 秒内必须前台」的规则，
            // 否则系统会抛 ForegroundServiceDidNotStartInTimeException
            try { startForegroundCompat("轻阅", "已停止", false); } catch (Throwable ignore) { }
            stopSelfSafely();
            return START_NOT_STICKY;
        }

        // 通知栏媒体按钮：暂停 / 继续 / 上一句 / 下一句
        // 拔掉耳机自动暂停后，插回耳机或点通知按钮不必再打开 App
        if (ACTION_PAUSE.equals(action) || ACTION_RESUME.equals(action)
                || ACTION_NEXT.equals(action) || ACTION_PREV.equals(action)) {
            boolean resume = ACTION_RESUME.equals(action);
            try {
                NativeTTS t = NativeTTS.instance();
                if (t != null) {
                    if (ACTION_NEXT.equals(action)) t.queueNext();
                    else if (ACTION_PREV.equals(action)) t.queuePrev();
                    else if (resume) t.resumeQueue();
                    else t.pauseQueue();
                }
            } catch (Throwable ignore) { }
            String tt = safe(intent.getStringExtra(EXTRA_TITLE));
            String tx = safe(intent.getStringExtra(EXTRA_TEXT));
            // 切句/暂停后播放层会通过 notifyProgress 再次 update 通知，这里先用带过来的文案即时刷新，避免按钮状态滞后
            startForegroundCompat(tt, tx, !ACTION_PAUSE.equals(action));
            acquireLocks();
            registerNoisyReceiver();
            return START_STICKY;
        }

        String title = intent.getStringExtra(EXTRA_TITLE) == null ? "" : safe(intent.getStringExtra(EXTRA_TITLE));
        String text = intent.getStringExtra(EXTRA_TEXT) == null ? "" : safe(intent.getStringExtra(EXTRA_TEXT));
        boolean playing = intent.getBooleanExtra(EXTRA_PLAYING, true);

        startForegroundCompat(title, text, playing);
        acquireLocks();
        registerNoisyReceiver();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "onDestroy（锁屏保活结束）");
        unregisterNoisyReceiver();
        releaseLocks();
        releaseMediaSession();
        super.onDestroy();
    }

    /* ---------------- 耳机断开自动暂停 ---------------- */

    private void registerNoisyReceiver() {
        if (noisyReceiver != null) return;         // 服务被多次 start 时只注册一次
        noisyReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || !AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) return;
                Log.i(TAG, "耳机断开，自动暂停朗读");
                try {
                    NativeTTS t = NativeTTS.instance();
                    if (t != null) t.pauseForNoisy();
                } catch (Throwable ignore) { }
                // 服务与通知都保留：插回耳机后点「继续」即可接着听
            }
        };
        IntentFilter f = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // 系统广播在 RECEIVER_NOT_EXPORTED 下依然能收到
                registerReceiver(noisyReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, f);
            }
        } catch (Throwable t) {
            // 个别 ROM 对 NOT_EXPORTED 处理异常：退回无 flag 的注册方式
            try {
                registerReceiver(noisyReceiver, f);
            } catch (Throwable t2) {
                Log.w(TAG, "registerReceiver: " + t2);
                noisyReceiver = null;
            }
        }
    }

    private void unregisterNoisyReceiver() {
        if (noisyReceiver == null) return;
        try { unregisterReceiver(noisyReceiver); } catch (Throwable ignore) { }
        noisyReceiver = null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务里划掉：不要顺带停掉朗读
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ---------------- 通知 ---------------- */

    /** 通知强调色：紧凑视图的圆形按钮图标会按此色着色 */
    private static final int ACCENT_COLOR = 0xFFB8752E;

    private void startForegroundCompat(String title, String text, boolean playing) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "听书播放", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("朗读时的常驻通知，锁屏后保持播放");
                ch.setShowBadge(false);
                ch.setSound(null, null);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }

            if (albumArt == null) {
                try {
                    albumArt = BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher);
                } catch (Throwable ignore) { }
            }

            ensureMediaSession();

            Intent open = new Intent(this, MainActivity.class);
            open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent contentPi = PendingIntent.getActivity(this, 0, open, piFlags);
            if (mediaSession != null) {
                try { mediaSession.setSessionActivity(contentPi); } catch (Throwable ignore) { }
            }

            // 每个按钮用不同的 requestCode，避免 FLAG_UPDATE_CURRENT 把所有意图刷成同一个 action
            PendingIntent stopPi = PendingIntent.getService(this, 1,
                    new Intent(this, PlaybackService.class).setAction(ACTION_STOP), piFlags);
            PendingIntent togglePi = PendingIntent.getService(this, playing ? 2 : 3,
                    new Intent(this, PlaybackService.class)
                            .setAction(playing ? ACTION_PAUSE : ACTION_RESUME)
                            .putExtra(EXTRA_TITLE, title)
                            .putExtra(EXTRA_TEXT, text), piFlags);
            PendingIntent nextPi = PendingIntent.getService(this, 4,
                    new Intent(this, PlaybackService.class)
                            .setAction(ACTION_NEXT)
                            .putExtra(EXTRA_TITLE, title)
                            .putExtra(EXTRA_TEXT, text), piFlags);
            PendingIntent prevPi = PendingIntent.getService(this, 5,
                    new Intent(this, PlaybackService.class)
                            .setAction(ACTION_PREV)
                            .putExtra(EXTRA_TITLE, title)
                            .putExtra(EXTRA_TEXT, text), piFlags);

            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                b = new Notification.Builder(this, CHANNEL_ID);
            } else {
                b = new Notification.Builder(this);
                b.setPriority(Notification.PRIORITY_LOW);
            }

            // 图标按钮：上一句 / 播放暂停 / 下一句 / 停止
            // 用 Icon + MediaStyle，下拉面板与锁屏会显示成圆形图标，而不是文字
            Notification.Action prevAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_media_prev), "上一句", prevPi).build();
            Notification.Action toggleAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, playing
                            ? R.drawable.ic_media_pause : R.drawable.ic_media_play),
                    playing ? "暂停" : "播放", togglePi).build();
            Notification.Action nextAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_media_next), "下一句", nextPi).build();
            Notification.Action stopAction = new Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_media_stop), "停止", stopPi).build();

            Notification.MediaStyle style = new Notification.MediaStyle()
                    .setShowActionsInCompactView(0, 1, 2); // 紧凑视图只留上一句/播放/下一句
            if (mediaSession != null) {
                try { style.setMediaSession(mediaSession.getSessionToken()); } catch (Throwable ignore) { }
                syncMediaSession(title, text, playing);
            }

            b.setContentTitle(title.isEmpty() ? "轻阅 · 正在朗读" : title)
                    .setContentText(text.isEmpty() ? "轻阅听书" : text)
                    .setSubText("轻阅听书")
                    .setSmallIcon(playing ? android.R.drawable.ic_media_play
                            : android.R.drawable.ic_media_pause)
                    .setLargeIcon(albumArt)
                    .setColor(ACCENT_COLOR)
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(contentPi)
                    .setOngoing(playing)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setStyle(style)
                    .addAction(prevAction)
                    .addAction(toggleAction)
                    .addAction(nextAction)
                    .addAction(stopAction);

            Notification n = b.build();

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTI_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTI_ID, n);
            }
            foregroundOk = true;
        } catch (Throwable t) {
            foregroundOk = false;
            lastError = String.valueOf(t);
            Log.w(TAG, "startForeground failed: " + t);
        }
    }

    /* ---------------- 媒体会话（锁屏 / 蓝牙线控） ---------------- */

    private void ensureMediaSession() {
        if (mediaSession != null) return;
        try {
            mediaSession = new MediaSession(this, "qingyue_reader");
            mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            mediaSession.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { controlFromMedia(ACTION_RESUME); }
                @Override public void onPause() { controlFromMedia(ACTION_PAUSE); }
                @Override public void onSkipToNext() { controlFromMedia(ACTION_NEXT); }
                @Override public void onSkipToPrevious() { controlFromMedia(ACTION_PREV); }
                @Override public void onStop() { controlFromMedia(ACTION_STOP); }
            });
            mediaSession.setActive(true);
        } catch (Throwable t) {
            Log.w(TAG, "ensureMediaSession: " + t);
            mediaSession = null;
        }
    }

    /** 媒体按钮回调：直接驱动播放层，播放层会回调 update 刷新通知 */
    private void controlFromMedia(String action) {
        try {
            NativeTTS t = NativeTTS.instance();
            if (t == null) return;
            if (ACTION_NEXT.equals(action)) t.queueNext();
            else if (ACTION_PREV.equals(action)) t.queuePrev();
            else if (ACTION_PAUSE.equals(action)) t.pauseQueue();
            else if (ACTION_RESUME.equals(action)) t.resumeQueue();
            else if (ACTION_STOP.equals(action)) t.stopQueue();
        } catch (Throwable ignore) { }
    }

    /** 同步播放状态与曲目信息：锁屏界面和耳机线控据此显示播放/暂停 */
    private void syncMediaSession(String title, String text, boolean playing) {
        try {
            int state = playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED;
            long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_STOP;
            PlaybackState ps = new PlaybackState.Builder()
                    .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1.0f)
                    .setActions(actions)
                    .build();
            mediaSession.setPlaybackState(ps);

            MediaMetadata mm = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                            title.isEmpty() ? "轻阅 · 正在朗读" : title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                            text.isEmpty() ? "轻阅听书" : text)
                    .build();
            mediaSession.setMetadata(mm);
        } catch (Throwable ignore) { }
    }

    private void releaseMediaSession() {
        if (mediaSession == null) return;
        try {
            mediaSession.setActive(false);
            mediaSession.release();
        } catch (Throwable ignore) { }
        mediaSession = null;
    }

    private void stopSelfSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                //noinspection deprecation
                stopForeground(true);
            }
        } catch (Throwable ignore) { }
        stopSelf();
    }

    /* ---------------- 唤醒锁 ---------------- */

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qingyue:tts");
                    wakeLock.setReferenceCounted(false);
                }
            }
            // 不加超时：带超时的锁在长时听到 3 小时后会静默失效，
            // 表现就是「听很久之后锁屏会停」。释放由 stop / onDestroy 负责。
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable t) {
            Log.w(TAG, "wakeLock: " + t);
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "qingyue:tts");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable t) {
            // 缺少 CHANGE_WIFI_STATE 或机型限制，忽略即可（有 WakeLock 通常也够）
            Log.w(TAG, "wifiLock: " + t);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignore) { }
        wakeLock = null;
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignore) { }
        wifiLock = null;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
