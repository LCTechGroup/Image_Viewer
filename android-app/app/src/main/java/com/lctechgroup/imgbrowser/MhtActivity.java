package com.lctechgroup.imgbrowser;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

// MHT/MHTML 网页归档浏览页。
// 两种解码方式：
//   原生 = 落成 .mht 交给 WebView 自己的 MHTML 读取器（Chromium 只可靠渲染自己生成的归档）
//   内置 = 用 MhtDoc 自行解析 MIME，把资源写到 cache 目录、重写引用后加载，兼容性更好
// 界面（返回 / 标题 / 屏幕常亮 / 三点菜单 / 进度 / 回到顶部）全部走原生控件。
public class MhtActivity extends Activity {

    public static final String EX_TREE = "tree";
    public static final String EX_ID = "id";
    public static final String EX_NAME = "name";
    public static final String EX_SETTINGS = "settings";
    public static final String EX_LIST = "list";   // 同目录其它归档：[{id,name}]
    public static final String EX_INDEX = "index";
    private static final int REQ_SAVE = 2001;
    private static final String PREF_WAKE_LAST = "mhtWakeLast";

    private String curTree;
    private String curId;
    private String curName;
    private org.json.JSONArray sibList;
    private int sibIndex = 0;
    private TextView listBtn;
    private FrameLayout listWrap;

    private WebView web;
    private TextView title;
    private TextView wakeBtn;
    private TextView moreBtn;
    private FrameLayout wakeWrap;
    private SunView wakeSun;
    private TextView progPill;
    private TextView topBtn;
    private MhtScrollBar scrollBar;
    private LinearLayout topBar;
    private FrameLayout root;
    private FrameLayout stage;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private String posKey = null;

    private byte[] raw;
    private MhtDoc doc;
    private File workDir;
    private File nativeFile;
    private int loadGen = 0;
    private String archiveUrl = null;
    private String decodeMode = "native";
    private boolean mhtWake = true;
    private boolean mhtDecodeRemember = false;
    private boolean chromeOn = true;
    private boolean scrollRestored = false;
    private boolean stringFallbackTried = false;
    private float scrollRatio = 0f;

    private byte[] pendingSave;
    private String pendingName;

    private final Runnable saveScrollTask = new Runnable() {
        @Override
        public void run() {
            saveScrollRatio();
        }
    };
    private final Runnable progTask = new Runnable() {
        @Override
        public void run() {
            updateProgress();
        }
    };
    // 常驻轮询：进度条/百分比靠它刷新
    private final Runnable progTick = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            if (web != null && !isFinishing()) ui.postDelayed(this, 150);
        }
    };

    public MhtActivity() {
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // 每个归档单独记住菜单里切过的解码方式（切页/重启后仍生效）
    private String decodeKey() {
        return "mhtDecode:" + TaskBall.hash(curTree + "|" + curId);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        MainActivity.paintSystemBars(w);
        MainActivity.setDecorFits(w, false);

        prefs = getSharedPreferences("app", MODE_PRIVATE);
        curTree = getIntent().getStringExtra(EX_TREE);
        curId = getIntent().getStringExtra(EX_ID);
        curName = getIntent().getStringExtra(EX_NAME);
        try {
            String lj = getIntent().getStringExtra(EX_LIST);
            if (lj != null && lj.length() > 0) sibList = new org.json.JSONArray(lj);
        } catch (Exception ignored) {
        }
        sibIndex = getIntent().getIntExtra(EX_INDEX, 0);
        posKey = TaskBall.mposKey(curTree, curId);
        publishExitIndex();

        // 阅读器设置：decode（原生/内置）、decodeMem（是否按归档记住切换）、wake、uiDefault
        boolean decodeRemember = false;
        String settingsJson = getIntent().getStringExtra(EX_SETTINGS);
        if (settingsJson != null && settingsJson.length() > 0) {
            try {
                org.json.JSONObject s = new org.json.JSONObject(settingsJson);
                String dm = s.optString("decode", "");
                if ("builtin".equals(dm) || "native".equals(dm)) decodeMode = dm;
                if (s.has("decodeMem") && !s.isNull("decodeMem")) decodeRemember = s.getBoolean("decodeMem");
                if (s.has("wake") && !s.isNull("wake")) mhtWake = s.getBoolean("wake");
                else mhtWake = prefs.getBoolean(PREF_WAKE_LAST, true);
                if (s.has("uiDefault") && !s.isNull("uiDefault")) chromeOn = s.getBoolean("uiDefault");
            } catch (Exception ignored) {
            }
        } else {
            mhtWake = prefs.getBoolean(PREF_WAKE_LAST, true);
        }
        mhtDecodeRemember = decodeRemember;
        // 只有开启「记住解码方式」时才用按归档存的记录；关时每次按设置里的默认值打开
        if (decodeRemember) {
            String remembered = prefs.getString(decodeKey(), null);
            if ("builtin".equals(remembered) || "native".equals(remembered)) decodeMode = remembered;
        }
        applyWakeFlag();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        applyUiTheme();
        stage = root;

        web = new MhtWebView(this);
        web.setBackgroundColor(Color.WHITE);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        // 本地 file:// 归档必须放开文件访问，否则主文档与内联资源都会被拦截
        web.getSettings().setAllowFileAccess(true);
        web.getSettings().setAllowContentAccess(false);
        lockFileOrigin(web);
        web.getSettings().setLoadWithOverviewMode(true);
        web.getSettings().setUseWideViewPort(true);
        web.getSettings().setBuiltInZoomControls(true);
        web.getSettings().setDisplayZoomControls(false);
        // 自带滚动条又细又不能拖，关掉，用右侧自绘的那条
        web.setVerticalScrollBarEnabled(false);
        web.setHorizontalScrollBarEnabled(false);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                // 归档内链接不跳转外站，保持纯离线浏览
                return true;
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, android.webkit.WebResourceError err) {
                if (!req.isForMainFrame()) return;
                if (!"native".equals(decodeMode)) return;
                if (archiveUrl == null || !archiveUrl.equals(req.getUrl().toString())) return;
                final int gen = loadGen;
                ui.post(new Runnable() {
                    public void run() {
                        if (gen == loadGen && !stringFallbackTried && raw != null) {
                            stringFallbackTried = true;
                            loadAsString(gen);
                        }
                    }
                });
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (archiveUrl == null || url == null || !archiveUrl.equals(url)) return;
                final int gen = loadGen;
                // 每次加载完清掉 WebView 历史：否则切换解码方式 / 播单后
                // canGoBack() 为真，按返回键会一层层退回旧页面，要按很多次才退出
                ui.postDelayed(new Runnable() {
                    public void run() {
                        if (gen == loadGen && web != null) web.clearHistory();
                    }
                }, 800);
                ui.postDelayed(new Runnable() {
                    public void run() {
                        if (gen == loadGen) verifyRendered(gen);
                    }
                }, 400);
                ui.removeCallbacks(progTask);
                ui.postDelayed(progTask, 200);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                result.confirm();
                return true;
            }
        });
        // WebView 的滚动由合成器负责，View 的 onScrollChange 不会稳定回调，改为定时轮询读数
        stage.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        buildChrome();
        setContentView(root);
        setChromeOn(chromeOn);
        setupTapToggle();

        loadArchive();
        attachTaskBall();
        // 应用锁：后台返回按策略验证
        appLock = new AppLock(this, prefs);
        appLock.attach();
        if (AppLock.enabled(prefs) && AppLock.hasPassword(prefs) && appLock.needUnlock()) appLock.lockNow();
    }

    // ============ 顶部栏 / 进度 / 回到顶部 ============

    private void buildChrome() {
        int sbH = 0;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            int sbRes = getResources().getIdentifier("status_bar_height", "dimen", "android");
            sbH = sbRes > 0 ? getResources().getDimensionPixelSize(sbRes) : dp(24);
        }
        int navH = 0;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            int navRes = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            navH = navRes > 0 ? getResources().getDimensionPixelSize(navRes) : 0;
        }
        root.setPadding(0, 0, 0, navH);
        try {
            FrameLayout.LayoutParams wlp = (FrameLayout.LayoutParams) web.getLayoutParams();
            if (wlp != null) { wlp.topMargin = sbH; web.setLayoutParams(wlp); }
        } catch (Throwable ignored) {}
        web.setPadding(0, 0, 0, 0);

        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(6), sbH + dp(4), dp(10), dp(8));
        // 半透明渐变，浮在内容之上：显隐时不改变 WebView 尺寸，避免页面重排抖动
        GradientDrawable barBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                UiTheme.player && UiTheme.light
                        ? new int[]{0xF2FFFFFF, 0x00FFFFFF}
                        : new int[]{0xD9000000, 0x00000000});
        topBar.setBackground(barBg);

        TextView back = new TextView(this);
        back.setText("\u2039");
        back.setTextColor(UiTheme.player ? UiTheme.fg : 0xFFEEEEEE);
        back.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        topBar.addView(back, new LinearLayout.LayoutParams(dp(42), dp(42)));

        title = new TextView(this);
        title.setTextColor(UiTheme.player ? UiTheme.fg : 0xFFDDDDDD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(4), 0, dp(8), 0);
        title.setText(curName);
        topBar.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // 右上角从右往左：屏幕常亮、三点菜单；两者都是 40dp 圆形，样式与其它阅读器一致
        wakeWrap = new FrameLayout(this);
        wakeWrap.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                mhtWake = !mhtWake;
                prefs.edit().putBoolean(PREF_WAKE_LAST, mhtWake).apply();
                applyWakeFlag();
                updateWakeButton();
                toast(mhtWake ? "屏幕常亮已开启" : "屏幕常亮已关闭");
            }
        });
        wakeSun = new SunView(this);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER);
        wakeWrap.addView(wakeSun, slp);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(dp(40), dp(40));
        wlp.rightMargin = dp(8);
        topBar.addView(wakeWrap, wlp);

        moreBtn = chromeButton("\u22EF", 20);
        moreBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showMenu(); }
        });
        topBar.addView(moreBtn, new LinearLayout.LayoutParams(dp(40), dp(40)));
        updateWakeButton();

        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.TOP;
        root.addView(topBar, tlp);

        progPill = new TextView(this);
        progPill.setText("进度：0%");
        progPill.setTextColor(UiTheme.player ? UiTheme.dim : 0xFFCCCCCC);
        progPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        progPill.setPadding(dp(12), dp(5), dp(12), dp(5));
        progPill.setBackground(roundBg(UiTheme.player ? UiTheme.alpha(UiTheme.surf, .9f) : 0xCC141414, 12, UiTheme.player ? UiTheme.line : 0x33FFFFFF, 1));
        progPill.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                progDebug = !progDebug;
                toast(progDebug ? "已显示进度调试信息" : "已隐藏进度调试信息");
                updateProgress();
                return true;
            }
        });
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        plp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        plp.bottomMargin = dp(24);
        stage.addView(progPill, plp);

        topBtn = new TextView(this);
        topBtn.setText("\u2191");
        topBtn.setTextColor(UiTheme.player ? UiTheme.fg : 0xFFEEEEEE);
        topBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        topBtn.setGravity(Gravity.CENTER);
        topBtn.setBackground(roundBg(UiTheme.player ? UiTheme.alpha(UiTheme.surf2, .92f) : 0xE6232323, 23, 0, 0));
        topBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                scrollToTop();
            }
        });
        FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(dp(46), dp(46));
        flp.gravity = Gravity.BOTTOM | Gravity.RIGHT;
        flp.rightMargin = dp(16);
        flp.bottomMargin = dp(84);
        stage.addView(topBtn, flp);

        // 播单键：位置对应文件浏览页的 home 键，列出同目录其它归档
        FrameLayout listWrap = new FrameLayout(this);
        this.listWrap = listWrap;
        listWrap.setBackground(roundBg(UiTheme.player ? UiTheme.alpha(UiTheme.surf2, .92f) : 0xE6232323, 23, 0, 0));
        listWrap.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showPlaylist(); }
        });
        LinesView lv = new LinesView(this);
        listWrap.addView(lv, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(dp(46), dp(46));
        llp.gravity = Gravity.BOTTOM | Gravity.RIGHT;
        llp.rightMargin = dp(16);
        llp.bottomMargin = dp(24);
        stage.addView(listWrap, llp);

        // 右侧可拖动滚动条（不随 UI 显隐，和 Markdown 阅读器一致）
        scrollBar = new MhtScrollBar(this, (MhtWebView) web);
        scrollBar.setListener(new MhtScrollBar.Listener() {
            @Override
            public void onSeek() {
                updateProgress();
                ui.removeCallbacks(progTask);
                ui.postDelayed(progTask, 120);
            }
        });
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(16), FrameLayout.LayoutParams.MATCH_PARENT);
        blp.gravity = Gravity.RIGHT | Gravity.TOP;
        blp.rightMargin = dp(2);
        blp.topMargin = dp(56);
        blp.bottomMargin = dp(86);
        stage.addView(scrollBar, blp);
    }

    private TextView chromeButton(String text, int sp) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(UiTheme.player ? UiTheme.fg : 0xFFEEEEEE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER);
        t.setBackground(roundBg(UiTheme.player ? UiTheme.alpha(UiTheme.surf2, .92f) : 0xE6232323, 20, 0, 0));
        return t;
    }

    private void updateWakeButton() {
        if (wakeWrap == null || wakeSun == null) return;
        if (mhtWake) {
            wakeWrap.setBackground(roundBg(UiTheme.player ? UiTheme.accent : 0xFFFFFFFF, 20, 0, 0));
            wakeSun.setOn(true);
        } else {
            wakeWrap.setBackground(roundBg(UiTheme.player ? UiTheme.alpha(UiTheme.surf2, .92f) : 0xE6232323, 20, 0, 0));
            wakeSun.setOn(false);
        }
    }

    // 太阳图标：和网页端阅读器的 SVG 一致（圆 + 8 条射线），不用 emoji
    private static final class SunView extends View {
        private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private boolean on = false;

        SunView(android.content.Context c) {
            super(c);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        }

        void setOn(boolean b) {
            if (on == b) return;
            on = b;
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float r = Math.min(w, h) / 2f;
            p.setStrokeWidth(r * 0.16f);
            p.setColor(on ? (UiTheme.player ? UiTheme.accentFg : 0xFF111111)
                    : (UiTheme.player ? UiTheme.fg : 0xFFEEEEEE));
            c.drawCircle(cx, cy, r * 0.38f, p);
            float r1 = r * 0.6f, r2 = r * 0.92f;
            for (int i = 0; i < 8; i++) {
                double a = Math.PI * i / 4;
                c.drawLine(
                        cx + (float) Math.cos(a) * r1, cy + (float) Math.sin(a) * r1,
                        cx + (float) Math.cos(a) * r2, cy + (float) Math.sin(a) * r2, p);
            }
        }
    }

    private void applyWakeFlag() {
        if (mhtWake) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // 三条横线图标（播单）
    private static final class LinesView extends View {
        private final android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        LinesView(android.content.Context c) {
            super(c);
            p.setStyle(android.graphics.Paint.Style.STROKE);
            p.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            p.setColor(UiTheme.player ? UiTheme.fg : 0xFFEEEEEE);
        }

        @Override
        protected void onDraw(android.graphics.Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            p.setStrokeWidth(Math.max(2f, h * 0.1f));
            float l = w * 0.06f, r = w * 0.94f;
            c.drawLine(l, h * 0.25f, r, h * 0.25f, p);
            c.drawLine(l, h * 0.5f, r, h * 0.5f, p);
            c.drawLine(l, h * 0.75f, r, h * 0.75f, p);
        }
    }

    /** MHT 阅读器外壳跟随主题（网页内容本身不动） */
    private void applyUiTheme() {
        // 主题以 setTheme 写入的静态值为准，避免 prefs 旧值覆盖（冷启动由 MainActivity 负责 apply/save）
        if (!UiTheme.player) return;
        root.setBackgroundColor(UiTheme.bg);
        int surf = UiTheme.alpha(UiTheme.surf, .94f);
        if (topBar != null) topBar.setBackgroundColor(surf);
    }

    private GradientDrawable roundBg(int color, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), strokeColor);
        return g;
    }

    // 点内容区切换顶栏 / 进度框显隐；右下角回顶键常驻
    private void setupTapToggle() {
        final GestureDetector gd = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                setChromeOn(!chromeOn);
                return true;
            }
        });
        web.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                gd.onTouchEvent(event);
                return false;
            }
        });
    }

    private void setChromeOn(boolean on) {
        chromeOn = on;
        if (topBar != null) topBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (progPill != null) progPill.setVisibility(on ? View.VISIBLE : View.GONE);
        if (topBtn != null) topBtn.setVisibility(on ? View.VISIBLE : View.GONE);
        if (scrollBar != null) scrollBar.setVisibility(on ? View.VISIBLE : View.GONE);
        if (listWrap != null) listWrap.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    private void updateProgress() {
        if (web == null) return;
        float r = 0f;
        if (web instanceof MhtWebView) {
            r = ((MhtWebView) web).scrollRatio();
        } else {
            int y = web.getScrollY();
            int content = (int) (web.getContentHeight() * web.getScale());
            int max = Math.max(1, content - web.getHeight());
            r = Math.max(0f, Math.min(1f, y / (float) max));
        }
        applyProgress(r);
        // 原生读数异常的 ROM 可在允许脚本时校正；内置模式默认禁用归档脚本。
        if ("builtin".equals(decodeMode) && web.getSettings().getJavaScriptEnabled()) {
            try {
                web.evaluateJavascript(
                        "(function(){var h=document.documentElement.scrollHeight-window.innerHeight;"
                                + "return h>0?(window.scrollY/h):0})()",
                        new ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String val) {
                                try {
                                    float v = Float.parseFloat(String.valueOf(val).replace("\"", ""));
                                    if (v >= 0f && v <= 1f && Math.abs(v - scrollRatio) > 0.01f) applyProgress(v);
                                } catch (Exception ignored) {
                                }
                            }
                        });
            } catch (Exception ignored) {
            }
        }
    }

    private void applyProgress(float r) {
        if (r < 0f) r = 0f;
        if (r > 1f) r = 1f;
        scrollRatio = r;
        if (scrollBar != null && !scrollBar.isDragging()) scrollBar.invalidate();
        if (progPill == null) return;
        progTicks++;
        if (!progDebug) {
            progPill.setText("进度：" + Math.round(r * 100) + "%");
            return;
        }
        String raw = "";
        if (web instanceof MhtWebView) {
            MhtWebView w = (MhtWebView) web;
            raw = " y=" + w.rawScrollY() + " o=" + w.rawOffset() + " r=" + w.rawRange()
                    + " e=" + w.rawExtent() + " c=" + (int) (web.getContentHeight() * web.getScale())
                    + " h=" + web.getHeight();
        }
        progPill.setText("进度：" + Math.round(r * 100) + "% [" + decodeMode + " t=" + progTicks + raw + "]");
    }

    private boolean progDebug = false;
    private int progTicks = 0;

    private void scrollToTop() {
        if (web == null) return;
        if (web instanceof MhtWebView) {
            ((MhtWebView) web).scrollToRatio(0f);
        } else {
            web.scrollTo(0, 0);
        }
        try {
            web.evaluateJavascript("window.scrollTo(0,0);"
                    + "document.documentElement.scrollTop=0;document.body.scrollTop=0;", null);
        } catch (Exception ignored) {
        }
        ui.removeCallbacks(progTask);
        ui.postDelayed(progTask, 150);
    }

    // ============ 播单（同目录其它归档） ============

    private void showPlaylist() {
        if (sibList == null || sibList.length() == 0) {
            toast("同目录没有其它网页归档");
            return;
        }
        final android.app.Dialog dlg = new android.app.Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(18), dp(18), dp(16));
        box.setBackground(roundBg(UiTheme.player ? UiTheme.surf : 0xFF1C1C1C, 16, UiTheme.player ? UiTheme.line : 0xFF2E2E2E, 1));

        TextView t = new TextView(this);
        t.setText("同目录归档");
        t.setTextColor(UiTheme.player ? UiTheme.fg : 0xFFF0F0F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, 0, 0, dp(10));
        box.addView(t);

        int n = sibList.length();
        LinearLayout listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        TextView curRowBtn = null;
        for (int i = 0; i < n; i++) {
            org.json.JSONObject o = sibList.optJSONObject(i);
            String nm = o == null ? "" : o.optString("name", "");
            final int idx = i;
            boolean cur = i == sibIndex;
            TextView b = new TextView(this);
            b.setText((cur ? "▶ " : "") + nm);
            b.setTextColor(cur ? (UiTheme.player ? UiTheme.accentFg : 0xFF111111) : (UiTheme.player ? UiTheme.fg : 0xFFEEEEEE));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setSingleLine(false);
            b.setMaxLines(2);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setGravity(Gravity.CENTER_VERTICAL);
            b.setPadding(dp(12), dp(11), dp(12), dp(11));
            b.setBackground(roundBg(cur ? (UiTheme.player ? UiTheme.accent : 0xFFFFFFFF)
                    : (UiTheme.player ? UiTheme.surf2 : 0xE6232323), 10, 0, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            b.setLayoutParams(lp);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    dlg.dismiss();
                    if (idx != sibIndex) switchTo(idx);
                }
            });
            listBox.addView(b);
            if (cur) curRowBtn = b;
        }
        // 归档多时要能滚动：放进 ScrollView，高度取屏高的六成左右
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.setVerticalScrollBarEnabled(true);
        sv.addView(listBox);
        int listH = Math.min(dp(420), Math.max(dp(180),
                getResources().getDisplayMetrics().heightPixels - dp(300)));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, listH);
        box.addView(sv, slp);

        dlg.setContentView(box);
        Window dw = dlg.getWindow();
        if (dw != null) {
            dw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.view.WindowManager.LayoutParams lp = dw.getAttributes();
            int w = getResources().getDisplayMetrics().widthPixels - dp(48);
            lp.width = Math.min(w, dp(360));
            lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            dw.setAttributes(lp);
        }
        dlg.show();
        // 打开时把当前项滚到列表垂直居中（条目多也不会看不到自己）
        final android.widget.ScrollView fsv = sv;
        final TextView fcur = curRowBtn;
        if (fcur != null) {
            fsv.post(new Runnable() {
                public void run() {
                    int center = (fsv.getHeight() - fcur.getHeight()) / 2;
                    int y = fcur.getTop() - Math.max(0, center);
                    if (y < 0) y = 0;
                    fsv.smoothScrollTo(0, y);
                }
            });
        }
    }

    // 播单当前项索引随结果回传：退出时 JS 要靠它滚动并高亮到真正看的那一条
    private void publishExitIndex() {
        Intent out = new Intent();
        out.putExtra(MainActivity.RES_ACTION, "close");
        out.putExtra(MainActivity.RES_TARGET, 0);
        out.putExtra(MainActivity.RES_INDEX, sibIndex);
        setResult(RESULT_OK, out);
        // 每换一项广播一次：JS 把「中途经过的项」也写进浏览历史
        Intent bi = new Intent(MainActivity.ACTION_PLAYLIST_INDEX);
        bi.setPackage(getPackageName());
        bi.putExtra("index", sibIndex);
        sendBroadcast(bi);
    }

    // 切换到同目录的另一个归档：重置解析结果与滚动位置，按当前解码方式重新加载
    private void switchTo(int i) {
        if (sibList == null || i < 0 || i >= sibList.length()) return;
        org.json.JSONObject o = sibList.optJSONObject(i);
        if (o == null) return;
        String id = o.optString("id", "");
        if (id.length() == 0) return;
        curId = id;
        curName = o.optString("name", curName);
        // 播单可能来自收藏/直达分组，条目自带所在根；没有就沿用当前根
        String tree = o.optString("tree", "");
        if (tree.length() > 0) curTree = tree;
        sibIndex = i;
        publishExitIndex();
        raw = null;
        doc = null;
        scrollRestored = false;
        stringFallbackTried = false;
        posKey = TaskBall.mposKey(curTree, curId);
        title.setText(curName);
        loadArchive();
    }

    // ============ 三点菜单 ============

    private void showMenu() {        final String[] items = {
                "native".equals(decodeMode) ? "以内置方式重新打开" : "以原生方式重新打开",
                "提取图片为压缩包",
                "提取文本为 TXT",
                "返回"
        };
        // 与 App 其它弹窗一致：深色圆角面板 + citem 风格按钮
        final android.app.Dialog dlg = new android.app.Dialog(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(18), dp(18), dp(16));
        box.setBackground(roundBg(UiTheme.player ? UiTheme.surf : 0xFF1C1C1C, 16, UiTheme.player ? UiTheme.line : 0xFF2E2E2E, 1));

        TextView t = new TextView(this);
        t.setText("网页归档");
        t.setTextColor(UiTheme.player ? UiTheme.fg : 0xFFF0F0F0);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, 0, 0, dp(10));
        box.addView(t);

        for (int i = 0; i < items.length; i++) {
            final int idx = i;
            TextView b = new TextView(this);
            b.setText(items[i]);
            boolean isBack = i == items.length - 1;
            b.setTextColor(isBack ? (UiTheme.player ? UiTheme.accentFg : 0xFF111111)
                    : (UiTheme.player ? UiTheme.fg : 0xFFEEEEEE));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(12), dp(11), dp(12), dp(11));
            b.setBackground(roundBg(isBack ? (UiTheme.player ? UiTheme.accent : 0xFFFFFFFF)
                    : (UiTheme.player ? UiTheme.surf2 : 0xE6232323), 10, 0, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            b.setLayoutParams(lp);
            b.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    dlg.dismiss();
                    handleMenu(idx);
                }
            });
            box.addView(b);
        }
        dlg.setContentView(box);
        Window dw = dlg.getWindow();
        if (dw != null) {
            dw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.view.WindowManager.LayoutParams lp = dw.getAttributes();
            int w = getResources().getDisplayMetrics().widthPixels - dp(48);
            lp.width = Math.min(w, dp(330));
            dw.setAttributes(lp);
        }
        dlg.show();
    }

    private void handleMenu(int idx) {
        switch (idx) {
            case 0:
                switchMode();
                break;
            case 1:
                exportAsync("images");
                break;
            case 2:
                exportAsync("text");
                break;
            default:
                break;
        }
    }

    private void switchMode() {
        decodeMode = "native".equals(decodeMode) ? "builtin" : "native";
        // 只有开了「记住解码方式」才写按归档记录，否则不污染下次打开
        if (mhtDecodeRemember) prefs.edit().putString(decodeKey(), decodeMode).apply();
        scrollRestored = false;
        stringFallbackTried = false;
        toast("builtin".equals(decodeMode) ? "已切换到内置解码" : "已切换到原生解码");
        loadArchive();
    }

    // ============ 导出 ============

    private void exportAsync(final String kind) {
        toast("正在准备…");
        final String name = baseNameNoExt(curName);
        final MhtDoc currentDoc = doc;
        final byte[] currentRaw = raw;
        io.execute(new Runnable() {
            public void run() {
                byte[] data;
                String fileName;
                String mime;
                try {
                    if (currentDoc == null && currentRaw == null) throw new Exception("归档内容为空");
                    MhtDoc d = currentDoc != null ? currentDoc : MhtDoc.parse(currentRaw);
                    if ("images".equals(kind)) {
                        data = zipImages(d);
                        fileName = name + "-图片.zip";
                        mime = "application/zip";
                    } else {
                        data = stripTags(d.root.text()).getBytes("UTF-8");
                        fileName = name + ".txt";
                        mime = "text/plain";
                    }
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() { toast("导出失败：" + e.getMessage()); }
                    });
                    return;
                }
                final byte[] fd = data;
                final String fn = fileName;
                final String fm = mime;
                ui.post(new Runnable() {
                    public void run() { saveBytes(fd, fn, fm); }
                });
            }
        });
    }

    private void saveBytes(byte[] data, String name, String mime) {
        pendingSave = data;
        pendingName = name;
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime);
            i.putExtra(Intent.EXTRA_TITLE, name);
            startActivityForResult(i, REQ_SAVE);
        } catch (Exception e) {
            toast("无法打开保存对话框");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_SAVE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingSave != null) {
                OutputStream os = null;
                try {
                    os = getContentResolver().openOutputStream(data.getData());
                    if (os != null) {
                        os.write(pendingSave);
                        os.flush();
                        toast("已保存：" + pendingName);
                    }
                } catch (Exception e) {
                    toast("保存失败：" + e.getMessage());
                } finally {
                    if (os != null) try { os.close(); } catch (Exception ignored) {}
                    pendingSave = null;
                    pendingName = null;
                }
            } else {
                pendingSave = null;
                pendingName = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    // 把解析结果落到目录：index.html + images/（图片）+ assets/（其它依赖）
    // forRender=true 时剥掉 <script>，与 Chromium 原生 MHTML 读取器的「不执行脚本」保持一致
    // 把解析结果落到目录：index.html + images/（图片）+ 可选 assets/
    // forRender=true 剥掉 <script>（与 Chromium 原生 MHTML 读取器一致）
    // inlineNonImage=true 时图片仍落 images/，其余依赖（css / 字体 / 脚本）直接内联成 data: URI
    private void prepareSite(MhtDoc d, File dir, boolean forRender, final boolean inlineNonImage) throws Exception {
        if (!dir.exists()) dir.mkdirs();
        final File base = dir;
        final Map<String, String> names = new LinkedHashMap<>();
        final RefMapper siteMapper = new RefMapper() {
            @Override
            public String map(MhtDoc.Part p) throws Exception {
                if (inlineNonImage && !p.isImage()) return dataUri(p);
                return nameFor(d, p, names, base, this);
            }
        };
        String html = inlineStyleLinks(d, d.root.text(), siteMapper);
        html = rewriteHtml(d, html, siteMapper);
        if (forRender) {
            html = html.replaceAll("(?is)<script[^>]*>.*?</script>", "");
            html = withArchiveCsp(html);
        }
        writeFile(new File(dir, "index.html"), forceVisible(forceUtf8Meta(withCharsetMeta(html))).getBytes("UTF-8"));
    }

    // 外链样式表 → <style>；解析不到就整条删掉，避免 WebView 去请求外网拖慢加载
    private String inlineStyleLinks(MhtDoc d, String html, RefMapper mapper) throws Exception {
        StringBuffer sb = new StringBuffer();
        Matcher lm = Pattern.compile("(?is)<link\\b[^>]*>").matcher(html);
        while (lm.find()) {
            String tag = lm.group(0);
            String repl = tag;
            String low = tag.toLowerCase(Locale.ROOT);
            // rel=preload + as=style 也是样式表（原页靠脚本切 rel，这里没有脚本）
            boolean isCss = low.contains("stylesheet")
                    || (low.contains("preload") && (low.contains("as=\"style\"")
                    || low.contains("as='style'") || low.contains("as=style")));
            if (isCss) {
                String href = unescapeUrl(attrOf(tag, "href"));
                MhtDoc.Part p = href == null ? null : d.resolve(href);
                repl = p != null ? ("<style>" + cssText(d, p, mapper) + "</style>") : "";
            }
            lm.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        lm.appendTail(sb);
        return sb.toString();
    }

    // HTML 属性里的 &amp; 等实体要还原，否则带查询串的 CSS / 图片地址匹配不上内容段
    private static String unescapeUrl(String s) {
        if (s == null) return null;
        return s.replace("&amp;", "&").replace("&#38;", "&").replace("&#x26;", "&")
                .replace("&quot;", "\"").replace("&#39;", "'");
    }

    // 单文件导出：外链样式表内联成 <style>，其余依赖全部内联成 data: URI
    private String inlineHtml(MhtDoc d) throws Exception {
        final RefMapper dataMapper = new RefMapper() {
            @Override
            public String map(MhtDoc.Part p) {
                return dataUri(p);
            }
        };
        String html = inlineStyleLinks(d, d.root.text(), dataMapper);
        return forceVisible(forceUtf8Meta(withCharsetMeta(rewriteHtml(d, html, dataMapper))));
    }

    private static String attrOf(String tag, String name) {
        Matcher m = Pattern.compile("(?i)\\b" + name + "\\s*=\\s*(\"([^\"]*)\"|'([^']*)')").matcher(tag);
        if (m.find()) return m.group(2) != null ? m.group(2) : m.group(3);
        return null;
    }

    // CSS 文本里的 url() 也要换成本地资源 / data URI，否则样式表里的图片全断
    private String cssText(MhtDoc d, MhtDoc.Part p, RefMapper mapper) throws Exception {
        if (p == null) return "";
        Matcher cm = Pattern.compile("(?i)url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)").matcher(p.text());
        StringBuffer cb = new StringBuffer();
        while (cm.find()) {
            String ref = unescapeUrl(cm.group(1).trim());
            MhtDoc.Part q = ref == null ? null : d.resolve(ref, p.location);
            String repl = cm.group(0);
            if (q != null) repl = "url(" + mapper.map(q) + ")";
            cm.appendReplacement(cb, Matcher.quoteReplacement(repl));
        }
        cm.appendTail(cb);
        return cb.toString();
    }

    private interface RefMapper {
        String map(MhtDoc.Part p) throws Exception;
    }

    private static String dataUri(MhtDoc.Part p) {
        return "data:" + p.mime + ";base64,"
                + android.util.Base64.encodeToString(p.data, android.util.Base64.NO_WRAP);
    }

    // 输出统一按 UTF-8 写盘，必须把原来声明里的 charset 一起改掉，否则浏览器会按旧编码解读
    private static String forceUtf8Meta(String html) {
        return html.replaceAll("(?i)(charset\\s*=\\s*[\"']?)([A-Za-z0-9_\\-]+)", "$1utf-8");
    }

    // 不少归档页靠脚本把 body 由 hidden 改成可见；导出后脚本跑不起来就会白屏，这里兜底强制可见
    private static final String FORCE_VISIBLE =
            "<style>html,body{visibility:visible!important;opacity:1!important}</style>";

    private static String forceVisible(String html) {
        int i = html.toLowerCase(Locale.ROOT).lastIndexOf("</body>");
        if (i >= 0) return html.substring(0, i) + FORCE_VISIBLE + html.substring(i);
        return html + FORCE_VISIBLE;
    }

    private static final String ARCHIVE_CSP = "<meta http-equiv=\"Content-Security-Policy\" content=\""
            + "script-src 'none'; frame-src 'none'; child-src 'none'; object-src 'none'; "
            + "base-uri 'none'; form-action 'none'\">";

    private static String withArchiveCsp(String html) {
        String low = html.toLowerCase(Locale.ROOT);
        int h = low.indexOf("<head");
        if (h >= 0) {
            int end = low.indexOf('>', h);
            if (end >= 0) return html.substring(0, end + 1) + ARCHIVE_CSP + html.substring(end + 1);
        }
        return ARCHIVE_CSP + html;
    }

    private String rewriteHtml(MhtDoc d, String html, RefMapper mapper) throws Exception {
        String out = html.replaceAll("(?is)<base[^>]*>", "");
        Pattern attr = Pattern.compile("(?i)(src|href|background|poster)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')");
        Matcher m = attr.matcher(out);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String ref = m.group(3) != null ? m.group(3) : m.group(4);
            String repl = m.group(0);
            MhtDoc.Part p = d.resolve(unescapeUrl(ref));
            if (p != null) {
                String n = mapper.map(p);
                String q = m.group(3) != null ? "\"" : "'";
                repl = m.group(1) + "=" + q + n + q;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        out = sb.toString();

        Pattern css = Pattern.compile("(?i)url\\(\\s*['\"]?([^'\")]+)['\"]?\\s*\\)");
        Matcher cm = css.matcher(out);
        StringBuffer cb = new StringBuffer();
        while (cm.find()) {
            String ref = unescapeUrl(cm.group(1).trim());
            MhtDoc.Part p = ref == null ? null : d.resolve(ref);
            String repl = cm.group(0);
            if (p != null) {
                repl = "url(" + mapper.map(p) + ")";
            }
            cm.appendReplacement(cb, Matcher.quoteReplacement(repl));
        }
        cm.appendTail(cb);
        return cb.toString();
    }

    // 图片放 images/，其它依赖（css / 字体 / 脚本）放 assets/
    private String nameFor(MhtDoc d, MhtDoc.Part p, Map<String, String> names, File rootDir, RefMapper mapper) throws Exception {
        String key = String.valueOf(System.identityHashCode(p));
        String n = names.get(key);
        if (n != null) return n;
        String sub = p.isImage() ? "images" : "assets";
        n = sub + "/" + (names.size() + 1) + extFor(p);
        names.put(key, n);
        File f = new File(rootDir, n);
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        byte[] out = p.data;
        if (p.mime != null && p.mime.contains("css")) out = cssText(d, p, mapper).getBytes("UTF-8");
        writeFile(f, out);
        return n;
    }

    private static String extFor(MhtDoc.Part p) {
        String mime = p.mime == null ? "" : p.mime.toLowerCase(Locale.ROOT);
        if (mime.equals("image/png")) return ".png";
        if (mime.equals("image/jpeg")) return ".jpg";
        if (mime.equals("image/gif")) return ".gif";
        if (mime.equals("image/webp")) return ".webp";
        if (mime.equals("image/svg+xml")) return ".svg";
        if (mime.equals("image/bmp")) return ".bmp";
        if (mime.equals("image/x-icon") || mime.equals("image/vnd.microsoft.icon")) return ".ico";
        if (mime.equals("text/css")) return ".css";
        if (mime.contains("javascript")) return ".js";
        if (mime.equals("font/woff")) return ".woff";
        if (mime.equals("font/woff2")) return ".woff2";
        if (mime.equals("font/ttf")) return ".ttf";
        if (mime.equals("application/pdf")) return ".pdf";
        String src = p.fileName != null ? p.fileName : (p.location != null ? p.location : "");
        int dot = src.lastIndexOf('.');
        if (dot > 0 && src.length() - dot <= 6) {
            String ext = src.substring(dot).toLowerCase(Locale.ROOT);
            if (ext.matches("\\.[a-z0-9]{1,5}")) return ext;
        }
        return ".bin";
    }

    private byte[] zipImages(MhtDoc d) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(bos);
        int i = 0;
        for (MhtDoc.Part p : d.parts) {
            if (!p.isImage()) continue;
            i++;
            ZipEntry e = new ZipEntry(i + extFor(p));
            zos.putNextEntry(e);
            zos.write(p.data);
            zos.closeEntry();
        }
        zos.close();
        return bos.toByteArray();
    }

    private static byte[] zipDir(File dir) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(bos);
        addTree(zos, dir, "");
        zos.close();
        return bos.toByteArray();
    }

    private static void addTree(ZipOutputStream zos, File dir, String prefix) throws Exception {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.isDirectory()) {
                addTree(zos, f, prefix + f.getName() + "/");
            } else {
                zos.putNextEntry(new ZipEntry(prefix + f.getName()));
                FileInputStream fis = new FileInputStream(f);
                try {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                } finally {
                    try { fis.close(); } catch (Exception ignored) {}
                }
                zos.closeEntry();
            }
        }
    }

    private static String stripTags(String html) {
        String s = html.replaceAll("(?is)<script[^>]*>.*?</script>", " ")
                .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
                .replaceAll("(?is)<!\\[CDATA\\[.*?\\]\\]>", " ")
                .replaceAll("(?is)<br\\s*/?>", "\n")
                .replaceAll("(?is)</(p|div|h[1-6]|li|tr|blockquote|pre)>", "\n")
                .replaceAll("(?is)<[^>]+>", "");
        s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
        s = s.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n");
        return s.trim();
    }

    private static String withCharsetMeta(String html) {
        if (html.toLowerCase(Locale.ROOT).contains("charset")) return html;
        int head = html.toLowerCase(Locale.ROOT).indexOf("<head");
        if (head >= 0) {
            int end = html.indexOf('>', head);
            if (end > 0) return html.substring(0, end + 1) + "<meta charset=\"utf-8\">" + html.substring(end + 1);
        }
        return "<meta charset=\"utf-8\">" + html;
    }

    private static String baseNameNoExt(String name) {
        if (name == null || name.length() == 0) return "archive";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static void writeFile(File f, byte[] data) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteTree(c);
        f.delete();
    }

    // ============ 加载 ============

    private void loadArchive() {
        final int gen = ++loadGen;
        archiveUrl = null;
        final String treeStr = curTree;
        final String id = curId;
        final String name = curName;
        if (treeStr == null || id == null || id.length() == 0) {
            title.setText("无法打开：缺少文件信息");
            return;
        }
        title.setText("正在打开网页归档…");
        final String mode = decodeMode;
        final byte[] cachedRaw = raw;
        final MhtDoc cachedDoc = doc;
        io.execute(new Runnable() {
            public void run() {
                InputStream is = null;
                try {
                    byte[] bytes = cachedRaw;
                    if (bytes == null) {
                        Uri tree = Uri.parse(treeStr);
                        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                        is = getContentResolver().openInputStream(docUri);
                        if (is == null) throw new Exception("open failed");
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                        bytes = bos.toByteArray();
                    }
                    final byte[] loadedRaw = bytes;
                    final MhtDoc nextDoc;
                    final File nextWork;
                    final File nextNative;
                    if ("builtin".equals(mode)) {
                        nextDoc = cachedRaw != null && cachedDoc != null ? cachedDoc : MhtDoc.parse(bytes);
                        nextWork = new File(getCacheDir(), "mht_work/" + gen);
                        nextNative = null;
                        deleteTree(nextWork);
                        prepareSite(nextDoc, nextWork, true, false);
                    } else {
                        nextDoc = cachedDoc;
                        nextWork = null;
                        File dir = new File(getCacheDir(), "mht");
                        if (!dir.exists()) dir.mkdirs();
                        nextNative = new File(dir, "archive-" + gen + ".mht");
                        writeFile(nextNative, bytes);
                    }
                    ui.post(new Runnable() {
                        public void run() {
                            if (gen != loadGen || isFinishing() || web == null) return;
                            raw = loadedRaw;
                            doc = nextDoc;
                            workDir = nextWork;
                            nativeFile = nextNative;
                            boolean allowJs = !"builtin".equals(mode);
                            web.getSettings().setJavaScriptEnabled(allowJs);
                            web.getSettings().setDomStorageEnabled(allowJs);
                            title.setText(name);
                            scrollRestored = false;
                            File page = "builtin".equals(mode) ? new File(workDir, "index.html") : nativeFile;
                            archiveUrl = Uri.fromFile(page).toString();
                            web.loadUrl(archiveUrl);
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        public void run() {
                            if (gen == loadGen && !isFinishing()) title.setText("无法读取该网页归档");
                        }
                    });
                } finally {
                    if (is != null) try { is.close(); } catch (Exception ignored) {}
                }
            }
        });
    }

    private void loadAsString(int gen) {
        if (gen != loadGen || web == null) return;
        try {
            String content = new String(raw, "UTF-8");
            String base = nativeFile != null ? Uri.fromFile(nativeFile).toString() : null;
            web.loadDataWithBaseURL(base, content, "multipart/related", "UTF-8", null);
        } catch (Exception e) {
            title.setText("无法解析该网页归档（可能不是标准 MHT）");
        }
    }

    // ============ 滚动位置 ============

    private void saveScrollRatio() {
        if (web == null || posKey == null) return;
        float r = 0f;
        if (web instanceof MhtWebView) {
            r = ((MhtWebView) web).scrollRatio();
        } else {
            int y = web.getScrollY();
            int content = (int) (web.getContentHeight() * web.getScale());
            int max = Math.max(1, content - web.getHeight());
            r = Math.max(0f, Math.min(1f, y / (float) max));
        }
        prefs.edit().putFloat(posKey, r).apply();
    }

    private void restoreScrollRatio() {
        if (web == null || posKey == null || scrollRestored) return;
        final float r = prefs.getFloat(posKey, -1f);
        if (!(r > 0f) || r >= 1f) return;
        scrollRestored = true;
        Runnable doScroll = new Runnable() {
            @Override
            public void run() {
                if (web == null) return;
                if (web instanceof MhtWebView) ((MhtWebView) web).scrollToRatio(r);
                else {
                    int content = (int) (web.getContentHeight() * web.getScale());
                    int max = Math.max(0, content - web.getHeight());
                    web.scrollTo(0, Math.round(max * r));
                }
                updateProgress();
            }
        };
        ui.postDelayed(doScroll, 120);
        ui.postDelayed(doScroll, 400);
        ui.postDelayed(doScroll, 1200);
        ui.postDelayed(doScroll, 2500);
    }

    // 白屏探测：节点数和正文长度都为 0 视为没渲染出来，原生模式下回退一次字符串加载
    private void verifyRendered(final int gen) {
        if (gen != loadGen || web == null) return;
        if ("builtin".equals(decodeMode) && !web.getSettings().getJavaScriptEnabled()) {
            if (web instanceof MhtWebView) ((MhtWebView) web).scrollToRatio(0f);
            updateProgress();
            return;
        }
        web.evaluateJavascript(
                "(function(){try{var b=document.body;return (b?b.innerText.length:0)+':'+document.querySelectorAll('*').length}catch(e){return '0:0'}})()",
                new ValueCallback<String>() {
                    public void onReceiveValue(String val) {
                        if (gen != loadGen || web == null) return;
                        boolean empty = val == null || val.contains("\"0:0\"");
                        if (!empty) {
                            // 打开归档固定从顶部开始，不恢复上次位置
                            if (web instanceof MhtWebView) ((MhtWebView) web).scrollToRatio(0f);
                            updateProgress();
                            return;
                        }
                        if ("native".equals(decodeMode) && !stringFallbackTried && raw != null) {
                            stringFallbackTried = true;
                            loadAsString(gen);
                        } else if (!"native".equals(decodeMode)) {
                            title.setText("内置解码后仍无内容，可换回原生方式");
                        }
                    }
                });
    }

    // ============ 浮球 / 生命周期 ============

    private TaskBall taskBall;
    private AppLock appLock;

    private void attachTaskBall() {
        if (!prefs.getBoolean(TaskBall.PREF_ON, true)) return;
        taskBall = new TaskBall(this, prefs, new TaskBall.Listener() {
            @Override
            public void onAction(String action, int target) {
                // 面板展开要一次最新快照：广播给主页 JS 回推，不能退出阅读页
                if (TaskBall.ACTION_SYNC.equals(action)) {
                    taskBall.sendTaskActionBroadcast(action, 0);
                    return;
                }
                if (TaskBall.ACTION_CLOSE_TASK.equals(action)
                        && target != prefs.getInt(TaskBall.PREF_CUR, 0)) {
                    taskBall.removeTaskLocally(target);
                    taskBall.sendTaskActionBroadcast(action, target);
                    return;
                }
                saveScrollRatio();
                Intent out = new Intent();
                out.putExtra(MainActivity.RES_ACTION, action);
                out.putExtra(MainActivity.RES_TARGET, target);
                out.putExtra(MainActivity.RES_INDEX, sibIndex);
                setResult(RESULT_OK, out);
                finish();
            }
        });
        taskBall.setDim(true);
        int navH = 0;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            int res = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            navH = res > 0 ? getResources().getDimensionPixelSize(res) : 0;
        }
        if (taskBall != null) taskBall.setBottomInset(navH);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyWakeFlag();
        if (taskBall != null) {
            taskBall.reloadPosition();
            taskBall.refreshTasks();
        }
        if (appLock != null) appLock.onResumeEvent();
        ui.removeCallbacks(progTick);
        ui.post(progTick);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (appLock != null) appLock.onPauseEvent();
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.removeCallbacks(saveScrollTask);
        ui.removeCallbacks(progTask);
        ui.removeCallbacks(progTick);
        saveScrollRatio();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (appLock != null) appLock.onStopEvent();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (appLock != null && appLock.isLocked()) return;
        if (taskBall != null && taskBall.collapseIfExpanded()) return;
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        loadGen++;
        io.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        ui.removeCallbacks(progTick);
        ui.removeCallbacks(progTask);
        ui.removeCallbacks(saveScrollTask);
        if (web != null) {
            web.stopLoading();
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // 两个 file 域开关在 API30 标记过时，但 minSdk23 下仍需显式关闭做同源加固
    @SuppressWarnings("deprecation")
    private static void lockFileOrigin(WebView web) {
        web.getSettings().setAllowFileAccessFromFileURLs(false);
        web.getSettings().setAllowUniversalAccessFromFileURLs(false);
    }
}
