package com.lctechgroup.imgbrowser;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;

import org.json.JSONObject;

/**
 * 主题色：网页端 applyTheme() 通过 AB.setTheme(json) 下发，写进 SharedPreferences，
 * 视频 / MHT 这些独立 Activity 启动时读它来给自己的外壳上色。
 * player=false 时阅读器保持原深色（设置里的「播放器 / 阅读器跟随主题」关掉）。
 */
public final class UiTheme {
    public static int bg = Color.BLACK;
    public static int surf = 0xFF141414;
    public static int surf2 = 0xFF232323;
    public static int line = 0xFF2A2A2A;
    public static int fg = 0xFFEEEEEE;
    public static int dim = 0xFF9A9A9A;
    public static int accent = Color.WHITE;
    public static int accentFg = 0xFF111111;
    public static boolean light = false;
    public static boolean player = true;
    /** 浮球面板 / 球体不透明度（0–1，默认 0.9） */
    public static float ballAlpha = 0.9f;

    private static final String PREFS = "ui_theme";

    private UiTheme() {}

    public static void load(Context c) {
        if (c == null) return;
        SharedPreferences p = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        bg = p.getInt("bg", bg);
        surf = p.getInt("surf", surf);
        surf2 = p.getInt("surf2", surf2);
        line = p.getInt("line", line);
        fg = p.getInt("fg", fg);
        dim = p.getInt("dim", dim);
        accent = p.getInt("accent", accent);
        accentFg = p.getInt("accentFg", accentFg);
        light = p.getBoolean("light", light);
        player = p.getBoolean("player", player);
        ballAlpha = p.getFloat("ball", ballAlpha);
    }

    public static void save(Context c) {
        if (c == null) return;
        c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("bg", bg).putInt("surf", surf).putInt("surf2", surf2).putInt("line", line)
                .putInt("fg", fg).putInt("dim", dim).putInt("accent", accent).putInt("accentFg", accentFg)
                .putBoolean("light", light).putBoolean("player", player).putFloat("ball", ballAlpha)
                .apply();
    }

    /** 读网页下发的 JSON（颜色是 #rrggbb 字符串） */
    public static void apply(JSONObject o) {
        if (o == null) return;
        bg = parse(o.optString("bg", ""), bg);
        surf = parse(o.optString("surf", ""), surf);
        surf2 = parse(o.optString("surf2", ""), surf2);
        line = parse(o.optString("line", ""), line);
        fg = parse(o.optString("fg", ""), fg);
        dim = parse(o.optString("dim", ""), dim);
        accent = parse(o.optString("accent", ""), accent);
        accentFg = parse(o.optString("accentFg", ""), accentFg);
        light = o.optBoolean("light", light);
        player = o.optBoolean("player", player);
        ballAlpha = Math.max(0f, Math.min(1f, (float) o.optDouble("ball", ballAlpha)));
    }

    static int parse(String hex, int def) {
        if (hex == null || hex.length() < 7 || hex.charAt(0) != '#') return def;
        try {
            return 0xFF000000 | Integer.parseInt(hex.substring(1), 16);
        } catch (Exception e) {
            return def;
        }
    }

    /** 主题色条：面 + 强调色混合（Java 阅读器顶/底栏用） */
    public static int barColor() { return blend(surf, accent, .30f); }

    /** 胶囊按钮底色：次级面 + 强调色混合 */
    public static int pillColor() { return blend(surf2, accent, .18f); }

    public static int blend(int a, int b, float p) {
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        int r = Math.round(ar * (1 - p) + br * p);
        int g = Math.round(ag * (1 - p) + bg * p);
        int bl = Math.round(ab * (1 - p) + bb * p);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    public static int alpha(int color, float a) {
        int v = (int) (a * 255);
        if (v < 0) v = 0;
        if (v > 255) v = 255;
        return (color & 0x00FFFFFF) | (v << 24);
    }

}
