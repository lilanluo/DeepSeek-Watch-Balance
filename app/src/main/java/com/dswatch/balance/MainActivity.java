package com.dswatch.balance;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    /** 5 分钟内重复进入不重新拉取 */
    private static final long THROTTLE = 5 * 60 * 1000L;
    /** 自动刷新间隔：每分钟一次 */
    private static final long AUTO_REFRESH_MS = 60 * 1000L;
    static final String TAG = "dswatch";

    private WebView ui;
    private WebView auth;
    /** 临时：读一次网页端 localStorage，看看账号名存在哪 */
    private boolean profileLoading = false;
    /** 上次退到后台的时间，用来决定回前台要不要重播进度条动画 */
    private long pausedAt = 0L;
    private FrameLayout root;
    private Store store;
    /** 已经超时/退回，就不再往主页弹二维码了 */
    private boolean qrFallback = false;
    /** 预加载时抓到的二维码，用户一点就直接给，不用再等一遍 */
    private String lastQr = null;
    private long lastQrAt = 0L;
    /** 用户是否已经点了「扫码登录」，没点就不要弹卡片 */
    private boolean loginVisible = false;
    /** 预加载失败（没抓到二维码），下次点击时重来一遍 */
    private boolean qrFailed = false;
    /** 扫码后盯一下页面有没有跳回平台，跳了却拿不到 token 就把页面亮出来 */
    private boolean watchOn = false;

    private final Runnable qrWatch = new Runnable() {
        public void run() {
            if (auth == null || !loginVisible || store.token() != null) {
                watchOn = false;
                return;
            }
            String u = auth.getUrl();
            if (u != null && u.indexOf("open.weixin.qq.com") < 0) {
                // 已经离开扫码页，说明微信把 code 回调过来了，再给 8 秒抓 token
                Log.i(TAG, "left weixin page, wait token: " + (u.length() > 80 ? u.substring(0, 80) : u));
                main.postDelayed(new Runnable() {
                    public void run() {
                        watchOn = false;
                        if (auth != null && loginVisible && store.token() == null) {
                            Log.w(TAG, "callback but no token, login timeout");
                            loginTimeout();
                        }
                    }
                }, 8000);
                return;
            }
            main.postDelayed(this, 3000);
        }
    };

    private void startQrWatch() {
        if (watchOn) return;
        watchOn = true;
        main.postDelayed(qrWatch, 3000);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newSingleThreadExecutor();

    private volatile boolean loading = false;
    /** 刷新进行中又点了刷新：等这次结束后补一次，别把 UI 的「正在刷新」晾在那儿 */
    private volatile boolean manualPending = false;
    /** 页面里的浮层（面板/弹窗/个人页）是否打开，决定返回键行为 */
    private volatile boolean overlay = false;

    /** UI 页是否加载完；没加载完时先把 JS 命令排队，否则会抛 ReferenceError */
    private boolean uiReady = false;
    private final List<String> jsQueue = new ArrayList<String>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        store = new Store(this);
        store.resetViewOnLaunch();   // 每次进入都回到「今天 / 全部」

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        try {
            ui = buildUi();
            root.addView(ui, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable t) {
            // 极少数表 ROM 把 WebView 裁掉了，给个明确的提示而不是直接闪退
            TextView tv = new TextView(this);
            tv.setText("系统缺少 WebView 组件\n无法运行本应用");
            tv.setTextColor(0xFFB9B9C3);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setGravity(Gravity.CENTER);
            root.addView(tv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        setContentView(root);
        immersive();
        applyKeepScreenOn();
    }

    // ------------------------------------------------------------ UI WebView

    private WebView buildUi() {
        WebView w = new WebView(this);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(false);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setTextZoom(100);
        s.setMediaPlaybackRequiresUserGesture(true);

        w.setBackgroundColor(Color.BLACK);
        w.setVerticalScrollBarEnabled(false);
        w.setHorizontalScrollBarEnabled(false);
        w.setOverScrollMode(View.OVER_SCROLL_NEVER);
        w.setLongClickable(false);
        w.setHapticFeedbackEnabled(false);
        // 关掉系统给 WebView 画的焦点高亮，否则点按钮会闪一圈黄框
        w.setDefaultFocusHighlightEnabled(false);

        w.addJavascriptInterface(new Bridge(), "Native");

        w.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return true;   // 本地 UI 不允许跳转
            }

            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                uiReady = false;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                uiReady = true;
                for (int i = 0; i < jsQueue.size(); i++) {
                    v.evaluateJavascript(jsQueue.get(i), null);
                }
                jsQueue.clear();
            }
        });
        w.setWebChromeClient(new WebChromeClient());
        w.loadUrl("file:///android_asset/ui/index.html");
        return w;
    }

    private void js(final String code) {
        main.post(new Runnable() {
            public void run() {
                if (ui == null) return;
                if (!uiReady) {
                    jsQueue.add(code);   // 等 onPageFinished 之后一起补发
                    return;
                }
                ui.evaluateJavascript(code, null);
            }
        });
    }

    /** 一次刷新收尾：复位 loading，并把排队的手动刷新补上 */
    private void afterRefresh() {
        loading = false;
        if (manualPending) {
            manualPending = false;
            doRefresh(true);
        }
    }

    // ------------------------------------------------------------ 自动刷新
    // 前台时每分钟静默刷新一次；退到后台 onPause 会停掉，避免空转耗电

    private final Runnable autoRefreshTick = new Runnable() {
        public void run() {
            if (store.autoRefresh() && store.token() != null) {
                doRefresh(false, true);
            }
            scheduleAutoRefresh();
        }
    };

    private void scheduleAutoRefresh() {
        main.removeCallbacks(autoRefreshTick);
        if (store.autoRefresh() && store.token() != null) {
            main.postDelayed(autoRefreshTick, AUTO_REFRESH_MS);
        }
    }

    private void stopAutoRefresh() {
        main.removeCallbacks(autoRefreshTick);
    }

    // ------------------------------------------------------------- 登录流程

    private void startLogin() {
        if (auth != null) return;

        // 换账号时不能带着上个账号的 cookie，否则可能直接以旧身份登录
        CookieManager.getInstance().removeAllCookies(null);
        CookieManager.getInstance().flush();

        auth = new WebView(this);
        WebSettings s = auth.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        // 电脑版登录页才有二维码；viewport 由 inject.js 覆写成 1024css 宽再整体缩放
        s.setUserAgentString(Api.UA_DESKTOP);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        CookieManager.getInstance().setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= 21) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(auth, true);
        }

        auth.setBackgroundColor(Color.BLACK);
        auth.setDefaultFocusHighlightEnabled(false);
        auth.addJavascriptInterface(new TokenBridge(), "DSBridge");

        auth.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                return false;
            }

            @Override
            public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
                // 扫码后微信会跳到 platform.deepseek.com/sign_in?code=...，这条日志能看出跳没跳
                Log.i(TAG, "auth page: " + (url.length() > 110 ? url.substring(0, 110) : url));
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                try {
                    v.evaluateJavascript(asset("inject.js"), null);
                } catch (Exception ignored) {
                }
            }
        });
        auth.setWebChromeClient(new WebChromeClient());

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        // 放到 UI 下面：登录页在后台自己跑，用户看到的还是主页
        root.addView(auth, 0, lp);

        qrFallback = false;
        lastQr = null;
        lastQrAt = 0L;
        qrFailed = false;
        Log.i(TAG, "login: load sign_in");
        auth.loadUrl(Api.BASE + "/sign_in");
    }

    private void cancelLogin() {
        if (auth != null) {
            root.removeView(auth);
            auth.destroy();
            auth = null;
        }
        qrFallback = false;
        loginVisible = false;
        watchOn = false;
        lastQr = null;
        lastQrAt = 0L;
        js("App.hideQr()");
    }

    /** 抓不到二维码或抓不到 token：不亮网页，提示超时，并在后台重新预加载登录页 */
    private void loginTimeout() {
        if (auth == null || qrFallback) return;
        qrFallback = true;
        Log.w(TAG, "login timeout, show toast");
        cancelLogin();
        js("App.onLoginTimeout()");
        // 超时后后台重新加载一次登录页，否则下次点「扫码登录」又要重新加载网页，会一直卡
        if (store.token() == null) startLogin();
    }

    private void onToken(String token) {
        if (token == null) return;
        token = token.trim();
        if (token.length() < 20 || token.length() > 4000) {
            Log.w(TAG, "token rejected, len=" + token.length());
            return;
        }
        if (!token.matches("[A-Za-z0-9_\\-\\.=+\\/:]+")) {
            Log.w(TAG, "token rejected, unexpected chars");
            return;
        }
        Log.i(TAG, "token accepted, len=" + token.length());

        store.setToken(token);
        CookieManager.getInstance().flush();   // 把登录页的 cookie 落盘，重启后仍然可用
        Log.i(TAG, "token captured, len=" + token.length());
        cancelLogin();
        js("App.onLoggedIn()");
        doRefresh(true);
        loadProfile();
    }

    /** 账号资料（昵称 / 头像 / 手机号）：一个接口全覆盖，取到就缓存，换账号才重取 */
    private void loadProfile() {
        final String token = store.token();
        if (token == null || profileLoading) return;
        profileLoading = true;
        final String cookie = CookieManager.getInstance().getCookie(Api.BASE);
        pool.execute(new Runnable() {
            public void run() {
                try {
                    JSONObject p = Api.fetchProfile(token, cookie);
                    JSONObject idp = p.optJSONObject("id_profile");
                    String name = idp == null ? "" : idp.optString("name", "").trim();
                    String pic = idp == null ? "" : idp.optString("picture", "");
                    String phone = p.optString("mobile_number", "");
                    String email = p.optString("email", "");
                    if (name.length() > 0 && name.length() <= 24) store.setUserName(name);
                    if (pic.indexOf("http") == 0) syncAvatar(pic);
                    if (phone.length() > 0) store.setUserPhone(phone);
                    if (email.length() > 0) store.setUserEmail(email);
                    Log.i(TAG, "profile: name=" + name + " phone=" + phone + " email=" + email);
                    main.post(new Runnable() {
                        public void run() {
                            js("App.onState()");
                        }
                    });
                } catch (Exception e) {
                    Log.w(TAG, "profile failed: " + e);
                } finally {
                    profileLoading = false;
                }
            }
        });
    }

    // -------------------------------------------------------------- 头像缓存

    /** 给界面的头像地址：优先本地文件，没有本地缓存才退回网络地址 */
    private String avatarUri() {
        String p = store.avatarPath();
        if (p != null && new File(p).length() > 0) return "file://" + p;
        String u = store.userAvatar();
        return u == null ? "" : u;
    }

    /**
     * 同步头像：
     * 1) 本地已有缓存、且网络地址没变 → 直接用，什么都不做
     * 2) 网络地址变了或本地没图 → 下载，比对内容指纹
     * 3) 内容一样 → 只更新记录的地址，不动文件
     * 4) 内容不一样 → 写新文件、删旧的，推状态给界面
     */
    private void syncAvatar(final String url) {
        if (url == null || !url.startsWith("http")) return;
        final String localPath = store.avatarPath();
        final boolean hasLocal = localPath != null && new File(localPath).length() > 0;
        if (hasLocal && url.equals(store.userAvatar())) return;   // 缓存命中，跳过

        pool.execute(new Runnable() {
            public void run() {
                try {
                    byte[] data = Api.fetchImage(url);
                    if (data == null || data.length == 0) return;
                    String sum = md5(data);
                    boolean same = hasLocal && sum.equals(store.avatarMd5());
                    if (!same) {
                        File dir = new File(getFilesDir(), "avatar");
                        if (!dir.exists()) dir.mkdirs();
                        File f = new File(dir, "avatar_" + sum + ".png");
                        FileOutputStream fo = new FileOutputStream(f);
                        fo.write(data);
                        fo.close();
                        // 文件名带指纹，换了图 URL 就会变，WebView 不会命中旧图缓存
                        if (localPath != null && !localPath.equals(f.getAbsolutePath())) {
                            new File(localPath).delete();
                        }
                        store.setAvatarPath(f.getAbsolutePath());
                        store.setAvatarMd5(sum);
                        Log.i(TAG, "avatar cached: " + f.getAbsolutePath() + " (" + data.length + "B)");
                    }
                    store.setUserAvatar(url);      // 地址总是记最新的，图一样就不重写文件
                    if (!same) {
                        main.post(new Runnable() {
                            public void run() {
                                js("App.onState()");
                            }
                        });
                    }
                } catch (Exception e) {
                    Log.w(TAG, "avatar sync failed: " + e);
                }
            }
        });
    }

    private void clearAvatar() {
        String p = store.avatarPath();
        if (p != null) new File(p).delete();
        store.setAvatarPath(null);
        store.setAvatarMd5(null);
        store.setUserAvatar(null);
    }

    private static String md5(byte[] b) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    // -------------------------------------------------------------- 取数逻辑

    private void doRefresh(final boolean manual) {
        doRefresh(manual, false);
    }

    /** silent=true 用于自动刷新：绕过节流，但不在 UI 上显示「正在刷新」指示器 */
    private void doRefresh(final boolean manual, final boolean silent) {
        final String token = store.token();
        if (token == null) {
            js("App.onLoggedOut()");
            return;
        }
        if (loading) {
            if (manual) manualPending = true;   // 不丢这次刷新，等当前请求结束后补上
            return;
        }

        long now = System.currentTimeMillis();
        if (!manual && !silent && store.cache() != null && now - store.cacheAt() < THROTTLE) {
            js("App.onState()");
            return;
        }

        if (!online()) {
            js("App.onError('offline')");
            return;
        }

        loading = true;
        if (manual && !silent) js("App.onRefreshing()");

        final String sel = store.selectedKey();
        final String cookie = CookieManager.getInstance().getCookie(Api.BASE);
        pool.execute(new Runnable() {
            public void run() {
                try {
                    final JSONObject data = Api.fetchAll(token, sel, cookie, store.range());
                    store.setCache(data.toString(), System.currentTimeMillis());
                    main.post(new Runnable() {
                        public void run() {
                            js("App.onData(" + data.toString() + ")");
                            afterRefresh();
                        }
                    });
                } catch (Api.AuthError e) {
                    Log.w(TAG, "refresh: 401 unauthorized");
                    main.post(new Runnable() {
                        public void run() {
                            // 凭证已失效：本地 token / cookie 一起清掉，
                            // 否则每次进前台都会拿旧 token 再撞一次 401
                            store.clearToken();
                            clearAvatar();
                            CookieManager.getInstance().removeAllCookies(null);
                            CookieManager.getInstance().flush();
                            manualPending = false;
                            js("App.onError('auth')");
                            afterRefresh();
                        }
                    });
                } catch (Api.WafError e) {
                    Log.w(TAG, "refresh: blocked by waf");
                    main.post(new Runnable() {
                        public void run() {
                            js("App.onError('waf')");
                            afterRefresh();
                        }
                    });
                } catch (final Exception e) {
                    Log.w(TAG, "refresh failed: " + e);
                    main.post(new Runnable() {
                        public void run() {
                            js("App.onError('" + (online() ? "parse" : "offline") + "')");
                            afterRefresh();
                        }
                    });
                }
            }
        });
    }

    private boolean online() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Exception e) {
            return true;   // 判断不了就让它去试
        }
    }

    private void applyKeepScreenOn() {
        if (store.keepScreenOn()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    /** 二维码界面把亮度拉到最大，离开恢复系统亮度 */
    private void setMaxBrightness(boolean max) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.screenBrightness = max ? 1.0f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {
        }
    }

    private void immersive() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) immersive();
    }

    @Override
    public void onBackPressed() {
        if (auth != null) {
            cancelLogin();
            return;
        }
        if (overlay) {                     // 浮层开着时先关浮层，不要直接退出
            js("Back.close()");
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        pausedAt = System.currentTimeMillis();
        stopAutoRefresh();   // 退到后台停止自动刷新，省电
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyKeepScreenOn();
        // 从后台回来也算「进入 App」：范围/Key 归位到「今天 / 全部」，
        // 若范围变了就把新状态推给界面，并强制按今天重新取数
        boolean reset = store.resetViewOnLaunch();
        if (reset && store.token() != null) js("App.onState()");
        if (store.token() != null) {
            // 从后台回来超过 15 秒，进度条重播一次「从 0 走到当前」
            if (pausedAt > 0 && System.currentTimeMillis() - pausedAt > 15000L) {
                js("App.replayBar()");
            }
            // 每次进入 App 都强制重新取数：manual 绕过缓存节流，silent 不闪「正在刷新」指示器；
            // 若恰好有请求在跑，manualPending 会保证这次刷新不丢
            doRefresh(true, true);
            if (store.userName() == null || store.userPhone() == null) loadProfile();
            // 本地还没有头像缓存、但记过网络地址时，补一次下载（下载完会推状态刷新）
            if (store.avatarPath() == null && store.userAvatar() != null) syncAvatar(store.userAvatar());
            scheduleAutoRefresh();
        } else if (auth == null) {
            // 未登录时预加载登录页：等用户点「扫码登录」时二维码已经准备好了
            startLogin();
        }
    }

    @Override
    protected void onDestroy() {
        pool.shutdownNow();
        if (auth != null) {
            root.removeView(auth);
            auth.destroy();
            auth = null;
        }
        if (ui != null) {
            root.removeView(ui);
            ui.destroy();
            ui = null;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 桥接

    class Bridge {

        @JavascriptInterface
        public String getState() {
            JSONObject o = new JSONObject();
            try {
                o.put("loggedIn", store.token() != null);
                o.put("keepOn", store.keepScreenOn());
                o.put("dark", store.dark());
                o.put("autoRefresh", store.autoRefresh());
                o.put("selected", store.selectedKey());
                o.put("range", store.range());
                o.put("cacheAt", store.cacheAt());
                o.put("userName", store.userName() == null ? "" : store.userName());
                o.put("userAvatar", avatarUri());
                o.put("userPhone", store.userPhone() == null ? "" : store.userPhone());
                o.put("userEmail", store.userEmail() == null ? "" : store.userEmail());
            } catch (Exception e) {
                return "{\"loggedIn\":false,\"keepOn\":true,\"selected\":\"\"}";
            }
            try {
                // 缓存坏了不影响登录态，否则会莫名其妙退回未登录页
                String cache = store.cache();
                if (cache != null) o.put("data", new JSONObject(cache));
            } catch (Exception ignored) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public void refresh() {
            main.post(new Runnable() {
                public void run() {
                    doRefresh(true);
                }
            });
        }

        /** 切换统计时间范围：落盘后立刻按新范围重新取数 */
        @JavascriptInterface
        public void setRange(final String range) {
            main.post(new Runnable() {
                public void run() {
                    store.setRange(range);
                    doRefresh(true);
                }
            });
        }

        @JavascriptInterface
        public void login() {
            main.post(new Runnable() {
                public void run() {
                    Log.i(TAG, "login: tap");
                    loginVisible = true;
                    long now = System.currentTimeMillis();
                    // 预加载已经把二维码抓好了，直接给，不用再等一遍
                    if (lastQr != null && now - lastQrAt < 180000L) {
                        js("App.onQr(" + JSONObject.quote(lastQr) + ")");
                        startQrWatch();
                        return;
                    }
                    if (auth == null || qrFailed) {
                        if (auth != null) cancelLogin();
                        loginVisible = true;   // cancelLogin 会复位，这里再置回来
                        startLogin();
                    }
                    // 页面还在加载：等 qr() 回调，loginVisible 已是 true，会直接推给界面
                }
            });
        }

        @JavascriptInterface
        public void cancelLogin() {
            main.post(new Runnable() {
                public void run() {
                    MainActivity.this.cancelLogin();
                }
            });
        }

        @JavascriptInterface
        public void logout() {
            store.clearToken();
            clearAvatar();   // 头像按账号缓存，退出时一起清掉，换号不会串头像
            main.post(new Runnable() {
                public void run() {
                    // 不清 cookie，换个账号登录会顶着上一个账号的身份
                    CookieManager.getInstance().removeAllCookies(null);
                    CookieManager.getInstance().flush();
                }
            });
            js("App.onLoggedOut()");
        }

        @JavascriptInterface
        public void clearSelection() {
            store.setSelectedKey("");
        }

        /** 左滑返回桌面：退到后台，不销毁应用（失败则直接结束） */
        @JavascriptInterface
        public void goHome() {
            Log.i(TAG, "goHome: swipe to desktop");
            main.post(new Runnable() {
                public void run() {
                    if (!moveTaskToBack(true)) {
                        finish();
                    }
                }
            });
        }

        @JavascriptInterface
        public void setOverlay(final boolean on) {
            overlay = on;
        }

        @JavascriptInterface
        public void setBrightness(final boolean max) {
            main.post(new Runnable() {
                public void run() {
                    setMaxBrightness(max);
                }
            });
        }

        /** 点开关时给一下触感；没有马达或系统关掉了就安静跳过 */
        @JavascriptInterface
        public void vibrate() {
            try {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v == null || !v.hasVibrator()) return;
                v.vibrate(VibrationEffect.createOneShot(16, VibrationEffect.DEFAULT_AMPLITUDE));
            } catch (Throwable ignored) {
            }
        }

        @JavascriptInterface
        public void setDark(final boolean on) {
            store.setDark(on);
        }

        @JavascriptInterface
        public void setKeepOn(final boolean on) {
            store.setKeepScreenOn(on);
            main.post(new Runnable() {
                public void run() {
                    applyKeepScreenOn();
                }
            });
        }

        @JavascriptInterface
        public void setAutoRefresh(final boolean on) {
            store.setAutoRefresh(on);
            main.post(new Runnable() {
                public void run() {
                    scheduleAutoRefresh();   // 开关变化后立即重新调度
                }
            });
        }

        @JavascriptInterface
        public void selectKey(final String id) {
            store.setSelectedKey(id);
            js("App.onState()");
        }

        @JavascriptInterface
        public void deleteKey(final String id, final String name, final long createdAt,
                              final String sensitiveId) {
            // JavascriptInterface 跑在 JavaBridge 线程，CookieManager 必须在主线程取值，
            // 否则轻则拿到空 cookie，重则直接抛异常把删除流程断掉
            main.post(new Runnable() {
                public void run() {
                    final String token = store.token();
                    if (token == null) {
                        js("App.onError('auth')");
                        return;
                    }
                    js("App.onDeleting()");
                    final String cookie = CookieManager.getInstance().getCookie(Api.BASE);
                    pool.execute(new Runnable() {
                        public void run() {
                            try {
                                Api.deleteKey(token, id, name, createdAt, sensitiveId, cookie);
                                main.post(new Runnable() {
                                    public void run() {
                                        js("App.onDeleted()");
                                        doRefresh(true);
                                    }
                                });
                            } catch (final Exception e) {
                                Log.w(TAG, "delete failed: " + e);
                                main.post(new Runnable() {
                                    public void run() {
                                        js("App.onDeleteFailed()");
                                    }
                                });
                            }
                        }
                    });
                }
            });
        }
    }

    /** 只用于登录页：接住网页自己发出的 Bearer token */
    class TokenBridge {
        @JavascriptInterface
        public void token(final String t) {
            main.post(new Runnable() {
                public void run() {
                    onToken(t);
                }
            });
        }

        /** 登录页里抓到的二维码（dataURL 或图片地址），转给主页弹出来 */
        @JavascriptInterface
        public void qr(final String data) {
            // dataURL 通常几十 KB，普通图片地址只有几十个字符，别用一个阈值卡死
            if (data == null || data.length() < 20) return;
            if (data.indexOf("data:image") != 0 && data.indexOf("http") != 0) return;
            lastQr = data;
            lastQrAt = System.currentTimeMillis();
            if (!loginVisible) return;   // 预加载阶段只缓存，不弹卡片
            main.post(new Runnable() {
                public void run() {
                    if (auth == null || qrFallback) return;
                    js("App.onQr(" + JSONObject.quote(data) + ")");
                    startQrWatch();
                }
            });
        }

        /** 页面里找不到二维码，超时提示 */
        @JavascriptInterface
        public void fallback() {
            main.post(new Runnable() {
                public void run() {
                    // 预加载阶段抓不到就先记着，别突然提示超时
                    if (!loginVisible) {
                        qrFailed = true;
                        return;
                    }
                    loginTimeout();
                }
            });
        }

        @JavascriptInterface
        public void log(final String msg) {
            if (msg == null) return;
            Log.i(TAG, "web: " + (msg.length() > 1500 ? msg.substring(0, 1500) : msg));
        }
    }

    // ---------------------------------------------------------------- 工具

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private String asset(String name) {
        try {
            InputStream in = getAssets().open(name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }
}
