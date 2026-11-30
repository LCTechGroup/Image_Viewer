package com.lctechgroup.imgbrowser;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.renderscript.Allocation;
import android.renderscript.Element;
import android.renderscript.RenderScript;
import android.renderscript.ScriptIntrinsicBlur;
import android.view.PixelCopy;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;

// 全 App 共用的多开悬浮球：MainActivity / VideoActivity / MhtActivity 各建一个实例，
// 位置与任务快照统一存 "app" SharedPreferences，页面切换天然同步，无需 intent 回传。
// 纯旁路 View，不碰播放器 / WebView 主链路；切页 / 新建动作通过 Listener 上抛。
public class TaskBall {

    public interface Listener {
        void onAction(String action, int targetId);
    }

    public static final String ACTION_SWITCH = "switch";
    public static final String ACTION_NEW = "new";
    // 清空：保留当前页、丢弃其余所有页，并让当前页回到主页（JS 侧执行）
    public static final String ACTION_CLEAR = "clearAll";
    // 删除指定任务（不一定是当前任务）：WebView 页直接执行，视频 / MHT 页发广播且不离开本页
    public static final String ACTION_CLOSE_TASK = "closeTask";
    // 展开面板时让宿主向 JS 要一次最新快照（不必在启动时反复重推）
    public static final String ACTION_SYNC = "sync";    public static final String BROADCAST_TASK_ACTION = "com.lctechgroup.imgbrowser.TASK_ACTION";

    public static final String PREF_X = "taskBallX";
    public static final String PREF_Y = "taskBallY";
    public static final String PREF_JSON = "taskBallJson";
    public static final String PREF_CUR = "taskBallCur";
    // 性能配置：浮球开关与浏览页数量上限由 JS 下发
    public static final String PREF_ON = "taskBallOn";
    public static final String PREF_MAX = "taskBallMax";
    public static final int DEFAULT_MAX_TASKS = 32;

    private final Activity act;
    // 浮球 / 面板跟随 App 主题（UiTheme 静态调色板）
    private final SharedPreferences prefs;
    private final Listener listener;
    private final float density;
    private final int ballPx;
    private final int marginPx;
    private BallView ball;
    private LinearLayout panel;
    private TextView headBack, headAdd, headClear;
    private GradientDrawable basePanelBg;
    private boolean glassBusy;
    private LinearLayout rows;
    private View backdrop;
    private TextView titleView;
    // 面板与其列表区的布局参数：宿主尺寸变化（横竖屏 / 分屏 / 进出全屏）后要重新收敛
    private ScrollView panelScroll;
    private LinearLayout.LayoutParams panelScrollLp;
    private FrameLayout.LayoutParams panelLp;
    // 最近一次生效的宿主尺寸：用来判断「尺寸真的变了」再重排，避免每帧都改布局
    private int lastW = -1, lastH = -1;
    private View.OnLayoutChangeListener hostLayoutListener;
    // 宿主内容区底部被导航栏占用的高度（MHT 自己接管避让时传入），其余页传 0
    private int bottomInset = 0;
    // 沉浸阅读态：静止 0.2；浏览态静止 1.0；按下/展开统一 0.8
    private boolean dim = false;
    private boolean expanded = false;
    private boolean dragging = false;
    private boolean moved = false;
    private float downX, downY;
    private int downLeft, downTop;
    private float curX = 0f, curY = 1f;

    public TaskBall(Activity activity, SharedPreferences p, Listener l) {
        act = activity;
        prefs = p;
        listener = l;
        density = activity.getResources().getDisplayMetrics().density;
        ballPx = dp(44);
        marginPx = dp(8);
        curX = clamp01(prefs.getFloat(PREF_X, 0f));
        curY = clamp01(prefs.getFloat(PREF_Y, 1f));
        addBall();
        buildPanel();
        refreshTasks();
        watchHostSize();
    }

    // 宿主窗口尺寸变化后重新夹取浮球位置、收敛面板尺寸。
    // 浮球用的是 px 边距：竖屏拖到屏幕底部后切横屏，旧的 topMargin 会超出新的可视高度，
    // 球就跑到屏幕外 —— 看起来像「浮球消失」。这里在 decor 重新布局后按当前尺寸重算一次。
    private void watchHostSize() {
        View decor = act.getWindow().getDecorView();
        hostLayoutListener = new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b,
                                       int ol, int ot, int or, int ob) {
                int nw = r - l, nh = b - t;
                if (nw <= 0 || nh <= 0) return;
                if (nw == lastW && nh == lastH) return;
                lastW = nw;
                lastH = nh;
                refitPanel();
            }
        };
        decor.addOnLayoutChangeListener(hostLayoutListener);
    }

    // 面板宽度与列表限高按当前窗口重算（横屏后仍要能完整显示、按钮可达）
    private void refitPanel() {
        if (panel != null && panelLp != null) {
            panelLp.width = Math.max(dp(160), Math.min(dp(340), winW() - dp(24)));
            panel.setLayoutParams(panelLp);
        }
        if (panelScroll != null && panelScrollLp != null) {
            View child = panelScroll.getChildAt(0);
            if (child != null) {
                int cap = Math.round(winH() * 0.55f);
                int h = child.getHeight();
                panelScrollLp.height = h > cap ? cap : ViewGroup.LayoutParams.WRAP_CONTENT;
                panelScroll.setLayoutParams(panelScrollLp);
            }
        }
        placeBall();
    }

    public void setBottomInset(int px) {
        bottomInset = Math.max(0, px);
        placeBall();
    }

    // 浏览页数量上限：由性能配置下发（JS 同步），只影响新建拦截与标题显示
    private int taskMax() {
        int v = prefs.getInt(PREF_MAX, DEFAULT_MAX_TASKS);
        return v < 1 ? DEFAULT_MAX_TASKS : v;
    }

    // 临时隐藏（选封面模式）：只改可见性，不动 prefs / 任务快照；退出模式再显示
    public void setHidden(boolean hidden) {
        if (ball == null) return;
        if (hidden && expanded) setExpanded(false);
        ball.setVisibility(hidden ? View.GONE : View.VISIBLE);
        if (!hidden) applyIdleAlpha();
    }

    // 浮球开关关闭时由宿主调用：把球 / 面板 / 背板从内容视图移除
    public void detach() {
        if (hostLayoutListener != null) {
            try { act.getWindow().getDecorView().removeOnLayoutChangeListener(hostLayoutListener); } catch (Exception ignored) {}
            hostLayoutListener = null;
        }
        try {
            if (ball != null && ball.getParent() instanceof ViewGroup)
                ((ViewGroup) ball.getParent()).removeView(ball);
            if (panel != null && panel.getParent() instanceof ViewGroup)
                ((ViewGroup) panel.getParent()).removeView(panel);
            if (backdrop != null && backdrop.getParent() instanceof ViewGroup)
                ((ViewGroup) backdrop.getParent()).removeView(backdrop);
        } catch (Exception ignored) {
        }
        ball = null;
        panel = null;
        backdrop = null;
        rows = null;
        titleView = null;
        panelScroll = null;
        panelScrollLp = null;
        panelLp = null;
    }

    // 「清空」：保留当前页、丢弃其余页并让当前页回主页，二次确认后交给宿主执行
    // 用和 App 其它弹窗一致的深色圆角面板 + 白底/红底按钮，不再用系统 AlertDialog
    private void confirmClear() {
        setExpanded(false);
        try {
            final android.app.Dialog dlg = new android.app.Dialog(act);
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(18), dp(18), dp(18), dp(16));
            box.setBackground(round(UiTheme.surf, 16, UiTheme.line, 1));
            // 毛玻璃底是位图（没有圆角），跟面板一样用 outline 裁出圆角
            box.setClipToOutline(true);
            box.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override
                public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(16));
                }
            });

            TextView title = new TextView(act);
            title.setText("清空浏览页");
            title.setTextColor(UiTheme.fg);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            title.setTypeface(null, android.graphics.Typeface.BOLD);
            title.setGravity(Gravity.CENTER);
            title.setPadding(0, 0, 0, dp(10));
            box.addView(title);

            TextView msg = new TextView(act);
            msg.setText("关闭除当前页外的所有浏览页，并把当前页回到主页。");
            msg.setTextColor(UiTheme.dim);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            msg.setGravity(Gravity.CENTER);
            msg.setLineSpacing(dp(2), 1f);
            msg.setPadding(0, 0, 0, dp(14));
            box.addView(msg);

            LinearLayout btnRow = new LinearLayout(act);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            box.addView(btnRow, rlp);

            TextView cancel = new TextView(act);
            cancel.setText("取消");
            cancel.setTextColor(UiTheme.accentFg);
            cancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            cancel.setTypeface(null, android.graphics.Typeface.BOLD);
            cancel.setGravity(Gravity.CENTER);
            cancel.setPadding(dp(12), dp(11), dp(12), dp(11));
            cancel.setBackground(round(UiTheme.accent, 10, 0, 0));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            cancel.setLayoutParams(clp);
            cancel.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { dlg.dismiss(); }
            });
            btnRow.addView(cancel);

            TextView ok = new TextView(act);
            ok.setText("清空");
            ok.setTextColor(0xFFFFFFFF);
            ok.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            ok.setTypeface(null, android.graphics.Typeface.BOLD);
            ok.setGravity(Gravity.CENTER);
            ok.setPadding(dp(12), dp(11), dp(12), dp(11));
            ok.setBackground(round(0xFFD2413A, 10, 0, 0));
            LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            olp.leftMargin = dp(10);
            ok.setLayoutParams(olp);
            ok.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    dlg.dismiss();
                    listener.onAction(ACTION_CLEAR, 0);
                }
            });
            btnRow.addView(ok);

            dlg.setContentView(box);
            android.view.Window dw = dlg.getWindow();
            if (dw != null) {
                dw.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                        android.graphics.Color.TRANSPARENT));
                android.view.WindowManager.LayoutParams lp = dw.getAttributes();
                int w = act.getResources().getDisplayMetrics().widthPixels - dp(48);
                lp.width = Math.min(w, dp(330));
                dw.setAttributes(lp);
            }
            dlg.show();
            // 和浮球面板完全同一套：不透明度 100% 用实底，否则用「窗口模糊 + .42 底色」的毛玻璃
            box.post(new Runnable() {
                @Override
                public void run() { applyGlassBg(box, 16); }
            });
        } catch (Exception e) {
            listener.onAction(ACTION_CLEAR, 0);
        }
    }

    // 清个性设置时复位到左下角默认位置
    public void resetPosition() {
        curX = 0f;
        curY = 1f;
        placeBall();
    }

    // 从共享 prefs 重读位置：页面切回（MainActivity 一直存活）时同步其它页拖动后的坐标
    public void reloadPosition() {
        curX = clamp01(prefs.getFloat(PREF_X, 0f));
        curY = clamp01(prefs.getFloat(PREF_Y, 1f));
        placeBall();
    }

    // 视频 / MHT 页删除任务时的本地乐观更新：从共享快照移除该行立即重绘；
    // 若 JS 校验失败（至少保留一页），回前台时会被 syncTaskBall 的权威快照修正
    public void removeTaskLocally(int id) {
        try {
            JSONArray arr = new JSONArray(prefs.getString(PREF_JSON, "[]"));
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject t = arr.optJSONObject(i);
                if (t != null && t.optInt("id") != id) out.put(t);
            }
            prefs.edit().putString(PREF_JSON, out.toString()).apply();
        } catch (Exception ignored) {
        }
        refreshTasks();
    }

    public void sendTaskActionBroadcast(String action, int targetId) {
        android.content.Intent bi = new android.content.Intent(BROADCAST_TASK_ACTION);
        bi.setPackage(act.getPackageName());
        bi.putExtra("action", action);
        bi.putExtra("target", targetId);
        act.sendBroadcast(bi);
    }

    // JS 同步任务快照后调用：重建行与球上数字
    public void refreshTasks() {
        if (rows == null) return;
        rows.removeAllViews();
        String json = prefs.getString(PREF_JSON, "[]");
        int curId = prefs.getInt(PREF_CUR, 0);
        int count = 0;
        try {
            JSONArray arr = new JSONArray(json == null ? "[]" : json);
            count = arr.length();
            for (int i = 0; i < arr.length(); i++) {
                final JSONObject t = arr.optJSONObject(i);
                if (t == null) continue;
                final int id = t.optInt("id");
                boolean cur = id == curId;
                boolean dead = t.optBoolean("dead", false);
                String name = t.optString("name", "浏览页");

                // 每行：任务名（点按切换）+ × 删除
                LinearLayout row = new LinearLayout(act);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);

                TextView r = makeRow(name, cur, dead, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        // 点当前页也走 switch，JS 侧识别为仅收起并清视频 / MHT 挂起
                        fire(ACTION_SWITCH, id);
                    }
                });
                row.addView(r, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView x = makeRow("×", false, false, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        // 删除后保持面板展开，宿主刷新后该行消失；至少一页由 JS 拦截
                        listener.onAction(ACTION_CLOSE_TASK, id);
                    }
                });
                x.setGravity(Gravity.CENTER);
                x.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                LinearLayout.LayoutParams xp = new LinearLayout.LayoutParams(dp(42), dp(40));
                xp.leftMargin = dp(8);
                row.addView(x, xp);

                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rp.topMargin = dp(8);
                rows.addView(row, rp);
            }
        } catch (Exception ignored) {
        }
        if (titleView != null) {
            titleView.setText("浏览页 · " + (count > 0 ? count : 1) + "/" + taskMax());
        }
        if (ball != null) ball.setCount(count > 0 ? count : 1);
        // 行数变化后列表限高要重算（否则新增行会把面板顶出屏幕）
        refitPanel();
    }

    public void setDim(boolean d) {
        dim = d;
        applyIdleAlpha();
    }

    private void fire(String action, int target) {
        setExpanded(false);
        listener.onAction(action, target);
    }

    private int dp(int v) {
        return Math.round(v * density);
    }

    private static float clamp01(float v) {
        if (!(v >= 0f)) return 0f;
        return Math.min(1f, v);
    }

    private GradientDrawable round(int color, float radiusDp, int strokeColor, int strokeDp) {        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp((int) radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), strokeColor);
        return g;
    }

    // 只有描边的圆角覆盖层：毛玻璃位图底没有描边，用它补 1px 边框（有背景图时用）
    private GradientDrawable strokeLine(int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(android.graphics.Color.TRANSPARENT);
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(Math.max(1, dp(1)), UiTheme.line);
        return g;
    }

    // 比例换算：left 范围 [8, w-52]，top 范围 [8, h-60]
    private int winW() {
        View decor = act.getWindow().getDecorView();
        int w = decor.getWidth();
        return w > 0 ? w : act.getResources().getDisplayMetrics().widthPixels;
    }

    private int winH() {
        View decor = act.getWindow().getDecorView();
        int h = decor.getHeight();
        if (h <= 0) h = act.getResources().getDisplayMetrics().heightPixels;
        return Math.max(ballPx + dp(32), h - bottomInset);
    }

    private int clampLeft(int x) {
        return Math.max(marginPx, Math.min(winW() - ballPx - marginPx, x));
    }

    private int clampTop(int y) {
        return Math.max(marginPx, Math.min(winH() - ballPx - dp(16), y));
    }

    private void persistPos() {
        prefs.edit().putFloat(PREF_X, curX).putFloat(PREF_Y, curY).apply();
    }

    private void applyIdleAlpha() {
        if (ball == null) return;
        ball.setAlpha(expanded ? 0.8f : (dim ? 0.2f : 1.0f));
    }

    /** 主题/浮球透明度变化后刷新已有球体与面板 */
    public void refreshTheme() {
        if (ball != null) {
            ball.setBackground(round(UiTheme.accent, 22,
                    UiTheme.line, 1));
            if (ball instanceof BallView) ((BallView) ball).refreshPalette();
            applyIdleAlpha();
            ball.invalidate();
        }
        if (titleView != null) titleView.setTextColor(UiTheme.fg);
        if (headBack != null) { headBack.setTextColor(UiTheme.fg); headBack.setBackground(round(UiTheme.surf2, 8, 0, 0)); }
        if (headAdd != null) { headAdd.setTextColor(UiTheme.fg); headAdd.setBackground(round(UiTheme.surf2, 8, 0, 0)); }
        if (headClear != null) { headClear.setTextColor(0xFFFFFFFF); headClear.setBackground(round(0xFFD2413A, 8, 0, 0)); }
        if (rows != null) refreshTasks();
        if (panel != null) {
            basePanelBg = round(UiTheme.alpha(UiTheme.surf, Math.max(.35f, UiTheme.ballAlpha)),
                    14, UiTheme.line, 1);
            if (UiTheme.ballAlpha >= 0.999f) {
                panel.setBackground(basePanelBg);
                panel.setForeground(null);
            } else if (!expanded) {
                panel.setBackground(basePanelBg);
                panel.setForeground(null);
            }
        }
    }

    private void addBall() {
        ball = new BallView(act);
        // 球体本体保持不透明，只有面板跟随「浮球 UI 不透明度」
        ball.setBackground(round(UiTheme.accent, 22, UiTheme.line, 1));
        applyIdleAlpha();

        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(ballPx, ballPx);
        act.addContentView(ball, bp);
        placeBall();

        ball.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = e.getRawX();
                        downY = e.getRawY();
                        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) ball.getLayoutParams();
                        downLeft = p.leftMargin;
                        downTop = p.topMargin;
                        dragging = true;
                        moved = false;
                        ball.setAlpha(0.8f);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!dragging) return true;
                        int nx = downLeft + Math.round(e.getRawX() - downX);
                        int ny = downTop + Math.round(e.getRawY() - downY);
                        if (Math.abs(e.getRawX() - downX) + Math.abs(e.getRawY() - downY) > dp(8)) {
                            moved = true;
                        }
                        FrameLayout.LayoutParams mp = (FrameLayout.LayoutParams) ball.getLayoutParams();
                        mp.leftMargin = clampLeft(nx);
                        mp.topMargin = clampTop(ny);
                        mp.gravity = Gravity.LEFT | Gravity.TOP;
                        ball.setLayoutParams(mp);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        dragging = false;
                        FrameLayout.LayoutParams up = (FrameLayout.LayoutParams) ball.getLayoutParams();
                        curX = up.leftMargin / (float) Math.max(1, winW() - ballPx - marginPx);
                        curY = up.topMargin / (float) Math.max(1, winH() - ballPx - dp(16));
                        if (!moved) setExpanded(!expanded);
                        else persistPos();
                        applyIdleAlpha();
                        return true;
                }
                return true;
            }
        });
    }

    private void placeBall() {
        if (ball == null) return;
        ball.post(new Runnable() {
            @Override
            public void run() {
                FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) ball.getLayoutParams();
                p.gravity = Gravity.LEFT | Gravity.TOP;
                p.leftMargin = clampLeft(Math.round(curX * (winW() - ballPx - marginPx)));
                p.topMargin = clampTop(Math.round(curY * (winH() - ballPx - dp(16))));
                ball.setLayoutParams(p);
            }
        });
    }

    private TextView makeRow(String text, boolean current, boolean dead,
                            View.OnClickListener click) {
        TextView b = new TextView(act);
        b.setText(text);
        b.setTextColor(dead ? (UiTheme.dim) : (current ? (UiTheme.accentFg) : (UiTheme.fg)));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        // 路径在 JS 侧已压成 根名/…/末层，单行尾部省略兜底极端超长的根名 / 目录名
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setGravity(Gravity.CENTER_VERTICAL);
        if (current) b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setBackground(round(current ? (UiTheme.accent) : (UiTheme.surf2), 8, 0, 0));
        b.setOnClickListener(click);
        return b;
    }

    /** 面板毛玻璃：抓当前窗口内容 → 缩小 → RenderScript 模糊 → 作为面板背景 */
    private void applyPanelGlass() {
        if (panel == null) return;
        if (UiTheme.ballAlpha >= 0.999f) {
            panel.setBackground(basePanelBg);
            panel.setForeground(null);
            return;
        }
        if (glassBusy) return;
        final android.view.View decor = act.getWindow().getDecorView();
        final int w = decor.getWidth(), h = decor.getHeight();
        if (w <= 0 || h <= 0) return;
        glassBusy = true;
        panel.setVisibility(View.INVISIBLE);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            try {
                PixelCopy.request(act.getWindow(), bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                    @Override public void onPixelCopyFinished(int result) {
                        glassBusy = false;
                        if (panel == null) { if (!bmp.isRecycled()) bmp.recycle(); return; }
                        panel.setVisibility(View.VISIBLE);
                        if (result == PixelCopy.SUCCESS) paintGlass(cropToPanel(bmp));
                        else if (!bmp.isRecycled()) bmp.recycle();
                    }
                }, new Handler(Looper.getMainLooper()));
                // 兜底：某些机型 PixelCopy 回调不来，避免面板一直 INVISIBLE
                panel.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (glassBusy) {
                            glassBusy = false;
                            if (panel == null) { if (!bmp.isRecycled()) bmp.recycle(); return; }
                            panel.setVisibility(View.VISIBLE);
                            panel.setBackground(basePanelBg);
                            panel.setForeground(null);
                        }
                    }
                }, 450);
            } catch (Throwable t) {
                panel.setVisibility(View.VISIBLE); glassBusy = false;
            }
        } else {
            try {
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                decor.draw(new Canvas(bmp));
                paintGlass(cropToPanel(bmp));
            } catch (Throwable ignored) {
            } finally {
                panel.setVisibility(View.VISIBLE); glassBusy = false;
            }
        }
    }

    /** 只截取面板所在的屏幕区域，保证模糊图与面板 1:1 对应 */
    private Bitmap cropToPanel(Bitmap full) {
        if (panel == null) return full;
        try {
            int[] loc = new int[2];
            panel.getLocationOnScreen(loc);
            int x = Math.max(0, loc[0]), y = Math.max(0, loc[1]);
            int w = Math.min(panel.getWidth(), full.getWidth() - x);
            int h = Math.min(panel.getHeight(), full.getHeight() - y);
            if (w <= 8 || h <= 8) return full;
            return Bitmap.createBitmap(full, x, y, w, h);
        } catch (Throwable t) {
            return full;
        }
    }

    // 通用毛玻璃底：与浮球面板同一套规则（100% 实底；否则窗口截图模糊 + .42 底色）
    private void applyGlassBg(final View target, final int radiusDp) {
        if (UiTheme.ballAlpha >= 0.999f) {
            target.setBackground(round(UiTheme.surf, radiusDp, UiTheme.line, 1));
            target.setForeground(null);
            return;
        }
        final android.view.View decor = act.getWindow().getDecorView();
        final int w = decor.getWidth(), h = decor.getHeight();
        if (w <= 0 || h <= 0) {
            target.setBackground(round(UiTheme.alpha(UiTheme.surf, .42f), radiusDp, UiTheme.line, 1));
            target.setForeground(null);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            try {
                PixelCopy.request(act.getWindow(), bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                    @Override
                    public void onPixelCopyFinished(int result) {
                        if (result == PixelCopy.SUCCESS) {
                            target.setBackground(new BitmapDrawable(act.getResources(), glassBitmap(bmp, target)));
                            target.setForeground(strokeLine(radiusDp));
                        } else {
                            target.setBackground(round(UiTheme.alpha(UiTheme.surf, .42f), radiusDp, UiTheme.line, 1));
                            target.setForeground(null);
                        }
                    }
                }, new Handler(Looper.getMainLooper()));
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            decor.draw(new Canvas(bmp));
            target.setBackground(new BitmapDrawable(act.getResources(), glassBitmap(bmp, target)));
            target.setForeground(strokeLine(radiusDp));
        } catch (Throwable t) {
            target.setBackground(round(UiTheme.alpha(UiTheme.surf, .42f), radiusDp, UiTheme.line, 1));
            target.setForeground(null);
        }
    }

    // 截取 target 区域 → 缩小 → 模糊 → 合 .42 底色（与 paintGlass 同参数）
    private Bitmap glassBitmap(Bitmap full, View target) {
        Bitmap src = cropTo(full, target);
        Bitmap scaled = null, small = null;
        RenderScript rs = null;
        try {
            int sw = Math.max(1, src.getWidth() / 4), sh = Math.max(1, src.getHeight() / 4);
            scaled = Bitmap.createScaledBitmap(src, sw, sh, true);
            small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(small);
            oc.drawColor(UiTheme.bg);
            oc.drawBitmap(scaled, 0, 0, null);
            rs = RenderScript.create(act);
            Allocation in = Allocation.createFromBitmap(rs, small);
            Allocation out = Allocation.createTyped(rs, in.getType());
            ScriptIntrinsicBlur blur = ScriptIntrinsicBlur.create(rs, Element.U8_4(rs));
            blur.setRadius(12f);
            blur.setInput(in);
            blur.forEach(out);
            out.copyTo(small);
            Bitmap tinted = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            Canvas tc = new Canvas(tinted);
            tc.drawBitmap(small, 0, 0, null);
            tc.drawColor(UiTheme.alpha(UiTheme.surf, .42f));
            return tinted;
        } catch (Throwable ignored) {
            return Bitmap.createBitmap(src);
        } finally {
            if (rs != null) try { rs.destroy(); } catch (Throwable ignored) {}
            if (scaled != null && scaled != src && !scaled.isRecycled()) scaled.recycle();
            if (small != null && small != full && !small.isRecycled()) small.recycle();
            if (src != full && !src.isRecycled()) src.recycle();
            if (!full.isRecycled()) full.recycle();
        }
    }

    private Bitmap cropTo(Bitmap full, View target) {
        try {
            int[] loc = new int[2];
            target.getLocationOnScreen(loc);
            int x = Math.max(0, loc[0]), y = Math.max(0, loc[1]);
            int w = Math.min(target.getWidth(), full.getWidth() - x);
            int h = Math.min(target.getHeight(), full.getHeight() - y);
            if (w <= 8 || h <= 8) return full;
            return Bitmap.createBitmap(full, x, y, w, h);
        } catch (Throwable t) {
            return full;
        }
    }

    private void paintGlass(Bitmap bmp) {
        if (panel == null) { if (!bmp.isRecycled()) bmp.recycle(); return; }
        Bitmap scaled = null, small = null;
        RenderScript rs = null;
        try {
            int sw = Math.max(1, bmp.getWidth() / 4), sh = Math.max(1, bmp.getHeight() / 4);
            scaled = Bitmap.createScaledBitmap(bmp, sw, sh, true);
            small = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            Canvas oc = new Canvas(small);
            oc.drawColor(UiTheme.bg);
            oc.drawBitmap(scaled, 0, 0, null);
            rs = RenderScript.create(act);
            Allocation in = Allocation.createFromBitmap(rs, small);
            Allocation out = Allocation.createTyped(rs, in.getType());
            ScriptIntrinsicBlur blur = ScriptIntrinsicBlur.create(rs, Element.U8_4(rs));
            blur.setRadius(12f);
            blur.setInput(in);
            blur.forEach(out);
            out.copyTo(small);
            // 底色直接合进模糊图，避免 setForeground 把行/按钮一起透掉
            Bitmap tinted = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888);
            Canvas tc = new Canvas(tinted);
            tc.drawBitmap(small, 0, 0, null);
            tc.drawColor(UiTheme.alpha(UiTheme.surf, .42f));
            panel.setBackground(new BitmapDrawable(act.getResources(), tinted));
            // 位图底没有描边：用前景描边补边框
            panel.setForeground(strokeLine(14));
        } catch (Throwable t) {
            if (panel != null) {
                panel.setBackground(basePanelBg);
                panel.setForeground(null);
            }
        } finally {
            if (rs != null) try { rs.destroy(); } catch (Throwable ignored) {}
            if (scaled != null && !scaled.isRecycled()) scaled.recycle();
            if (small != null && !small.isRecycled()) small.recycle();
            if (!bmp.isRecycled()) bmp.recycle();
        }
    }

    private void buildPanel() {
        // 透明背板：点面板外区域收起，与网页版点空白关闭行为一致
        backdrop = new View(act);
        backdrop.setVisibility(View.GONE);
        backdrop.setClickable(true);
        backdrop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setExpanded(false);
            }
        });
        FrameLayout.LayoutParams kp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        act.addContentView(backdrop, kp);

        panel = new LinearLayout(act);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(12), dp(12), dp(4));
        basePanelBg = round(UiTheme.alpha(UiTheme.surf, Math.max(.35f, UiTheme.ballAlpha)), 14, UiTheme.line, 1);
panel.setBackground(basePanelBg);
panel.setClipToOutline(true);
panel.setOutlineProvider(new android.view.ViewOutlineProvider() {
    @Override public void getOutline(android.view.View v, android.graphics.Outline o) {
        o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(14));
    }
});
        panel.setVisibility(View.GONE);
        panel.setClickable(true);

        LinearLayout head = new LinearLayout(act);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        // 左上角左向箭头：只收起面板（原右侧白底 × 的位置腾给「清空」）
        TextView back = makeRow("←", false, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setExpanded(false);
            }
        });
        back.setGravity(Gravity.CENTER);
        back.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        back.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(40), dp(40));
        bp.rightMargin = dp(8);
        headBack = back;
        head.addView(back, bp);

        titleView = new TextView(act);
        int initCount = 0;
        try {
            initCount = new JSONArray(prefs.getString(PREF_JSON, "[]")).length();
        } catch (Exception ignored) {
        }
        titleView.setText("浏览页 · " + (initCount > 0 ? initCount : 1) + "/" + taskMax());
        titleView.setTextColor(UiTheme.fg);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        head.addView(titleView, tlp);

        TextView add = makeRow("＋ 新建", false, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                fire(ACTION_NEW, 0);
            }
        });
        headAdd = add;
        head.addView(add);

        // 右上角清空：保留当前页、丢弃其余页并回主页；破坏性操作给红调配色
        TextView clear = makeRow("清空", false, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmClear();
            }
        });
        clear.setBackground(round(0xFFD2413A, 8, 0, 0));
        clear.setTextColor(0xFFFFFFFF);
        clear.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        clear.setGravity(Gravity.CENTER);
        clear.setPadding(dp(4), 0, dp(4), 0);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(60), dp(40));
        cp.leftMargin = dp(8);
        headClear = clear;
        head.addView(clear, cp);
        panel.addView(head);

        // 行数多时列表区限高 55vh 可滚动，头部固定；横屏也不会溢出
        final ScrollView scroll = new ScrollView(act);
        rows = new LinearLayout(act);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        panelScroll = scroll;
        panelScrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        panel.addView(scroll, panelScrollLp);
        // 首帧布局完成后再按真实内容高度收敛一次（尺寸变化由 watchHostSize 负责）
        scroll.post(new Runnable() {
            @Override
            public void run() {
                refitPanel();
            }
        });

        // 面板屏幕居中
        panelLp = new FrameLayout.LayoutParams(
                Math.max(dp(160), Math.min(dp(340), winW() - dp(24))), ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.CENTER;
        act.addContentView(panel, panelLp);
    }

    private void setExpanded(boolean on) {
        expanded = on;
        if (panel != null) panel.setVisibility(on ? View.VISIBLE : View.GONE);
        if (panel != null) {
            if (on) {
                // 面板每次展开都要看最新状态：直接向 JS 要一次快照（JS 回推后 syncTaskBall 会重建行）
                listener.onAction(ACTION_SYNC, 0);
                refreshTheme();
                applyPanelGlass();
            } else {
                panel.setBackground(basePanelBg);
                panel.setForeground(null);
            }
        }
        if (backdrop != null) backdrop.setVisibility(on ? View.VISIBLE : View.GONE);
        if (ball != null) ball.setSwapped(on);
        applyIdleAlpha();
    }

    // 原生返回键：多浏览页面板展开时先收起面板，不要让返回键直接退出 App
    public boolean collapseIfExpanded() {
        if (!expanded) return false;
        setExpanded(false);
        return true;
    }

    // 视频播放位置与 MHT 滚动比例按 tree+id 哈希存 SharedPreferences
    public static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "x" + s.hashCode();
        }
    }

    public static String vposKey(String tree, String id) {
        return "vpos:" + hash(tree + "|" + id);
    }

    public static String mposKey(String tree, String id) {
        return "mpos:" + hash(tree + "|" + id);
    }

    // 自绘多任务图标：后方浅卡片 + 前方深色卡片内白色数字，几何比例与设计稿一致
    public static final class BallView extends View {
        private final Paint backFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint backStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint frontFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint frontStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private int count = 1;
        // 面板展开时交换两卡片深 / 浅色，表示处于展开状态；数字色随前卡片底色翻转
        private boolean swapped = false;

        public BallView(Context c) {
            super(c);
            backFill.setStyle(Paint.Style.FILL);
            backStroke.setStyle(Paint.Style.STROKE);
            frontFill.setStyle(Paint.Style.FILL);
            frontStroke.setStyle(Paint.Style.STROKE);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            applyPalette();
        }

        private void applyPalette() {
            // 常态：后浅前深、白字；展开：后深前浅、黑字
            if (true) {
                backFill.setColor(swapped ? UiTheme.surf : UiTheme.surf2);
                backStroke.setColor(swapped ? UiTheme.line : UiTheme.dim);
                frontFill.setColor(swapped ? UiTheme.accent : UiTheme.bg);
                frontStroke.setColor(swapped ? UiTheme.line : UiTheme.fg);
                textPaint.setColor(swapped ? UiTheme.accentFg : UiTheme.fg);
            } else {
                backFill.setColor(swapped ? 0xFF2B2B2B : 0xFFDCDCDC);
                backStroke.setColor(swapped ? 0xFF111111 : 0xFF666666);
                frontFill.setColor(swapped ? 0xFFEDEDED : 0xFF2B2B2B);
                frontStroke.setColor(swapped ? 0xFF777777 : 0xFF111111);
                textPaint.setColor(swapped ? 0xFF111111 : 0xFFFFFFFF);
            }
        }

        public void refreshPalette() { applyPalette(); invalidate(); }

    public void setCount(int n) {
            count = n;
            invalidate();
        }

        public void setSwapped(boolean s) {
            if (swapped == s) return;
            swapped = s;
            applyPalette();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            backStroke.setStrokeWidth(w * 1.6f / 44f);
            frontStroke.setStrokeWidth(w * 1.4f / 44f);
            // 后卡片
            rect.set(w * 14 / 44f, h * 9 / 44f, w * 34 / 44f, h * 24 / 44f);
            float r1 = w * 3 / 44f;
            canvas.drawRoundRect(rect, r1, r1, backFill);
            canvas.drawRoundRect(rect, r1, r1, backStroke);
            // 前卡片
            rect.set(w * 9 / 44f, h * 19 / 44f, w * 32 / 44f, h * 35 / 44f);
            float r2 = w * 3.5f / 44f;
            canvas.drawRoundRect(rect, r2, r2, frontFill);
            canvas.drawRoundRect(rect, r2, r2, frontStroke);
            // 数字
            textPaint.setTextSize(w * 11.5f / 44f);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float cy = h * 27f / 44f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(String.valueOf(count), w * 20.5f / 44f, cy, textPaint);
        }
    }
}
