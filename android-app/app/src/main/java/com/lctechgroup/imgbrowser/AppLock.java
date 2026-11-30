package com.lctechgroup.imgbrowser;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebStorage;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * 应用锁：只做「使用 / 显示层」拦截，不加密任何数据。
 * 密码存 SharedPreferences 的盐 + 迭代 SHA-256 摘要（不存明文），
 * 冷启动 / 后台返回按策略弹解锁界面，切后台时盖隐私遮罩（最近任务截图靠它兜住）。
 */
public final class AppLock {

    // 与 MainActivity 共用 "app" prefs
    public static final String K_ON = "lockOn";
    public static final String K_SALT = "lockSalt";
    public static final String K_HASH = "lockHash";
    public static final String K_FAILS = "lockFails";
    public static final String K_POLICY = "lockPolicy";
    public static final String K_STOP = "lockStopAt";

    public static final String P_EVERY = "every";   // 每次返回都验证
    public static final String P_20 = "20";         // 20 秒内不验证（默认）
    public static final String P_NONE = "none";     // 不验证

    public static final int WARN_AFTER = 5;         // 第 5 次起显示「忘记密码」
    public static final int MAX_TRIES = 15;         // 第 15 次起只能擦除
    private static final int ITER = 20000;

    private final Activity act;
    private final SharedPreferences prefs;
    private FrameLayout lockView;
    private FrameLayout maskView;
    private TextView maskLabel;
    private TextView errView, forgetView, subView;
    private final TextView[] dots = new TextView[6];
    private final StringBuilder pinBuf = new StringBuilder();
    private boolean built = false;
    // 刚解锁：同一次前台会话里不再因为 onResume（弹窗/权限框）重复上锁
    private boolean justUnlocked = false;
    // 前台页面计数：只在「整个应用退到后台」时记时间，应用内 Activity 互跳不算
    private static int activePages = 0;
    // 本次前台会话是否已解锁：应用内开视频 / MHT 页不再重复拦截
    private static boolean sessionUnlocked = false;

    public AppLock(Activity a, SharedPreferences p) {
        act = a;
        prefs = p;
    }

    // ---------------- 状态（静态，供桥 / 其它页面用） ----------------

    public static boolean enabled(SharedPreferences p) {
        return p != null && p.getBoolean(K_ON, false);
    }

    public static void setEnabled(SharedPreferences p, boolean on) {
        p.edit().putBoolean(K_ON, on).apply();
        if (!on) p.edit().putInt(K_FAILS, 0).apply();
    }

    public static boolean hasPassword(SharedPreferences p) {
        String h = p.getString(K_HASH, "");
        return h != null && h.length() > 0;
    }

    public static String policy(SharedPreferences p) {
        String v = p.getString(K_POLICY, P_20);
        if (P_EVERY.equals(v) || P_NONE.equals(v) || P_20.equals(v)) return v;
        return P_20;
    }

    public static void setPolicy(SharedPreferences p, String v) {
        if (!P_EVERY.equals(v) && !P_NONE.equals(v) && !P_20.equals(v)) v = P_20;
        p.edit().putString(K_POLICY, v).apply();
    }

    public static int fails(SharedPreferences p) {
        return Math.max(0, p.getInt(K_FAILS, 0));
    }

    public static void resetFails(SharedPreferences p) {
        p.edit().putInt(K_FAILS, 0).apply();
    }

    /** 设置新密码（固定 6 位数字），顺带清零错误次数 */
    public static boolean setPassword(SharedPreferences p, String pwd) {
        if (pwd == null || pwd.length() != 6) return false;
        for (int i = 0; i < 6; i++) {
            char c = pwd.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String h = digest(pwd, salt);
        if (h.length() == 0) return false;
        p.edit()
                .putString(K_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(K_HASH, h)
                .putInt(K_FAILS, 0)
                .apply();
        return true;
    }

    public static void clearPassword(SharedPreferences p) {
        p.edit().remove(K_SALT).remove(K_HASH).putInt(K_FAILS, 0).apply();
    }

    /** 只校验，不累计错误次数（设置页用来确认旧密码） */
    public static boolean check(SharedPreferences p, String pwd) {
        if (pwd == null) return false;
        try {
            String saltB64 = p.getString(K_SALT, "");
            String stored = p.getString(K_HASH, "");
            if (saltB64 == null || stored == null || stored.length() == 0) return false;
            byte[] salt = Base64.decode(saltB64, Base64.NO_WRAP);
            String h = digest(pwd, salt);
            return MessageDigest.isEqual(h.getBytes("UTF-8"), stored.getBytes("UTF-8"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 解锁校验：成功清零，失败累计 */
    public static boolean verify(SharedPreferences p, String pwd) {
        if (check(p, pwd)) {
            resetFails(p);
            return true;
        }
        int f = Math.min(999, fails(p) + 1);
        p.edit().putInt(K_FAILS, f).apply();
        return false;
    }

    private static String digest(String pwd, byte[] salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] cur = pwd.getBytes("UTF-8");
            for (int i = 0; i < ITER; i++) {
                md.reset();
                md.update(salt);
                md.update(cur);
                cur = md.digest();
            }
            return Base64.encodeToString(cur, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    // ---------------- 实例：遮罩 / 锁屏 ----------------

    /** 在 setContentView 之后调用（尽量在浮球创建之后，锁屏要盖在它上面） */
    public void attach() {
        if (maskView != null) return;
        maskView = new FrameLayout(act);
        maskView.setBackgroundColor(UiTheme.bg);
        maskView.setClickable(true);
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        ImageView iv = new ImageView(act);
        iv.setImageDrawable(act.getApplicationInfo().loadIcon(act.getPackageManager()));
        col.addView(iv, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView t = new TextView(act);
        t.setText("已锁定");
        t.setTextSize(15f);
        t.setTextColor(UiTheme.dim);
        maskLabel = t;
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(12);
        col.addView(t, tp);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        cp.gravity = Gravity.CENTER;
        maskView.addView(col, cp);
        maskView.setVisibility(View.GONE);
        act.addContentView(maskView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyRecentsFlag();
    }

    public boolean isLocked() {
        return lockView != null && lockView.getVisibility() == View.VISIBLE;
    }

    /** 冷启动 / 策略要求时调用 */
    public void lockNow() {
        // 主题可能在上次解锁后改过：每次显示都重建，颜色取当前 UiTheme
        discardLockView();
        ensureBuilt();
        clearMask();
        int f = fails(prefs);
        lockView.setVisibility(View.VISIBLE);
        pinBuf.setLength(0);
        refreshPinUi(f);
    }

    private void discardLockView() {
        try {
            if (lockView != null && lockView.getParent() instanceof ViewGroup)
                ((ViewGroup) lockView.getParent()).removeView(lockView);
        } catch (Exception ignored) {
        }
        lockView = null;
        built = false;
    }

    public void hideLock() {
        if (lockView != null) lockView.setVisibility(View.GONE);
        justUnlocked = true;
        sessionUnlocked = true;
        try {
            android.view.inputmethod.InputMethodManager im =
                    (android.view.inputmethod.InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (im != null && lockView != null) im.hideSoftInputFromWindow(lockView.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    public void maskNow() {
        if (maskView == null) return;
        // 遮罩每次出现都按当前主题刷一遍（主题可能刚改过）
        maskView.setBackgroundColor(UiTheme.bg);
        if (maskLabel != null) maskLabel.setTextColor(UiTheme.dim);
        maskView.setVisibility(View.VISIBLE);
    }

    public void clearMask() {
        if (maskView != null) maskView.setVisibility(View.GONE);
    }

    public boolean needUnlock() {
        if (!enabled(prefs) || !hasPassword(prefs)) return false;
        if (isLocked()) return true;
        // 本次前台会话已经解过锁（应用内开视频 / MHT 页）不再拦
        if (sessionUnlocked) return false;
        String pol = policy(prefs);
        if (P_NONE.equals(pol)) return false;
        if (P_20.equals(pol)) {
            long stop = prefs.getLong(K_STOP, 0);
            if (stop > 0 && System.currentTimeMillis() - stop <= 20000L) return false;
        }
        return true;
    }

    /** 设置页刚开启应用锁：本次会话视为已解锁，下次进入再拦 */
    public static void markSessionUnlocked() {
        sessionUnlocked = true;
    }

    /** 页面 onResume：按策略决定上锁还是撤遮罩 */
    public void onResumeEvent() {
        activePages++;
        applyRecentsFlag();
        if (!enabled(prefs) || !hasPassword(prefs)) {
            justUnlocked = false;
            sessionUnlocked = false;
            discardLockView();
            clearMask();
            return;
        }
        if (justUnlocked) {
            justUnlocked = false;
            sessionUnlocked = true;
            if (lockView != null) lockView.setVisibility(View.GONE);
            clearMask();
            return;
        }
        if (needUnlock()) lockNow();
        else { sessionUnlocked = true; clearMask(); }
    }

    /** 页面 onPause：上遮罩（最近任务截图在这之后拍，能兜住）；时间留到 onStop 再记 */
    public void onPauseEvent() {
        activePages = Math.max(0, activePages - 1);
        justUnlocked = false;
        if (!enabled(prefs)) return;
        if (!isLocked()) maskNow();
    }

    /** 页面 onStop：只有整个应用退到后台才记「离开时间」（应用内互跳时还有别的页面在前台） */
    public void onStopEvent() {
        if (!enabled(prefs)) return;
        if (activePages > 0) return;
        sessionUnlocked = false;
        prefs.edit().putLong(K_STOP, System.currentTimeMillis()).apply();
    }

    public void applyRecentsFlag() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                act.setRecentsScreenshotEnabled(!enabled(prefs));
            } catch (Exception ignored) {
            }
        }
    }

    private void ensureBuilt() {
        if (built) return;
        built = true;
        lockView = new FrameLayout(act);
        lockView.setBackgroundColor(UiTheme.bg);
        lockView.setClickable(true);
        lockView.setFocusableInTouchMode(true);

        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
        int pad = dp(30);
        col.setPadding(pad, dp(18), pad, dp(18));

        ImageView icon = new ImageView(act);
        icon.setImageDrawable(act.getApplicationInfo().loadIcon(act.getPackageManager()));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(64), dp(64));
        ip.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(icon, ip);

        TextView title = new TextView(act);
        title.setText("已锁定");
        title.setTextSize(22f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(UiTheme.fg);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(16);
        col.addView(title, tp);

        subView = new TextView(act);
        subView.setText("输入密码解锁");
        subView.setTextSize(13f);
        subView.setTextColor(UiTheme.dim);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = dp(6);
        col.addView(subView, sp);

        // 6 位密码指示点
        LinearLayout dotRow = new LinearLayout(act);
        dotRow.setOrientation(LinearLayout.HORIZONTAL);
        dotRow.setGravity(Gravity.CENTER);
        for (int i = 0; i < 6; i++) {
            TextView d = new TextView(act);
            d.setBackground(circle(UiTheme.surf2, UiTheme.line));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(11), dp(11));
            if (i > 0) dlp.leftMargin = dp(14);
            dotRow.addView(d, dlp);
            dots[i] = d;
        }
        LinearLayout.LayoutParams drp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        drp.topMargin = dp(24);
        drp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(dotRow, drp);

        errView = new TextView(act);
        errView.setTextSize(12f);
        errView.setTextColor(0xFFE05A4F);
        errView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ep.topMargin = dp(8);
        col.addView(errView, ep);

        // 3×4 宫格数字键盘（1–9 / 0 / 删除）
        android.widget.GridLayout keypad = new android.widget.GridLayout(act);
        keypad.setColumnCount(3);
        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "\u232B"};
        for (String k : keys) {
            TextView key = new TextView(act);
            android.widget.GridLayout.LayoutParams klp = new android.widget.GridLayout.LayoutParams();
            klp.width = dp(72);
            klp.height = dp(56);
            klp.setMargins(dp(6), dp(6), dp(6), dp(6));
            key.setGravity(Gravity.CENTER);
            key.setTextSize(22f);
            key.setText(k);
            if (k.length() == 0) {
                key.setVisibility(View.INVISIBLE);
            } else {
                key.setTextColor(UiTheme.fg);
                key.setBackground(box(UiTheme.surf2, UiTheme.line, 14));
                final String kv = k;
                key.setOnClickListener(new View.OnClickListener() {
                    public void onClick(View v) {
                        if ("\u232B".equals(kv)) pinDel();
                        else pinAdd(kv);
                    }
                });
            }
            keypad.addView(key, klp);
        }
        LinearLayout.LayoutParams padp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        padp.topMargin = dp(18);
        padp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(keypad, padp);

        forgetView = new TextView(act);
        forgetView.setText("忘记密码？");
        forgetView.setTextSize(13f);
        forgetView.setTextColor(UiTheme.dim);
        forgetView.setGravity(Gravity.CENTER);
        forgetView.setPadding(0, dp(14), 0, dp(6));
        forgetView.setVisibility(View.GONE);
        col.addView(forgetView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 横屏时内容比屏幕高：用 ScrollView 兜住，竖屏仍然垂直居中
        android.widget.ScrollView sv = new android.widget.ScrollView(act);
        sv.setFillViewport(true);
        sv.setBackgroundColor(UiTheme.bg);
        sv.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        lockView.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        lockView.setVisibility(View.GONE);
        act.addContentView(lockView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        forgetView.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showWipeDialog(); }
        });
    }

    private void pinAdd(String d) {
        if (fails(prefs) >= MAX_TRIES) return;
        if (pinBuf.length() >= 6) return;
        pinBuf.append(d);
        refreshDots();
        if (pinBuf.length() == 6) submitPin();
    }

    private void pinDel() {
        if (pinBuf.length() == 0) return;
        pinBuf.setLength(pinBuf.length() - 1);
        refreshDots();
    }

    private void submitPin() {
        String v = pinBuf.toString();
        pinBuf.setLength(0);
        refreshDots();
        if (verify(prefs, v)) {
            hideLock();
            clearMask();
            return;
        }
        int f = fails(prefs);
        refreshPinUi(f);
        if (f == WARN_AFTER) {
            Toast.makeText(act, "已连续输错 " + f + " 次，忘记密码可擦除数据重进", Toast.LENGTH_LONG).show();
        }
    }

    private void refreshPinUi(int f) {
        subView.setText(f >= MAX_TRIES ? "错误次数过多" : "输入 6 位密码");
        forgetView.setVisibility(f >= WARN_AFTER ? View.VISIBLE : View.GONE);
        if (f >= MAX_TRIES) errView.setText("只能擦除数据后重进");
        else if (f > 0) errView.setText("密码错误，还可尝试 " + Math.max(0, MAX_TRIES - f) + " 次");
        else errView.setText("");
        refreshDots();
    }

    private void refreshDots() {
        for (int i = 0; i < 6; i++) {
            boolean on = i < pinBuf.length();
            dots[i].setBackground(circle(on ? UiTheme.accent : UiTheme.surf2, on ? UiTheme.accent : UiTheme.line));
        }
    }

    private GradientDrawable circle(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    // 主题化的确认弹窗（擦除数据）
    private void showWipeDialog() {
        final FrameLayout mask = new FrameLayout(act);
        mask.setBackgroundColor(0x99000000);
        mask.setClickable(true);
        LinearLayout card = new LinearLayout(act);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(box(UiTheme.surf, UiTheme.line, 16));
        int pad = dp(20);
        card.setPadding(pad, pad, pad, pad);
        TextView t = new TextView(act);
        t.setText("擦除数据并重进");
        t.setTextSize(17f);
        t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setTextColor(UiTheme.fg);
        card.addView(t);
        TextView msg = new TextView(act);
        msg.setText("将清除本应用的全部本地数据（收藏、标签、封面、设置、缓存等）。系统授权的文件夹不会撤销，重进后需要重新授权。");
        msg.setTextSize(13f);
        msg.setTextColor(UiTheme.dim);
        msg.setLineSpacing(0, 1.25f);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mp.topMargin = dp(10);
        card.addView(msg, mp);
        LinearLayout btns = new LinearLayout(act);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(16);
        card.addView(btns, bp);
        TextView no = new TextView(act);
        no.setText("取消");
        no.setGravity(Gravity.CENTER);
        no.setTextSize(14f);
        no.setTextColor(UiTheme.fg);
        no.setBackground(box(UiTheme.surf2, UiTheme.line, 10));
        no.setPadding(0, dp(11), 0, dp(11));
        TextView yes = new TextView(act);
        yes.setText("擦除");
        yes.setGravity(Gravity.CENTER);
        yes.setTextSize(14f);
        yes.setTypeface(null, android.graphics.Typeface.BOLD);
        yes.setTextColor(0xFFFFFFFF);
        yes.setBackground(box(0xFFD2413A, 0xFFD2413A, 10));
        yes.setPadding(0, dp(11), 0, dp(11));
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.rightMargin = dp(8);
        btns.addView(no, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        btns.addView(yes, half2);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                Math.min(dp(340), act.getResources().getDisplayMetrics().widthPixels - dp(40)),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.CENTER;
        mask.addView(card, cp);
        act.addContentView(mask, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        no.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { removeOverlay(mask); }
        });
        yes.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                removeOverlay(mask);
                wipeAndRestart();
            }
        });
    }

    private void removeOverlay(View v) {
        try {
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        } catch (Exception ignored) {
        }
    }

    /** 擦除本应用本地数据并重启进程（SAF 授权是系统级的，不撤销） */
    public void wipeAndRestart() {
        try {
            prefs.edit().clear().commit();
            WebStorage.getInstance().deleteAllData();
            try {
                CookieManager.getInstance().removeAllCookies(null);
                CookieManager.getInstance().flush();
            } catch (Exception ignored) {
            }
            deleteTree(act.getFilesDir());
            deleteTree(act.getCacheDir());
            File data = new File(act.getApplicationInfo().dataDir);
            deleteTree(new File(data, "databases"));
            deleteTree(new File(data, "app_webview"));
            deleteTree(new File(data, "shared_prefs"));
        } catch (Exception ignored) {
        }
        Toast.makeText(act, "数据已擦除，正在重启", Toast.LENGTH_SHORT).show();
        try {
            act.finishAffinity();
        } catch (Exception ignored) {
        }
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    private static void deleteTree(File f) {
        try {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) deleteTree(k);
            }
            f.delete();
        } catch (Exception ignored) {
        }
    }

    private GradientDrawable box(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        g.setStroke(Math.max(1, dp(1)), stroke);
        return g;
    }

    private int dp(float v) {
        return Math.round(v * act.getResources().getDisplayMetrics().density);
    }
}
