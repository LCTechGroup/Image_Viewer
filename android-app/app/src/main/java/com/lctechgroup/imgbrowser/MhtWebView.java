package com.lctechgroup.imgbrowser;

import android.content.Context;
import android.webkit.WebView;

// 用 View 的无障碍滚动量算位置：WebView 的页面滚动由合成器负责，
// getScrollY() 在部分版本里不更新，但 computeVerticalScroll* 一直准确。
public class MhtWebView extends WebView {

    public MhtWebView(Context c) {
        super(c);
    }

    public int rawOffset() {
        return computeVerticalScrollOffset();
    }

    public int rawScrollY() {
        return getScrollY();
    }

    public int rawRange() {
        return computeVerticalScrollRange();
    }

    public int rawExtent() {
        return computeVerticalScrollExtent();
    }

    public float scrollRatio() {
        // 多个来源取较大者：部分 ROM 上只有其中一种会更新
        int offset = Math.max(computeVerticalScrollOffset(), getScrollY());
        int range = Math.max(computeVerticalScrollRange(), (int) (getContentHeight() * getScale()));
        int extent = Math.max(computeVerticalScrollExtent(), getHeight());
        int max = range - extent;
        if (max <= 0) return 0f;
        float r = offset / (float) max;
        if (r < 0f) r = 0f;
        if (r > 1f) r = 1f;
        return r;
    }

    public int scrollRangeMax() {
        int range = Math.max(computeVerticalScrollRange(), (int) (getContentHeight() * getScale()));
        int extent = Math.max(computeVerticalScrollExtent(), getHeight());
        return Math.max(0, range - extent);
    }

    public void scrollToRatio(float r) {
        int max = scrollRangeMax();
        if (max <= 0) return;
        scrollTo(0, Math.round(max * r));
        // 再补一次 setScrollY，部分实现里 scrollTo 对合成滚动不生效
        setScrollY(Math.round(max * r));
    }
}
