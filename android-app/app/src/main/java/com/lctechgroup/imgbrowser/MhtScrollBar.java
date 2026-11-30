package com.lctechgroup.imgbrowser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

// MHT 阅读器右侧的可拖动滚动条：WebView 自带的滚动条既细又不可拖，这里自绘一条
public class MhtScrollBar extends View {

    interface Listener {
        void onSeek();
    }

    private final MhtWebView target;
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private Listener listener;
    private boolean dragging = false;

    public MhtScrollBar(Context c, MhtWebView target) {
        super(c);
        this.target = target;
        density = c.getResources().getDisplayMetrics().density;
        trackPaint.setColor(0x2B808080);
        thumbPaint.setColor(0x80808080);
    }

    public void setListener(Listener l) {
        listener = l;
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = w / 2f;
        c.drawRoundRect(0, 0, w, h, r, r, trackPaint);

        int max = target == null ? 0 : target.scrollRangeMax();
        float ratio = target == null ? 0f : target.scrollRatio();
        float thumbH = dp(36);
        if (max > 0) {
            int range = max + target.getHeight();
            float f = range > 0 ? target.getHeight() / (float) range : 1f;
            thumbH = Math.max(dp(36), h * f);
        }
        if (thumbH > h) thumbH = h;
        float top = (h - thumbH) * ratio;
        float left = dp(1.5f);
        c.drawRoundRect(left, top, w - left, top + thumbH, (w - left * 2) / 2f,
                (w - left * 2) / 2f, thumbPaint);
    }

    private void seek(float y) {
        if (target == null) return;
        float h = getHeight();
        if (h <= 0) return;
        float r = y / h;
        if (r < 0f) r = 0f;
        if (r > 1f) r = 1f;
        target.scrollToRatio(r);
        invalidate();
        if (listener != null) listener.onSeek();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                dragging = true;
                thumbPaint.setColor(0xD9808080);
                seek(e.getY());
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                thumbPaint.setColor(0x80808080);
                invalidate();
                if (listener != null) listener.onSeek();
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    public boolean isDragging() {
        return dragging;
    }
}
