package com.qingyue.reader;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 更新检查桥接：查 GitHub Releases 最新版，与本地版本比较后回调网页。
 *
 * 设计要点：
 *  1) 用 OkHttp 在后台线程请求，超时 10 秒，失败一律静默（不能因为检查更新拖慢/卡住启动）
 *  2) 结果回主线程再 evaluateJavascript，避免 WebView 线程问题
 *  3) 只提供「查版本 + 打开发布页」两个能力，不自动下载安装——安装权限与来源校验交还用户
 */
public class UpdateBridge {

    private static final String TAG = "UpdateBridge";
    private static final String API_LATEST =
            "https://api.github.com/repos/yellowcat-ai/qingyue-reader/releases/latest";
    private static final String PAGE_RELEASES =
            "https://github.com/yellowcat-ai/qingyue-reader/releases";

    private final Context ctx;
    private final WebView webView;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build();

    public UpdateBridge(Context ctx, WebView webView) {
        this.ctx = ctx;
        this.webView = webView;
    }

    /** 本地版本，形如 1.57.0 */
    @JavascriptInterface
    public String getLocalVersion() {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 异步检查更新。结果通过 window.__updateResult(json) 回调：
     * { ok, hasUpdate, local, remote, name, page, apk }
     * 失败时 ok=false，网页侧自行决定是否提示（启动静默检查不提示）。
     */
    @JavascriptInterface
    public void checkUpdate() {
        try {
            Request req = new Request.Builder()
                    .url(API_LATEST)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "qingyue-reader-update")
                    .build();
            http.newCall(req).enqueue(new Callback() {
                @Override public void onFailure(Call call, IOException e) {
                    Log.w(TAG, "checkUpdate: " + e);
                    emitFail();
                }
                @Override public void onResponse(Call call, Response r) {
                    try {
                        if (!r.isSuccessful() || r.body() == null) { emitFail(); return; }
                        JSONObject o = new JSONObject(r.body().string());
                        String tag = o.optString("tag_name", "");        // app-v1.57
                        String remote = versionOf(tag);
                        String local = getLocalVersion();
                        boolean hasUpdate = compare(remote, local) > 0;

                        // 从 assets 里找 apk 直链（发布页更稳妥，这里只作备用信息）
                        String apk = "";
                        JSONArray assets = o.optJSONArray("assets");
                        if (assets != null) {
                            for (int i = 0; i < assets.length(); i++) {
                                JSONObject a = assets.optJSONObject(i);
                                if (a != null && a.optString("name", "").endsWith(".apk")) {
                                    apk = a.optString("browser_download_url", "");
                                    break;
                                }
                            }
                        }

                        JSONObject res = new JSONObject();
                        res.put("ok", true);
                        res.put("hasUpdate", hasUpdate);
                        res.put("local", local);
                        res.put("remote", remote);
                        res.put("name", o.optString("name", ""));
                        res.put("page", o.optString("html_url", PAGE_RELEASES));
                        res.put("apk", apk);
                        emit(res.toString());
                    } catch (Throwable t) {
                        Log.w(TAG, "parse update: " + t);
                        emitFail();
                    }
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "checkUpdate start: " + t);
            emitFail();
        }
    }

    /** 用系统浏览器打开发布页：下载、安装权限都交给用户，避免隐式安装风险 */
    @JavascriptInterface
    public void openReleasePage(String url) {
        final String target = (url == null || !url.startsWith("https://")) ? PAGE_RELEASES : url;
        main.post(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(i);
            } catch (Throwable t) {
                Log.w(TAG, "openReleasePage: " + t);
            }
        });
    }

    private void emitFail() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", false);
            emit(o.toString());
        } catch (Throwable ignore) { }
    }

    private void emit(final String json) {
        main.post(() -> {
            try {
                webView.evaluateJavascript(
                        "window.__updateResult&&window.__updateResult(" + json + ")", null);
            } catch (Throwable t) {
                Log.w(TAG, "emit: " + t);
            }
        });
    }

    /** app-v1.57 → 1.57 */
    private static String versionOf(String tag) {
        if (tag == null) return "";
        int i = tag.indexOf('v');
        return i >= 0 ? tag.substring(i + 1).trim() : tag.trim();
    }

    /** 逐段比较版本号，a>b 返回正数，相等返回 0 */
    private static int compare(String a, String b) {
        int[] x = parts(a), y = parts(b);
        for (int i = 0; i < 3; i++) {
            if (x[i] != y[i]) return x[i] - y[i];
        }
        return 0;
    }

    private static int[] parts(String v) {
        int[] out = new int[3];
        if (v == null) return out;
        String[] seg = v.split("\\.");
        for (int i = 0; i < 3 && i < seg.length; i++) {
            try { out[i] = Integer.parseInt(seg[i].trim()); } catch (Throwable ignore) { }
        }
        return out;
    }
}
