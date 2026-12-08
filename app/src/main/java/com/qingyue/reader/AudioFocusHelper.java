package com.qingyue.reader;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 音频焦点管理（v1.56）。
 *
 * 修复的问题：v1.55 及以前从未 requestAudioFocus，只给 MediaPlayer 设了 USAGE_MEDIA。
 * 处于焦点契约之外的后果是——微信/短信/系统通知的提示音（以 AUDIOFOCUS_GAIN_TRANSIENT
 * 请求焦点）、来电、语音助手一出现，系统按机型差异把我们的播放器暂停或静音，
 * 但**不会**回调 onCompletion；而朗读队列完全依赖 onCompletion 推进，
 * 于是队列僵死当前句，只能等 120 秒看门狗重读。用户感知就是「来个通知听书就断了」。
 *
 * 现在主动进入焦点契约：
 *   LOSS_TRANSIENT / LOSS_TRANSIENT_CAN_DUCK → 暂停当前播放器，等提示音结束
 *   GAIN                                       → 从暂停处原地续播，不重建队列、不重念整句
 *   LOSS（永久）                               → 上层暂停，保留队列与位置
 *
 * 注意：CAN_DUCK 也按「暂停」处理。听书不是背景音乐，音量被压低再接回来
 * 会有明显的音量突变，用户更容易误判为「断了」。
 */
public class AudioFocusHelper {

    private static final String TAG = "QingyueFocus";

    /** 焦点变化回调，全部在主线程触发 */
    public interface Listener {
        void onFocusPause();

        void onFocusResume();

        void onFocusLoss();
    }

    private final AudioManager am;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager.OnAudioFocusChangeListener changeListener;

    private AudioFocusRequest request;      // API 26+ 的请求对象，abandon 时要复用同一个
    private Listener listener;
    private volatile boolean held = false;
    private volatile boolean pausedByFocus = false;

    public AudioFocusHelper(Context ctx) {
        AudioManager a = null;
        try {
            a = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
        } catch (Throwable t) {
            Log.w(TAG, "AudioManager: " + t);
        }
        am = a;
        changeListener = new AudioManager.OnAudioFocusChangeListener() {
            @Override
            public void onAudioFocusChange(int focusChange) {
                switch (focusChange) {
                    case AudioManager.AUDIOFOCUS_GAIN:
                        // 提示音 / 来电结束：把声音接回去
                        if (!pausedByFocus) return;
                        pausedByFocus = false;
                        main.post(new Runnable() {
                            @Override public void run() {
                                Listener l = listener;
                                if (l == null) return;
                                try { l.onFocusResume(); } catch (Throwable t) { Log.w(TAG, "resume: " + t); }
                            }
                        });
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        // 通知提示音、通话、其他 App 短时播放：先让路，等 GAIN 再续
                        if (pausedByFocus) return;
                        pausedByFocus = true;
                        main.post(new Runnable() {
                            @Override public void run() {
                                Listener l = listener;
                                if (l == null) return;
                                try { l.onFocusPause(); } catch (Throwable t) { Log.w(TAG, "pause: " + t); }
                            }
                        });
                        break;
                    case AudioManager.AUDIOFOCUS_LOSS:
                        // 永久丢失：通常另一个媒体应用开始播放，暂停并保留位置
                        pausedByFocus = false;
                        held = false;
                        main.post(new Runnable() {
                            @Override public void run() {
                                Listener l = listener;
                                if (l == null) return;
                                try { l.onFocusLoss(); } catch (Throwable t) { Log.w(TAG, "loss: " + t); }
                            }
                        });
                        break;
                    default:
                        break;
                }
            }
        };
    }

    /**
     * 请求音频焦点。重复请求是幂等的。
     *
     * @return true = 已持有焦点（进入契约）；false = 系统拒绝或异常，
     *         此时退回 v1.55 的行为（不接管焦点，也不会因此中断朗读）
     */
    public boolean request(Listener l) {
        listener = l;
        if (am == null) return false;
        if (held) return true;
        boolean ok = false;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                request = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attrs)
                        // 让系统在 CAN_DUCK 时等我们自行暂停，而不是自动压低音量
                        .setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener(changeListener, main)
                        .build();
                ok = am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            } else {
                ok = am.requestAudioFocus(changeListener, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            }
        } catch (Throwable t) {
            Log.w(TAG, "request: " + t);
            ok = false;
        }
        held = ok;
        pausedByFocus = false;
        if (!ok) Log.w(TAG, "焦点未授予，按旧行为播放（不做焦点接管）");
        return ok;
    }

    /** 朗读结束 / 停止时调用：交还焦点，后续不会再收到回调 */
    public void abandon() {
        pausedByFocus = false;
        if (!held || am == null) return;
        held = false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && request != null) {
                am.abandonAudioFocusRequest(request);
            } else {
                am.abandonAudioFocus(changeListener);
            }
        } catch (Throwable t) {
            Log.w(TAG, "abandon: " + t);
        }
    }

    public boolean isHeld() {
        return held;
    }

    /** 当前是否因焦点被占而暂停（不是用户点的暂停） */
    public boolean isPausedByFocus() {
        return pausedByFocus;
    }
}
