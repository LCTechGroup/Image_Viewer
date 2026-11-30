package com.lctechgroup.imgbrowser;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.EditText;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import android.content.res.AssetFileDescriptor;

public class MainActivity extends Activity {

    private static final int REQ_TREE = 1001;
    static final int REQ_VIDEO = 1002;
    static final int REQ_MHT = 1003;
    private static final int REQ_FAV_EXPORT = 1004;
    private static final int REQ_FAV_IMPORT = 1005;
    private static final int REQ_FILE_CHOOSER = 1006;
    // 标签导出 / 导入：与收藏导出走同一套 SAF 链路，只是内容与文件名不同
    private static final int REQ_TAG_EXPORT = 1007;
    private static final int REQ_TAG_IMPORT = 1008;
    // 背景图选图（App 端不使用 <input type=file>）
    private static final int REQ_WALL_IMAGE = 1009;
    // 通用二进制导出（备份 zip）与 zip 导入
    private static final int REQ_BYTES_EXPORT = 1010;
    private static final int REQ_ZIP_IMPORT = 1011;
    private String pendingBytesB64;
    private String pendingBytesMime;
    private ValueCallback<Uri[]> mFilePathCallback;
    // 原生页切页动作回传所用的键；任务快照与浮球位置统一走 SharedPreferences
    public static final String RES_ACTION = "action";
    public static final String RES_TARGET = "target";
    // 播单当前项索引：退出原生视频 / MHT 页时回传，JS 用它把高亮/回跳对齐到"退出位置"
    public static final String RES_INDEX = "index";
    // 视频封面帧：原生播放页抓帧后回传 dataURL，JS 用它写 vid: 封面
    public static final String RES_COVER = "cover";
    // 原生播单每换一项都会广播：JS 靠它把「中途经过的项」也记进浏览历史
    public static final String ACTION_PLAYLIST_INDEX = "com.lctechgroup.imgbrowser.PLAYLIST_INDEX";
    private static final String HOST = "appimg.local";
    private static final String DIR_MIME = "vnd.android.document/directory";

    private WebView web;
    private SharedPreferences prefs;
    private TaskBall taskBall;
    // 应用锁：门禁 + 后台隐私遮罩（只拦显示层，不做数据加密）
    private AppLock appLock;
    private volatile Uri treeUri;
    private volatile boolean viewerOn = false;
    // 阅读器内音量键是否翻页（可在阅读器设置中分别关闭；关闭时不拦截，交给系统调音量）
    private volatile boolean volumeKeys = true;
    // JS 侧上报的「当前界面按返回是否还留在 App 内」。仅保留给旧页面 / 调试用：
    // 真正的返回判定已改为 onBackPressed() 里读 appBack() 的返回值，这个标记不再决定退出。
    private volatile boolean backable = false;
    // 软键盘是否弹出（OnGlobalLayout 测得，回传给 JS 控制搜索提示显隐）
    private volatile boolean keyboardShown = false;
    private static final String K_RECORDS = "records";
    // 「打开目录时自动重扫」：缓存秒开后是否后台全量重扫，由 JS 配置同步过来
    private static final String K_RESCAN_ON_OPEN = "rescanOnOpen";
    // 已授权文件夹保存上限由性能配置下发（prefs: recordsLimit，0 = 不限制）
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    // 收藏导出：SAF 写文件前暂存 JSON 内容
    private String pendingFavExportJson = null;
    // 标签导出：暂存 JSON 内容与建议文件名
    private String pendingTagExportJson = null;
    // 视频封面抓取：独立线程池，与目录遍历隔离，单个视频卡住不堵其他
    // 并发数由性能配置下发，运行时可调（默认 3）
    private final java.util.concurrent.ThreadPoolExecutor thumbPool =
            new java.util.concurrent.ThreadPoolExecutor(3, 3, 30, TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<Runnable>());
    private final java.util.concurrent.ScheduledExecutorService thumbTimer =
            Executors.newSingleThreadScheduledExecutor();
    // 目录树并行扫描池：深树（每话一个子文件夹）时多个 SAF 查询并发，4 路为 binder 甜点
    // 并发数由性能配置下发，运行时可调（默认 4）
    private final java.util.concurrent.ThreadPoolExecutor scanPool =
            new java.util.concurrent.ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<Runnable>());
    // 跨根搜索后台重扫：非当前授权树逐个全量扫描，单线程避免抢占前台扫描与 UI 资源
    private final ExecutorService preloadScanPool = Executors.newSingleThreadExecutor();
    // 扫描代次：每次发起扫描加 1，用户取消也加 1；任务发现代次过期立即收工，
    // 不再提交子目录、不写缓存不回调，避免取消后 io 线程与 4 路扫描池继续空转
    private volatile int scanGen = 0;
    // 文件真实大小按文档 id 缓存：PDF range 模式每个 206 分片都要回一次长度，
    // 省掉重复 openFileDescriptor 的 binder 往返；只缓存正数结果
    private final android.util.LruCache<String, Long> sizeCache = new android.util.LruCache<>(256);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("app", MODE_PRIVATE);
        applyPerfPrefs();

        Window w = getWindow();
        // API35 起标记过时，但 minSdk23 下无全版本替代，仍需用它把系统栏着成黑色
        paintSystemBars(w);
        // 安卓15 + targetSdk35 默认强制 edge-to-edge，直接关闭，由系统为状态栏/导航栏让出空间
        setDecorFits(w, true);

        web = new WebView(this);
        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDomStorageEnabled(true);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        st.setAllowFileAccess(false);
        st.setAllowContentAccess(false);

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) {
                    return serveMedia(u, request.getRequestHeaders());
                }
                return null;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            // 支持 JS prompt()：用 App 风格的深色圆角弹窗（与网页里的 askConfirm 一致），不用系统 AlertDialog
            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, final JsPromptResult result) {
                showAppDialog(null, message, defaultValue, "确定", true,
                        value -> result.confirm(value), () -> result.cancel());
                return true;
            }
            // 支持 JS alert()/confirm()
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                showAppDialog(null, message, null, "好", false,
                        value -> result.confirm(), () -> result.confirm());
                return true;
            }
            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                showAppDialog(null, message, null, "确定", true,
                        value -> result.confirm(), () -> result.cancel());
                return true;
            }
            // 支持 <input type="file">（用于本地图片封面）
            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (mFilePathCallback != null) {
                    mFilePathCallback.onReceiveValue(null);
                }
                mFilePathCallback = filePathCallback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("image/*");
                try {
                    startActivityForResult(Intent.createChooser(intent, "选择图片"), REQ_FILE_CHOOSER);
                } catch (Exception e) {
                    mFilePathCallback = null;
                    return false;
                }
                return true;
            }
        });

        setContentView(web);

        // 软键盘可见性回传：搜索页的标签提示只在键盘弹出时显示。
        // JS 侧 visualViewport 推断在部分机型上不可靠，这里用原生窗口可见区直接测。
        final android.view.View decor = getWindow().getDecorView();
        decor.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                android.graphics.Rect r = new android.graphics.Rect();
                decor.getWindowVisibleDisplayFrame(r);
                int h = decor.getRootView().getHeight();
                boolean shown = h > 0 && (h - r.bottom) > h / 4;
                if (shown != keyboardShown) {
                    keyboardShown = shown;
                    js("window.__onKeyboard&&window.__onKeyboard(" + (shown ? "true" : "false") + ")");
                }
            }
        });

        // 先恢复主题，再创建浮球和锁屏，避免冷启动闪回默认深色。
        UiTheme.load(this);
        // WebView 页同样使用原生悬浮球：动作直接回调 JS，位置 / 快照与视频 / MHT 页共用 prefs
        // 浮球开关关闭时不创建（性能配置 → 多浏览页浮球）
        if (prefs.getBoolean(TaskBall.PREF_ON, true)) {
            taskBall = newTaskBall();
        }
        // 应用锁：先读上次保存的主题，再装锁屏 / 遮罩（要盖在浮球之上）
        appLock = new AppLock(this, prefs);
        appLock.attach();
        if (AppLock.enabled(prefs) && AppLock.hasPassword(prefs)) appLock.lockNow();
        // 视频 / MHT 页删除其他任务时发应用内广播，交给本页 JS 执行（播放不中断）
        registerTaskActionReceiver();
        // 原生播单换项时广播索引，JS 用它记录「中途经过的项」
        registerPlaylistIndexReceiver();

        String saved = prefs.getString("treeUri", null);
        if (saved != null) {
            treeUri = Uri.parse(saved);
        }
        web.loadUrl("file:///android_asset/index.html");
    }

    // 统一把悬浮球动作转给 JS；删除任务后 JS 会回推快照刷新本地球
    void dispatchTaskAction(String action, int targetId) {
        js("window.__onNativeTaskAction&&window.__onNativeTaskAction("
                + JSONObject.quote(action) + "," + targetId + ")");
    }

    // 悬浮球在 MainActivity 里的唯一构造点：开关 / 任务上限变化时会重建
    private TaskBall newTaskBall() {
        return new TaskBall(this, prefs, new TaskBall.Listener() {
            @Override
            public void onAction(String action, int targetId) {
                dispatchTaskAction(action, targetId);
            }
        });
    }

    // ============ 性能配置（来自网页端「软件配置」） ============
    private int prefInt(String key, int def) {
        try {
            return prefs.getInt(key, def);
        } catch (Exception e) {
            return def;
        }
    }

    // 线程池并发数可调：扩容先抬最大值再抬核心数，缩容顺序相反，避免 core > max 抛异常
    private void setPoolSize(java.util.concurrent.ThreadPoolExecutor pool, int n) {
        if (pool == null) return;
        int v = Math.max(1, Math.min(8, n));
        try {
            if (v >= pool.getMaximumPoolSize()) {
                pool.setMaximumPoolSize(v);
                pool.setCorePoolSize(v);
            } else {
                pool.setCorePoolSize(v);
                pool.setMaximumPoolSize(v);
            }
        } catch (Exception ignored) {
        }
    }

    // 启动时把持久化的并发参数应用到线程池
    private void applyPerfPrefs() {
        setPoolSize(scanPool, prefInt("scanConcurrency", 4));
        setPoolSize(thumbPool, prefInt("thumbConcurrency", 3));
    }

    private android.content.BroadcastReceiver taskActionReceiver;
    // 原生播单换项广播：只在应用内传递（setPackage 限定）
    private android.content.BroadcastReceiver playlistIndexReceiver;
    private void registerPlaylistIndexReceiver() {
        playlistIndexReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context context, Intent intent) {
                dispatchPlaylistIndex(intent.getIntExtra("index", -1));
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(ACTION_PLAYLIST_INDEX);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(playlistIndexReceiver, f, android.content.Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(playlistIndexReceiver, f);
        }
    }

    private void dispatchPlaylistIndex(final int idx) {
        if (web == null || idx < 0) return;
        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript(
                        "window.__onNativePlaylistIndex&&window.__onNativePlaylistIndex(" + idx + ")", null);
                } catch (Exception ignored) {}
            }
        });
    }

    private void registerTaskActionReceiver() {
        taskActionReceiver = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context context, Intent intent) {
                String action = intent.getStringExtra("action");
                int target = intent.getIntExtra("target", 0);
                if (action != null) dispatchTaskAction(action, target);
            }
        };
        android.content.IntentFilter f = new android.content.IntentFilter(TaskBall.BROADCAST_TASK_ACTION);
        // API33+ 必须显式声明导出标志；本广播只在应用内用 setPackage 限定
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(taskActionReceiver, f, android.content.Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(taskActionReceiver, f);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从视频 / MHT 页返回时，球可能在那些页被拖动 / 任务被删除：重载共享坐标与快照
        if (taskBall != null) {
            taskBall.reloadPosition();
            taskBall.refreshTasks();
        }
        if (appLock != null) appLock.onResumeEvent();
    }

    @Override
    protected void onPause() {
        if (appLock != null) appLock.onPauseEvent();
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (appLock != null) appLock.onStopEvent();
        super.onStop();
    }

    // 用 openFileDescriptor 的 statSize 拿真实大小，比 openAssetFileDescriptor 可靠
    private long queryDocSize(Uri doc, String id) {
        if (id != null) {
            Long cached = sizeCache.get(id);
            if (cached != null) {
                return cached;
            }
        }
        long s = queryDocSizeUncached(doc);
        if (s > 0 && id != null) {
            sizeCache.put(id, s);
        }
        return s;
    }
    private long queryDocSizeUncached(Uri doc) {
        ParcelFileDescriptor pfd = null;
        try {
            pfd = getContentResolver().openFileDescriptor(doc, "r");
            if (pfd != null) {
                long s = pfd.getStatSize();
                if (s > 0) {
                    return s;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Exception ignored) {
                }
            }
        }
        Cursor c = null;
        try {
            c = getContentResolver().query(doc, new String[]{OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst() && !c.isNull(0)) {
                return c.getLong(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return -1;
    }

    // 虚拟主机媒体请求：按文档 id 从 SAF 取流，支持视频拖动所需的 Range(206)
    private WebResourceResponse serveMedia(Uri u, Map<String, String> reqHeaders) {
        // URL 携带所属授权树，迟到的媒体请求不会因切页读到另一个根目录。
        String sourceTree = u.getQueryParameter("tree");
        Uri tree = sourceTree != null && sourceTree.length() > 0 ? Uri.parse(sourceTree) : treeUri;
        String id = u.getQueryParameter("d");
        if (tree == null || id == null || id.length() == 0) {
            return emptyResponse();
        }
        AssetFileDescriptor afd = null;
        try {
            final Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, id);
            String mime = getContentResolver().getType(doc);
            if (mime == null || mime.length() == 0 || "application/octet-stream".equals(mime)
                    || "content/unknown".equals(mime)) {
                String n = u.getQueryParameter("n");
                String gm = guessMime(n == null ? "" : n);
                if (gm != null) {
                    mime = gm;
                }
            }
            if (mime == null) {
                mime = "application/octet-stream";
            }
            // 直接以普通文件方式打开，base=0，再取一次真实长度
            String sizeKey = doc.toString();
            long total = queryDocSize(doc, sizeKey);
            afd = getContentResolver().openAssetFileDescriptor(doc, "r");
            if (afd == null) {
                return emptyResponse();
            }
            long declared = afd.getDeclaredLength();
            if (declared > 0) {
                total = declared;
                sizeCache.put(sizeKey, total);
            }
            final long baseOff = afd.getStartOffset();
            final long totalLen = total;
            Map<String, String> headers = new HashMap<>();
            headers.put("Accept-Ranges", "bytes");
            // 允许 file:// 页面把视频帧画入 canvas 生成封面
            headers.put("Access-Control-Allow-Origin", "*");
            // 页面是 file://（origin=null），媒体是 https 跨域：Accept-Ranges / Content-Range
            // 不在 CORS 响应白名单里，不显式 expose 的话 pdf.js 读不到，会判定
            // 「不支持 Range」→ 整包下载（大 PDF 卡顿/吃内存），分片预读也失效
            headers.put("Access-Control-Expose-Headers", "Accept-Ranges, Content-Range, Content-Length");
            // 视频分片禁止缓存（拖进度必须重新请求 Range）；图片允许 WebView 缓存，
            // 网格来回滚动时直接命中缓存，不再重开 SAF 描述符重复解码原图
            headers.put("Cache-Control",
                    mime != null && mime.startsWith("video/") ? "no-store" : "max-age=604800");
            FileInputStream fis = new FileInputStream(afd.getFileDescriptor());
            String range = reqHeaders != null ? reqHeaders.get("Range") : null;
            if (range == null) {
                range = reqHeaders != null ? reqHeaders.get("range") : null;
            }
            // 没有可靠长度或无 Range：从 0 给流，交给内核处理
            if (totalLen <= 0 || range == null || !range.startsWith("bytes=")) {
                positionInput(fis, baseOff);
                long lim = totalLen > 0 ? totalLen : Long.MAX_VALUE;
                if (totalLen > 0) {
                    // 显式长度便于内核写入 HTTP 缓存，回滚重看不重复走 SAF
                    headers.put("Content-Length", String.valueOf(totalLen));
                }
                return new WebResourceResponse(mime, null, 200, "OK", headers,
                        new BoundedInputStream(new BufferedInputStream(fis, 65536), lim, afd));
            }
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash < 0 || spec.indexOf(',') >= 0) {
                fis.close();
                afd.close();
                Map<String, String> bad = new HashMap<>();
                bad.put("Content-Range", "bytes */" + totalLen);
                return new WebResourceResponse(null, null, 416, "Requested Range Not Satisfiable", bad,
                        new ByteArrayInputStream(new byte[0]));
            }
            long start;
            long end = totalLen - 1;
            try {
            if (dash == 0) {
                long suffix = Long.parseLong(spec.substring(1).trim());
                start = Math.max(0, totalLen - suffix);
            } else {
                start = Long.parseLong(spec.substring(0, dash).trim());
                String tail = dash + 1 < spec.length() ? spec.substring(dash + 1).trim() : "";
                if (tail.length() > 0) {
                    long e2 = Long.parseLong(tail);
                    if (e2 < end) {
                        end = e2;
                    }
                }
            }
            } catch (NumberFormatException badRange) {
                fis.close();
                afd.close();
                Map<String, String> bad = new HashMap<>();
                bad.put("Content-Range", "bytes */" + totalLen);
                return new WebResourceResponse(null, null, 416, "Requested Range Not Satisfiable", bad,
                        new ByteArrayInputStream(new byte[0]));
            }
            if (start < 0 || end < 0 || start > end || start >= totalLen) {
                Map<String, String> rh = new HashMap<>();
                rh.put("Content-Range", "bytes */" + totalLen);
                rh.put("Access-Control-Allow-Origin", "*");
                fis.close();
                afd.close();
                return new WebResourceResponse(null, null, 416, "Requested Range Not Satisfiable", rh,
                        new ByteArrayInputStream(new byte[0]));
            }
            long len = end - start + 1;
            headers.put("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
            // 206 带明确 Content-Length，内核才能正确缓存分片，回滚重看直接命中
            headers.put("Content-Length", String.valueOf(len));
            positionInput(fis, baseOff + start);
            return new WebResourceResponse(mime, null, 206, "Partial Content", headers,
                    new BoundedInputStream(new BufferedInputStream(fis, 65536), len, afd));
        } catch (Exception e) {
            if (afd != null) {
                try {
                    afd.close();
                } catch (Exception ignored) {
                }
            }
            return emptyResponse();
        }
    }

    // 可 seek 描述符直接定位；管道等不可 seek 提供方顺序跳过，普通 0 偏移不强制 seek。
    private static void positionInput(FileInputStream fis, long offset) throws java.io.IOException {
        if (offset <= 0) return;
        try {
            fis.getChannel().position(offset);
        } catch (java.io.IOException seekError) {
            byte[] buf = new byte[8192];
            long left = offset;
            while (left > 0) {
                int n = fis.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new java.io.IOException("Unexpected EOF");
                left -= n;
            }
        }
    }

    // 限制读取字节数，读完自动关闭底层描述符
    private static final class BoundedInputStream extends FilterInputStream {
        private long left;
        private boolean closed;
        private final AssetFileDescriptor afd;
        private BoundedInputStream(InputStream in, long limit, AssetFileDescriptor fd) {
            super(in);
            left = limit;
            afd = fd;
        }
        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                super.close();
            } finally {
                if (afd != null) afd.close();
            }
        }
        @Override
        public int read() throws IOException {
            if (left <= 0) {
                return -1;
            }
            int r = super.read();
            if (r >= 0) {
                left--;
            }
            if (r < 0 || left == 0) {
                close();
            }
            return r;
        }
        @Override
        public int read(byte[] b, int off, int cnt) throws IOException {
            if (left <= 0) {
                return -1;
            }
            int n = super.read(b, off, (int) Math.min(cnt, left));
            if (n > 0) {
                left -= n;
                if (left == 0) close();
            } else if (n < 0) {
                close();
            }
            return n;
        }
    }

    private static String guessMime(String n) {
        String s = n.toLowerCase();
        if (s.endsWith(".mp4") || s.endsWith(".m4v")) {
            return "video/mp4";
        }
        if (s.endsWith(".webm")) {
            return "video/webm";
        }
        if (s.endsWith(".mkv")) {
            return "video/x-matroska";
        }
        if (s.endsWith(".mov")) {
            return "video/quicktime";
        }
        if (s.endsWith(".3gp")) {
            return "video/3gpp";
        }
        if (s.endsWith(".ts")) {
            return "video/mp2t";
        }
        if (s.endsWith(".pdf")) {
            return "application/pdf";
        }
        return URLConnection.guessContentTypeFromName(n);
    }

    private WebResourceResponse emptyResponse() {
        return new WebResourceResponse("text/plain", "utf-8", new ByteArrayInputStream(new byte[0]));
    }

    // evaluateJavascript 必须在主线程调用
    private void js(final String code) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                web.evaluateJavascript(code, null);
            }
        });
    }

    // 在 UI 投递时再校验，取消/切浏览页后已排队的旧树回调也不能落到新页。
    private void scanJs(final Uri tree, final int gen, final String code) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (gen == scanGen && tree.equals(treeUri) && !isFinishing()) {
                    web.evaluateJavascript(code, null);
                }
            }
        });
    }

    private void startTreePicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_TREE);
        } catch (Exception e) {
            js("window.__onTreeError&&window.__onTreeError(" + JSONObject.quote(e.toString()) + ")");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VIDEO || requestCode == REQ_MHT) {
            // 封面帧先回 JS（要用它写 vid: 封面），再走常规的任务动作回传
            if (requestCode == REQ_VIDEO && resultCode == RESULT_OK && data != null) {
                String cover = data.getStringExtra(RES_COVER);
                if (cover != null && cover.length() > 0) {
                    js("window.__onVideoCoverFrame&&window.__onVideoCoverFrame("
                            + JSONObject.quote(cover) + ")");
                }
            }
            handleNativeTaskResult(resultCode, data);
            return;
        }
        // 收藏导出：写入 JSON 到用户选择的文件
        if (requestCode == REQ_FAV_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingFavExportJson != null) {
                final Uri uri = data.getData();
                final String content = pendingFavExportJson;
                pendingFavExportJson = null;
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean ok = false;
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                            if (os != null) {
                                os.write(content.getBytes("UTF-8"));
                                os.flush();
                                ok = true;
                            }
                        } catch (Exception ignored) {
                        }
                        js("window.__onJsonExportDone&&window.__onJsonExportDone(" + ok + ")");
                    }
                });
            } else {
                pendingFavExportJson = null;
                js("window.__onJsonExportDone&&window.__onJsonExportDone(false)");
            }
            return;
        }
        // 收藏导入：读取 JSON 并回传 JS
        if (requestCode == REQ_FAV_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri uri = data.getData();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        String json = null;
                        try (InputStream is = getContentResolver().openInputStream(uri)) {
                            if (is != null) {
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[4096];
                                int n;
                                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                                json = bos.toString("UTF-8");
                            }
                        } catch (Exception ignored) {
                        }
                        if (json != null) {
                            js("window.__onFavImport&&window.__onFavImport(" + JSONObject.quote(json) + ")");
                        }
                    }
                });
            }
            return;
        }
        // 标签导出：写入 JSON 到用户选择的文件
        if (requestCode == REQ_TAG_EXPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingTagExportJson != null) {
                final Uri uri = data.getData();
                final String content = pendingTagExportJson;
                pendingTagExportJson = null;
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean ok = false;
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                            if (os != null) {
                                os.write(content.getBytes("UTF-8"));
                                os.flush();
                                ok = true;
                            }
                        } catch (Exception ignored) {
                        }
                        js("window.__onJsonExportDone&&window.__onJsonExportDone(" + ok + ")");
                    }
                });
            } else {
                pendingTagExportJson = null;
                js("window.__onJsonExportDone&&window.__onJsonExportDone(false)");
            }
            return;
        }
        // 标签导入：读取 JSON 并回传 JS（合并 / 覆盖由 JS 决定）
        if (requestCode == REQ_TAG_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri uri = data.getData();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        String json = null;
                        try (InputStream is = getContentResolver().openInputStream(uri)) {
                            if (is != null) {
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                                json = bos.toString("UTF-8");
                            }
                        } catch (Exception ignored) {
                        }
                        if (json != null) {
                            js("window.__onTagsPicked&&window.__onTagsPicked(" + JSONObject.quote(json) + ")");
                        }
                    }
                });
            }
            return;
        }
        // 备份 zip 导出：写二进制
        if (requestCode == REQ_BYTES_EXPORT) {
            final String b64 = pendingBytesB64;
            pendingBytesB64 = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && b64 != null) {
                final Uri uri = data.getData();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean ok = false;
                        try {
                            byte[] bytes = android.util.Base64.decode(b64, android.util.Base64.NO_WRAP);
                            try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                                if (os != null) {
                                    os.write(bytes);
                                    os.flush();
                                    ok = true;
                                }
                            }
                        } catch (Exception ignored) {
                        }
                        js("window.__onExportDone&&window.__onExportDone(" + ok + ")");
                    }
                });
            } else {
                js("window.__onExportDone&&window.__onExportDone(false)");
            }
            return;
        }
        // 备份 zip 导入：整包读成 base64 回传 JS
        if (requestCode == REQ_ZIP_IMPORT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri uri = data.getData();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        String b64 = "";
                        try (InputStream is = getContentResolver().openInputStream(uri)) {
                            if (is != null) {
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[16384];
                                int n;
                                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                                b64 = android.util.Base64.encodeToString(bos.toByteArray(),
                                        android.util.Base64.NO_WRAP);
                            }
                        } catch (Exception ignored) {
                        }
                        js("window.__onZipPicked&&window.__onZipPicked(" + JSONObject.quote(b64) + ")");
                    }
                });
            } else {
                js("window.__onZipPickCancel&&window.__onZipPickCancel()");
            }
            return;
        }
        // 背景图：整张图读成 base64 回传 JS（不走 WebView 的 <input type=file>，
        // 那个的 change 信号在部分机型上会拖到切页才派发）
        if (requestCode == REQ_WALL_IMAGE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final Uri uri = data.getData();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        String b64 = "";
                        try (InputStream is = getContentResolver().openInputStream(uri)) {
                            if (is != null) {
                                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[16384];
                                int n;
                                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                                b64 = android.util.Base64.encodeToString(bos.toByteArray(),
                                        android.util.Base64.NO_WRAP);
                            }
                        } catch (Exception ignored) {
                        }
                        js("window.__onWallImagePicked&&window.__onWallImagePicked(" + JSONObject.quote(b64) + ")");
                    }
                });
            } else {
                js("window.__onWallImagePicked&&window.__onWallImagePicked('')");
            }
            return;
        }
        // 本地图片封面选择回调
        if (requestCode == REQ_FILE_CHOOSER) {
            if (mFilePathCallback != null) {
                Uri[] results = null;
                if (resultCode == RESULT_OK && data != null) {
                    String dataString = data.getDataString();
                    if (dataString != null) {
                        results = new Uri[]{Uri.parse(dataString)};
                    }
                }
                mFilePathCallback.onReceiveValue(results);
                mFilePathCallback = null;
            }
            return;
        }
        if (requestCode != REQ_TREE) {
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            js("window.__onTreeCancel&&window.__onTreeCancel()");
            return;
        }
        Uri uri = data.getData();
        try {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
            }
            treeUri = uri;
            prefs.edit().putString("treeUri", uri.toString()).apply();
            scanTree(uri);
        } catch (Exception e) {
            js("window.__onTreeError&&window.__onTreeError(" + JSONObject.quote(e.toString()) + ")");
        }
    }

    // 原生视频 / MHT 页浮球动作回传：取消（按返回）视为 close，OK 携带 switch/new
    private void handleNativeTaskResult(int resultCode, Intent data) {
        String action = "close";
        int target = 0;
        int index = -1;
        if (resultCode == RESULT_OK && data != null) {
            String a = data.getStringExtra(RES_ACTION);
            if (a != null && a.length() > 0) action = a;
            target = data.getIntExtra(RES_TARGET, 0);
            index = data.getIntExtra(RES_INDEX, -1);
        }
        final String code = "window.__onNativeTaskAction&&window.__onNativeTaskAction("
                + JSONObject.quote(action) + "," + target + "," + index + ")";
        js(code);
    }

    private int appDp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private android.widget.TextView appDialogBtn(String text, int bgColor, int textColor) {
        android.widget.TextView b = new android.widget.TextView(this);
        b.setText(text);
        b.setTextColor(textColor);
        b.setTextSize(14);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setGravity(android.view.Gravity.CENTER);
        b.setPadding(appDp(12), appDp(11), appDp(12), appDp(11));
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(bgColor);
        g.setCornerRadius(appDp(10));
        b.setBackground(g);
        return b;
    }

    // App 统一弹窗样式：深色圆角面板 + 白底「取消」+ 红底「确定」，用于 JS alert / confirm / prompt 兜底
    private void showAppDialog(String title, String message, String defaultValue, String okText,
                               boolean showCancel,
                               final java.util.function.Consumer<String> onOk,
                               final Runnable onCancel) {
        final android.app.Dialog dlg = new android.app.Dialog(this);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(appDp(18), appDp(18), appDp(18), appDp(16));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0xFF1C1C1C);
        bg.setCornerRadius(appDp(16));
        bg.setStroke(appDp(1), 0xFF2E2E2E);
        box.setBackground(bg);

        if (title != null && title.length() > 0) {
            android.widget.TextView t = new android.widget.TextView(this);
            t.setText(title);
            t.setTextColor(0xFFF0F0F0);
            t.setTextSize(16);
            t.setTypeface(null, android.graphics.Typeface.BOLD);
            t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(0, 0, 0, appDp(10));
            box.addView(t);
        }
        if (message != null && message.length() > 0) {
            android.widget.TextView msg = new android.widget.TextView(this);
            msg.setText(message);
            msg.setTextColor(0xFFBDBDBD);
            msg.setTextSize(13);
            msg.setGravity(android.view.Gravity.CENTER);
            msg.setLineSpacing(appDp(2), 1f);
            msg.setPadding(0, 0, 0, appDp(defaultValue != null ? 10 : 14));
            box.addView(msg);
        }

        final android.widget.EditText input;
        if (defaultValue != null) {
            input = new android.widget.EditText(this);
            input.setText(defaultValue);
            input.setSingleLine(true);
            input.setTextColor(0xFFEEEEEE);
            input.setBackgroundColor(0xFF333333);
            input.setPadding(appDp(10), appDp(8), appDp(10), appDp(8));
            android.widget.LinearLayout.LayoutParams ilp = new android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
            ilp.bottomMargin = appDp(14);
            box.addView(input, ilp);
        } else {
            input = null;
        }

        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        box.addView(row);

        if (showCancel) {
            android.widget.TextView cancel = appDialogBtn("取消", UiTheme.player ? UiTheme.accent : 0xFFFFFFFF, UiTheme.player ? UiTheme.accentFg : 0xFF111111);
            cancel.setOnClickListener(v -> {
                dlg.dismiss();
                if (onCancel != null) onCancel.run();
            });
            android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(cancel, clp);
        }

        android.widget.TextView ok = appDialogBtn(okText == null ? "确定" : okText, 0xFFD2413A, 0xFFFFFFFF);
        ok.setOnClickListener(v -> {
            String val = input != null ? input.getText().toString() : "";
            dlg.dismiss();
            if (onOk != null) onOk.accept(val);
        });
        android.widget.LinearLayout.LayoutParams olp = showCancel
                ? new android.widget.LinearLayout.LayoutParams(0,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                : new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        if (showCancel) olp.leftMargin = appDp(10);
        row.addView(ok, olp);

        // 返回键 / 点屏幕外取消：按取消回调处理（alert 传的是 confirm，保持原行为）
        dlg.setOnCancelListener(d -> {
            if (onCancel != null) onCancel.run();
        });
        dlg.setContentView(box);
        android.view.Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            int maxW = getResources().getDisplayMetrics().widthPixels - appDp(48);
            lp.width = Math.min(maxW, appDp(330));
            w.setAttributes(lp);
        }
        dlg.show();
    }

    // 新选目录 / 手动刷新：显 loading 全量扫描，成功后覆盖树缓存
    private void scanTree(final Uri tree) {
        final int gen = ++scanGen;
        io.execute(new Runnable() {
            @Override
            public void run() {
                runFullScan(tree, false, gen);
            }
        });
    }

    // 历史重开：缓存命中则先秒进，再后台静默全量重扫；无缓存走正常 loading 扫描
    private void scanTreeCachedFirst(final Uri tree) {
        final int gen = ++scanGen;
        io.execute(new Runnable() {
            @Override
            public void run() {
                String cached = readTreeCache(tree);
                if (gen != scanGen) {
                    return;
                }
                if (cached != null) {
                    scanJs(tree, gen, "window.__onTreeCached&&window.__onTreeCached(" + cached + ")");
                    // 打开目录时自动重扫=关：只用缓存秒开，不后台重扫（手动刷新仍会全量扫描）
                    if (prefs.getBoolean(K_RESCAN_ON_OPEN, true)) {
                        runFullScan(tree, true, gen);
                    }
                } else {
                    runFullScan(tree, false, gen);
                }
            }
        });
    }

    // 全量扫描：4 路并行查询子目录，Phaser 协调；background 为静默模式（不报错、走更新回调）
    private void runFullScan(Uri tree, boolean background, final int gen) {
        try {
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            String rootName = queryName(tree, rootId);
            if (gen != scanGen) {
                return;
            }
            // 根文档查不到：文件夹已被删除或存储未挂载（授权记录可能仍在，不能再兜底成空树）
            if (rootName == null || rootName.length() == 0) {
                String uriJson = JSONObject.quote(tree.toString());
                if (background) {
                    scanJs(tree, gen, "window.__onTreeGone&&window.__onTreeGone(" + uriJson + ")");
                    // 首页「刷新全部」按目录串行推进：这个回调不受「当前活动树」门控
                    js("window.__onBulkTreeDone&&window.__onBulkTreeDone(" + uriJson + ",true)");
                } else {
                    scanJs(tree, gen, "window.__onTreeError&&window.__onTreeError("
                            + JSONObject.quote("文件夹不存在或无法访问") + "," + uriJson + ")");
                }
                return;
            }
            prefs.edit().putString("treeName", rootName).apply();
            addRecord(tree.toString(), rootName);

            final JSONObject root = new JSONObject();
            root.put("name", rootName);
            root.put("path", "");
            root.put("id", rootId);
            root.put("uri", tree.toString());
            root.put("dirs", new JSONArray());
            root.put("files", new JSONArray());

            final java.util.concurrent.atomic.AtomicInteger count =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            // 进度回调 500ms 节流，避免上万项时上百次 JS 桥往返
            final java.util.concurrent.atomic.AtomicLong lastUi =
                    new java.util.concurrent.atomic.AtomicLong(0L);
            final java.util.concurrent.atomic.AtomicReference<Exception> firstErr =
                    new java.util.concurrent.atomic.AtomicReference<Exception>(null);
            final java.util.concurrent.Phaser phaser = new java.util.concurrent.Phaser(1);
            phaser.register();
            scanPool.execute(new DirTask(tree, rootId, root, "", phaser, count, lastUi, firstErr, gen));
            phaser.arriveAndAwaitAdvance();

            // 等待期间用户已取消或已发起新扫描：结果作废，不写缓存不回调
            if (gen != scanGen) {
                return;
            }
            Exception err = firstErr.get();
            if (err != null) {
                if (!background) {
                    scanJs(tree, gen, "window.__onTreeError&&window.__onTreeError(" + JSONObject.quote(err.toString()) + ")");
                } else {
                    // 后台扫描出错也要让「刷新全部」推进到下一个目录
                    js("window.__onBulkTreeDone&&window.__onBulkTreeDone("
                            + JSONObject.quote(tree.toString()) + ",true)");
                }
                return;
            }

            String json = root.toString()
                    .replace("\u2028", "\\u2028")
                    .replace("\u2029", "\\u2029");
            writeTreeCache(tree, json);
            String cb = background
                    ? "window.__onTreeUpdate&&window.__onTreeUpdate("
                    : "window.__onTree&&window.__onTree(";
            scanJs(tree, gen, cb + json + ")");
            // 后台重扫完成（缓存已写）：告诉 JS「这个目录扫完了」，供首页「刷新全部」串行推进。
            // 必须走 js()：scanJs() 只回传当前活动树，别的根的 __onTreeUpdate 会被丢掉。
            if (background) js("window.__onBulkTreeDone&&window.__onBulkTreeDone("
                    + JSONObject.quote(tree.toString()) + ")");
        } catch (Exception e) {
            // 前台加载失败显式报错并带 uri 供标记失效；后台瞬时异常静默，不打扰也不误标
            if (!background) {
                scanJs(tree, gen, "window.__onTreeError&&window.__onTreeError("
                        + JSONObject.quote(e.toString()) + ","
                        + JSONObject.quote(tree.toString()) + ")");
            } else {
                js("window.__onBulkTreeDone&&window.__onBulkTreeDone("
                        + JSONObject.quote(tree.toString()) + ",true)");
            }
        }
    }

    // 单个目录的扫描任务：结束必须 arriveAndDeregister
    private final class DirTask implements Runnable {
        private final Uri tree;
        private final String docId;
        private final JSONObject node;
        private final String path;
        private final java.util.concurrent.Phaser phaser;
        private final java.util.concurrent.atomic.AtomicInteger count;
        private final java.util.concurrent.atomic.AtomicLong lastUi;
        private final java.util.concurrent.atomic.AtomicReference<Exception> firstErr;
        private final int gen;

        DirTask(Uri tree, String docId, JSONObject node, String path,
                java.util.concurrent.Phaser phaser,
                java.util.concurrent.atomic.AtomicInteger count,
                java.util.concurrent.atomic.AtomicLong lastUi,
                java.util.concurrent.atomic.AtomicReference<Exception> firstErr,
                int gen) {
            this.tree = tree;
            this.docId = docId;
            this.node = node;
            this.path = path;
            this.phaser = phaser;
            this.count = count;
            this.lastUi = lastUi;
            this.firstErr = firstErr;
            this.gen = gen;
        }

        private final java.util.concurrent.atomic.AtomicBoolean finished =
                new java.util.concurrent.atomic.AtomicBoolean(false);

        private void finish() {
            // 执行结束与被 shutdownNow 从队列移除都只注销一次。
            if (finished.compareAndSet(false, true)) phaser.arriveAndDeregister();
        }

        void cancel() {
            finish();
        }

        @Override
        public void run() {
            try {
                walkOnce();
            } finally {
                finish();
            }
        }

        // 只查一层目录：子目录先按 query 顺序登记进父节点，游标关闭后再提交并行任务
        private void walkOnce() {
            // 排队期间扫描已被取消：立即收工，绝不 register 新任务
            if (gen != scanGen) {
                return;
            }
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
            Cursor c = null;
            try {
                c = getContentResolver().query(children, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        DocumentsContract.Document.COLUMN_SIZE
                }, null, null, null);
                if (c == null) {
                    throw new IOException("Directory query returned no cursor");
                }
                java.util.ArrayList<DirTask> pending = null;
                while (c.moveToNext()) {
                    if (gen != scanGen) {
                        break;
                    }
                    String id = c.getString(0);
                    String name = c.getString(1);
                    String mime = c.getString(2);
                    long modified = c.isNull(3) ? 0L : c.getLong(3);
                    if (id == null || name == null) {
                        continue;
                    }
                    String childPath = path + "/" + name;
                    if (DIR_MIME.equals(mime)) {
                        JSONObject d = new JSONObject();
                        d.put("name", name);
                        d.put("id", id);
                        d.put("path", childPath);
                        d.put("dirs", new JSONArray());
                        d.put("files", new JSONArray());
                        // 文件夹也带修改时间：JS 端「按修改时间排序」要用。
                        // 以前只有文件写 m，目录一律被当成 0，导致文件夹之间永远平局（排序对文件夹等于没生效）
                        if (modified != 0L) {
                            d.put("m", modified);
                        }
                        // 父节点数组只由本任务写入，保持 query 顺序；子任务稍后只填充 d 内部
                        node.getJSONArray("dirs").put(d);
                        if (pending == null) {
                            pending = new java.util.ArrayList<DirTask>();
                        }
                        pending.add(new DirTask(tree, id, d, childPath, phaser, count, lastUi, firstErr, gen));
                    } else {
                        JSONObject f = new JSONObject();
                        f.put("name", name);
                        f.put("path", childPath);
                        f.put("id", id);
                        long fsize = c.isNull(4) ? 0L : c.getLong(4);
                        f.put("size", fsize);
                        if (modified != 0L) {
                            f.put("m", modified);
                        }
                        // 无后缀文件（Chrome/Edge 另存的 mhtml 常见）：按需探测内容，识别到就标成 mht
                        if (name.indexOf('.') < 0 && prefs.getBoolean("scanExtless", true)
                                && probeMht(tree, id, fsize, modified)) {
                            f.put("mt", "mht");
                        }
                        node.getJSONArray("files").put(f);
                    }
                    int n = count.incrementAndGet();
                    if ((n & 255) == 0 && gen == scanGen) {
                        long now = android.os.SystemClock.elapsedRealtime();
                        long prev = lastUi.get();
                        if (now - prev >= 500 && lastUi.compareAndSet(prev, now)) {
                            final int fn = n;
                            scanJs(tree, gen, "window.__onWalkProgress&&window.__onWalkProgress(" + fn + ")");
                            // 带 uri 的进度：不受「当前活动树」限制，供首页「刷新全部」按目录显示进度
                            js("window.__onWalkProgressAny&&window.__onWalkProgressAny(" + fn + ","
                                    + JSONObject.quote(tree.toString()) + ")");
                        }
                    }
                }
                c.close();
                c = null;
                if (pending != null && gen == scanGen) {
                    for (DirTask t : pending) {
                        // register 必须先于 execute，杜绝任务先 arrive 导致 Phaser 提前放行
                        phaser.register();
                        scanPool.execute(t);
                    }
                }
            } catch (Exception e) {
                firstErr.compareAndSet(null, e);
            } finally {
                if (c != null) {
                    c.close();
                }
            }
        }
    }

    // ============ 目录树索引缓存（filesDir/treecache，与历史记录一一对应） ============

    // 读文件头判断是不是 MHTML；按完整树 URI + 文档 ID + 大小 + 修改时间缓存。
    private final android.util.LruCache<String, Boolean> mhtProbeCache =
            new android.util.LruCache<>(512);

    private boolean probeMht(Uri tree, String docId, long size, long mtime) {
        if (docId == null || docId.length() == 0 || tree == null) return false;
        String key = tree.toString() + "|" + docId + "|" + size + "|" + mtime;
        Boolean hit = mhtProbeCache.get(key);
        if (hit != null) return hit;
        boolean ok = false;
        boolean readOk = false;
        ParcelFileDescriptor pfd = null;
        try {
            Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
            pfd = getContentResolver().openFileDescriptor(doc, "r");
            if (pfd != null) {
                InputStream is = new java.io.FileInputStream(pfd.getFileDescriptor());
                try {
                    byte[] b = new byte[8192];
                    int n = is.read(b);
                    if (n > 0) {
                        String head = new String(b, 0, n, "ISO-8859-1");
                        boolean boundary = head.indexOf("boundary") >= 0;
                        ok = head.contains("Saved by Blink")
                                || (head.contains("multipart/") && boundary)
                                || (head.indexOf("From:") >= 0 && head.contains("MIME-Version") && boundary)
                                || (head.contains("Content-Location") && boundary);
                    }
                    readOk = true;
                } finally {
                    try {
                        is.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (pfd != null) try {
                pfd.close();
            } catch (Exception ignored) {
            }
        }
        // 读取失败与“确定不是 MHT”分开：临时错误不得写入稳定缓存。
        if (readOk) mhtProbeCache.put(key, ok);
        return ok;
    }

    private java.io.File treeCacheFile(Uri tree) {        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(tree.toString().getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b & 0xff));
            }
            java.io.File dir = new java.io.File(getFilesDir(), "treecache");
            if (!dir.isDirectory()) {
                dir.mkdirs();
            }
            return new java.io.File(dir, sb.toString() + ".json");
        } catch (Exception e) {
            return null;
        }
    }

    private String readTreeCache(Uri tree) {
        java.io.FileInputStream fis = null;
        try {
            final java.io.File f = treeCacheFile(tree);
            if (f == null || !f.isFile() || f.length() == 0) {
                return null;
            }
            // 文件超过上限说明读取必然截断，直接判损坏，交给全量扫描；上限 0 = 不限制
            long flen = f.length();
            int maxMb = prefInt("treeCacheMB", 64);
            if (maxMb > 0 && flen > maxMb * 1024L * 1024L) {
                f.delete();
                return null;
            }
            int len = (int) flen;
            byte[] b = new byte[len];
            fis = new java.io.FileInputStream(f);
            int off = 0, r;
            while (off < len && (r = fis.read(b, off, len - off)) > 0) {
                off += r;
            }
            if (off != len) {
                // 读不满说明文件被写坏（进程被杀等），删掉避免每次启动都解析失败
                f.delete();
                return null;
            }
            String s = new String(b, 0, off, "UTF-8");
            if (!validTreeJson(s)) {
                f.delete();
                return null;
            }
            return s;
        } catch (Exception e) {
            return null;
        } finally {
            if (fis != null) {
                try {
                    fis.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    // 树缓存完整性校验：语法可解析且根节点必备字段齐全，损坏/截断的 JSON 不得注入 WebView
    private boolean validTreeJson(String s) {
        try {
            JSONObject root = new JSONObject(s);
            String name = root.optString("name", null);
            if (name == null || name.length() == 0) {
                return false;
            }
            if (!(root.get("dirs") instanceof JSONArray)
                    || !(root.get("files") instanceof JSONArray)) {
                return false;
            }
            // 递归校验每个节点结构，截断文件往往缺尾括号或半截节点
            return validTreeNodes(root);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean validTreeNodes(JSONObject n) {
        try {
            JSONArray dirs = n.getJSONArray("dirs");
            JSONArray files = n.getJSONArray("files");
            for (int i = 0; i < dirs.length(); i++) {
                JSONObject d = dirs.optJSONObject(i);
                if (d == null || d.optString("path", "").length() == 0
                        || !validTreeNodes(d)) {
                    return false;
                }
            }
            for (int i = 0; i < files.length(); i++) {
                JSONObject fo = files.optJSONObject(i);
                if (fo == null || fo.optString("name", "").length() == 0
                        || fo.optString("path", "").length() == 0) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void writeTreeCache(Uri tree, String json) {
        try {
            java.io.File f = treeCacheFile(tree);
            if (f == null || !validTreeJson(json)) {
                return;
            }
            // 先写临时文件再改名，保证缓存文件要么是旧完整版要么是新完整版，不会留下半截 JSON
            java.io.File tmp = new java.io.File(f.getParentFile(), f.getName() + ".tmp");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp);
            try {
                fos.write(json.getBytes("UTF-8"));
                fos.getFD().sync();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(f)) {
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private String queryName(Uri tree, String docId) {
        Uri self = DocumentsContract.buildDocumentUriUsingTree(tree, docId);
        Cursor c = null;
        try {
            c = getContentResolver().query(self,
                    new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        return null;
    }

    private static boolean isImage(String n) {
        String s = n.toLowerCase();
        return s.endsWith(".jpg") || s.endsWith(".jpeg") || s.endsWith(".jfif")
                || s.endsWith(".png") || s.endsWith(".gif") || s.endsWith(".webp")
                || s.endsWith(".bmp") || s.endsWith(".avif") || s.endsWith(".svg");
    }

    private static boolean isVideo(String n) {
        String s = n.toLowerCase();
        return s.endsWith(".mp4") || s.endsWith(".m4v") || s.endsWith(".webm")
                || s.endsWith(".mkv") || s.endsWith(".mov") || s.endsWith(".3gp") || s.endsWith(".ts");
    }

    private static boolean isMht(String n) {
        String s = n.toLowerCase();
        return s.endsWith(".mht") || s.endsWith(".mhtml");
    }

    private static boolean isTxt(String n) {
        return n.toLowerCase().endsWith(".txt");
    }

    private static boolean isPdf(String n) {
        return n.toLowerCase().endsWith(".pdf");
    }

    // ============ 文件夹授权记录（最新在前） ============
    private JSONArray recordsJson() {
        try {
            return new JSONArray(prefs.getString(K_RECORDS, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void addRecord(String uri, String name) {
        try {
            JSONArray old = recordsJson();
            // 纯添加顺序：已存在则不改动位置（访问不再重排），仅不存在时追加到末尾
            for (int i = 0; i < old.length(); i++) {
                JSONObject r = old.optJSONObject(i);
                if (r != null && uri.equals(r.optString("uri"))) {
                    prefs.edit()
                            .putString("treeUri", uri)
                            .putString("treeName", name)
                            .apply();
                    return;
                }
            }
            JSONObject rec = new JSONObject();
            rec.put("uri", uri);
            rec.put("name", name);
            JSONArray out = new JSONArray();
            // 已授权文件夹保存上限（0 = 不限制）
            int lim = prefInt("recordsLimit", 0);
            int start = lim > 0 && old.length() >= lim ? old.length() - lim + 1 : 0;
            for (int i = start; i < old.length(); i++) {
                JSONObject r = old.optJSONObject(i);
                if (r != null) out.put(r);
            }
            out.put(rec);
            prefs.edit()
                    .putString(K_RECORDS, out.toString())
                    .putString("treeUri", uri)
                    .putString("treeName", name)
                    .apply();
        } catch (Exception ignored) {
        }
    }

    // 删除记录并尝试释放持久授权；返回删的是不是当前正在看的文件夹
    private boolean removeRecord(String uri) {
        JSONArray old = recordsJson();
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject r = old.optJSONObject(i);
            if (r != null && !uri.equals(r.optString("uri"))) {
                out.put(r);
            }
        }
        prefs.edit().putString(K_RECORDS, out.toString()).apply();
        // 与历史记录一一对应的目录树索引一并删除
        java.io.File cf = treeCacheFile(Uri.parse(uri));
        if (cf != null && cf.isFile()) {
            cf.delete();
        }
        try {
            getContentResolver().releasePersistableUriPermission(
                    Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
        boolean current = treeUri != null && uri.equals(treeUri.toString());
        if (current) {
            treeUri = null;
            prefs.edit().remove("treeUri").remove("treeName").apply();
        }
        return current;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (viewerOn && volumeKeys && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                // 音量减前进一页，音量加后退一页；rl 方向由 JS 内部处理
                int dir = code == KeyEvent.KEYCODE_VOLUME_DOWN ? 1 : -1;
                web.evaluateJavascript("window.readerGo&&readerGo(" + dir + ")", null);
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // 锁屏时吞掉返回键
        if (appLock != null && appLock.isLocked()) return;
        // 多浏览页浮球面板展开时，返回键先收起面板（原生浮层，JS 管不到）
        if (taskBall != null && taskBall.collapseIfExpanded()) return;
        if (web == null) {
            super.onBackPressed();
            return;
        }
        // 返回逻辑完全交给 JS：appBack() 返回 false 才表示「这里没有可后退的界面」，此时才退出 App。
        // 不再读取 JS 主动推送的 backable 标记：那个标记只要有一次状态变化漏调 syncBack() 就会过期，
        // 表现就是「某些页面（直达分组页 / 组内文件夹等）按返回直接退出 App」。
        // JS 抛异常时按「已处理」处理，宁可返回键暂时没反应，也不能把用户踢出 App。
        web.evaluateJavascript(
                "(function(){try{if(!window.appBack)return false;return window.appBack()!==false}catch(e){return true}})()",
                new ValueCallback<String>() {
                    @Override
                    public void onReceiveValue(String value) {
                        if (isFinishing()) return;
                        if ("true".equals(value)) return;
                        finish();
                    }
                });
    }

    // 系统栏（状态栏 / 导航栏）交给系统：App 不强制着色、也不改图标明暗。
    // 保留方法名是为了不动各调用点（onCreate / 切阅读器 / 全屏切换等）。
    static void paintSystemBars(Window w) {
        // no-op：跟随系统
    }

    // setDecorFitsSystemWindows 在 API35 标记过时（新 edge-to-edge API 需 30+），minSdk23 仍需它
    @SuppressWarnings("deprecation")
    static void setDecorFits(Window w, boolean fit) {
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(fit);
        }
    }

    @Override
    protected void onDestroy() {
        if (taskActionReceiver != null) {
            try { unregisterReceiver(taskActionReceiver); } catch (Exception ignored) {}
            taskActionReceiver = null;
        }
        if (playlistIndexReceiver != null) {
            try { unregisterReceiver(playlistIndexReceiver); } catch (Exception ignored) {}
            playlistIndexReceiver = null;
        }
        io.shutdownNow();
        for (Runnable r : scanPool.shutdownNow()) if (r instanceof DirTask) ((DirTask) r).cancel();
        for (Runnable r : preloadScanPool.shutdownNow()) if (r instanceof DirTask) ((DirTask) r).cancel();
        thumbPool.shutdownNow();
        thumbTimer.shutdownNow();
        web.destroy();
        super.onDestroy();
    }

    private final class Bridge {

        // 网页端 applyTheme() 调用：主题色落盘，供视频 / MHT 阅读器外壳使用
        @JavascriptInterface
        public void setTheme(final String json) {
            try {
                UiTheme.apply(new org.json.JSONObject(json == null ? "{}" : json));
                UiTheme.save(MainActivity.this);
                if (taskBall != null) runOnUiThread(new Runnable() {
                    @Override public void run() { taskBall.refreshTheme(); }
                });
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void setBallAlpha(final float v) {
            UiTheme.ballAlpha = Math.max(0f, Math.min(1f, v));
            UiTheme.save(MainActivity.this);
            runOnUiThread(new Runnable() {
                @Override public void run() { if (taskBall != null) taskBall.refreshTheme(); }
            });
        }

        // JS 浏览页恢复前同步设置媒体读取所用的授权树；不重新扫描。
        // 注意：即使 uri 当前不可用也要把 treeUri / scanGen 一起换掉——JS 是「当前页面显示哪棵树」的权威，
        // 这里若提前返回，Java 会继续指向上一棵树，之后任何以 treeUri 为目标的扫描（手动刷新、预加载）
        // 都会把上一棵树的结果投到新页面上（表现为「进 B 显示 A 的内容」）。
        @JavascriptInterface
        public synchronized boolean activateTree(String uri) {
            if (uri == null || uri.length() == 0) {
                ++scanGen;
                treeUri = null;
                sizeCache.evictAll();
                return true;
            }
            boolean alive = uriAlive(uri);
            ++scanGen;
            treeUri = Uri.parse(uri);
            sizeCache.evictAll();
            if (alive) prefs.edit().putString("treeUri", uri).apply();
            return alive;
        }

        @JavascriptInterface
        public void pickDirectory() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startTreePicker();
                }
            });
        }

        @JavascriptInterface
        public String getRecords() {
            return prefs.getString(K_RECORDS, "[]");
        }

        // 主页拖拽排序后回写历史文件夹顺序（JSON 数组字符串）
        @JavascriptInterface
        public void setRecords(String json) {
            if (json == null) return;
            try {
                new JSONArray(json);
            } catch (Exception e) {
                return;
            }
            prefs.edit().putString(K_RECORDS, json).apply();
        }

        @JavascriptInterface
        public boolean hasSavedTree() {
            JSONArray a = recordsJson();
            if (a.length() == 0) {
                return false;
            }
            JSONObject r = a.optJSONObject(0);
            String s = r != null ? r.optString("uri") : null;
            if (s == null || s.length() == 0) {
                return false;
            }
            List<UriPermission> ps = getContentResolver().getPersistedUriPermissions();
            for (UriPermission p : ps) {
                if (s.equals(p.getUri().toString()) && p.isReadPermission()) {
                    return true;
                }
            }
            return false;
        }

        // 指定 uri 的持久读授权是否仍在，供主页标记失效历史
        @JavascriptInterface
        public boolean uriAlive(String uri) {
            if (uri == null || uri.length() == 0) {
                return false;
            }
            for (UriPermission p : getContentResolver().getPersistedUriPermissions()) {
                if (uri.equals(p.getUri().toString()) && p.isReadPermission()) {
                    return true;
                }
            }
            return false;
        }

        @JavascriptInterface
        public String rootName() {
            JSONArray a = recordsJson();
            JSONObject r = a.optJSONObject(0);
            return r != null ? r.optString("name", "上次的文件夹") : "上次的文件夹";
        }

        @JavascriptInterface
        public void loadSaved() {
            JSONArray a = recordsJson();
            JSONObject r = a.optJSONObject(0);
            String s = r != null ? r.optString("uri") : null;
            if (s == null || s.length() == 0) {
                js("window.__onTreeError&&window.__onTreeError('无已保存文件夹')");
                return;
            }
            treeUri = Uri.parse(s);
            scanTreeCachedFirst(treeUri);
        }

        // 手动刷新：重新扫描当前根目录
        @JavascriptInterface
        public void reloadTree() {
            reloadTreeFor("");
        }

        // 手动刷新（显式指定根）：JS 传当前浏览页的根 uri。
        // 只认 treeUri 的话，一旦 JS 与 Java 侧对「当前是哪棵树」有过一次错位，刷新就会扫到别的根。
        @JavascriptInterface
        public synchronized void reloadTreeFor(String uri) {
            sizeCache.evictAll();
            mhtProbeCache.evictAll();
            Uri t = (uri != null && uri.length() > 0) ? Uri.parse(uri) : treeUri;
            if (t == null) {
                js("window.__onTreeError&&window.__onTreeError('无文件夹')");
                return;
            }
            treeUri = t;
            scanTree(t);
        }

        // 用户在加载遮罩点放弃：作废在跑的扫描，目录任务快速收工，释放 io 与扫描线程
        @JavascriptInterface
        public void cancelScan() {
            scanGen++;
        }

        // 最近一条历史记录的根 uri，供 JS 判断当前树是否已加载而无需重新扫描
        @JavascriptInterface
        public String latestUri() {
            JSONArray a = recordsJson();
            return a.length() > 0 ? a.optJSONObject(0).optString("uri") : "";
        }

        // 「打开目录时自动重扫」：缓存秒开后是否后台重扫；手动刷新始终全量扫描，不受此影响
        @JavascriptInterface
        public void setRescanOnOpen(boolean on) {
            prefs.edit().putBoolean(K_RESCAN_ON_OPEN, on).apply();
        }

        // ===== 性能配置下发（网页端「软件配置 → 软件性能配置」） =====

        @JavascriptInterface
        public void setScanConcurrency(int n) {
            prefs.edit().putInt("scanConcurrency", n).apply();
            setPoolSize(scanPool, n);
        }

        @JavascriptInterface
        public void setThumbConcurrency(int n) {
            prefs.edit().putInt("thumbConcurrency", n).apply();
            setPoolSize(thumbPool, n);
        }

        // 目录缓存上限（MB）；0 = 不限制
        @JavascriptInterface
        public void setTreeCacheLimit(int mb) {
            prefs.edit().putInt("treeCacheMB", mb < 0 ? 0 : mb).apply();
        }

        // 历史文件夹记录上限；0 = 不限制
        @JavascriptInterface
        public void setRecordsLimit(int n) {
            prefs.edit().putInt("recordsLimit", n < 0 ? 0 : n).apply();
        }

        // 是否在扫描时探测无后缀文件（Chrome/Edge 另存的 mhtml）
        @JavascriptInterface
        public void setScanExtless(boolean on) {
            prefs.edit().putBoolean("scanExtless", on).apply();
        }

        // 手动探测：自动识别关闭时，点无后缀文件再试一次
        @JavascriptInterface
        public boolean probeMht(String id) {
            if (id == null || id.length() == 0) return false;
            Uri t = treeUri;
            if (t == null) return false;
            return MainActivity.this.probeMht(t, id, -1, -1);
        }

        // 视频封面抓帧超时（秒）
        @JavascriptInterface
        public void setThumbTimeout(int sec) {
            prefs.edit().putInt("thumbTimeoutSec", Math.max(1, Math.min(30, sec))).apply();
        }

        // 原生播放器缓冲档位：low / mid / high
        @JavascriptInterface
        public void setVideoBuffer(String level) {
            prefs.edit().putString("videoBuffer", level == null ? "mid" : level).apply();
        }

        // 浏览页数量上限（只影响新建拦截与浮球标题）
        @JavascriptInterface
        public void setTaskBallMax(final int n) {
            prefs.edit().putInt(TaskBall.PREF_MAX, n).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (taskBall != null) taskBall.refreshTasks();
                }
            });
        }

        // 多浏览页浮球开关：关闭即隐藏并销毁实例
        @JavascriptInterface
        public void setTaskBallOn(final boolean on) {
            prefs.edit().putBoolean(TaskBall.PREF_ON, on).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (on) {
                        if (taskBall == null) taskBall = newTaskBall();
                    } else if (taskBall != null) {
                        taskBall.detach();
                        taskBall = null;
                    }
                }
            });
        }

        // 设备信息：供网页端一次性生成性能配置默认档位
        @JavascriptInterface
        public String deviceProfile() {
            int cores = 4;
            long ramMb = 4096L, heapMb = 256L;
            try {
                cores = Runtime.getRuntime().availableProcessors();
            } catch (Exception ignored) {
            }
            try {
                android.app.ActivityManager am =
                        (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.totalMem > 0) ramMb = mi.totalMem / (1024L * 1024L);
            } catch (Exception ignored) {
            }
            try {
                heapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
            } catch (Exception ignored) {
            }
            try {
                JSONObject o = new JSONObject();
                o.put("cores", cores);
                o.put("ramMB", ramMb);
                o.put("heapMB", heapMb);
                return o.toString();
            } catch (Exception e) {
                return "{\"cores\":" + cores + ",\"ramMB\":" + ramMb + ",\"heapMB\":" + heapMb + "}";
            }
        }

        @JavascriptInterface
        public void loadRecord(String uri) {
            if (uri == null || uri.length() == 0) {
                return;
            }
            treeUri = Uri.parse(uri);
            scanTreeCachedFirst(treeUri);
        }

        // 跨根搜索预加载：缓存命中立即回传（快），全量重扫放后台单线程逐个跑（不卡 UI）
        // rescan=false 时只投递缓存，不做后台重扫（冷启动省资源）
        @JavascriptInterface
        public void preloadRecord(final String uri) {
            preloadRecord(uri, true);
        }
        @JavascriptInterface
        public void preloadRecord(final String uri, final boolean rescan) {
            if (uri == null || uri.length() == 0) {
                return;
            }
            final Uri tree = Uri.parse(uri);
            final int gen = scanGen;
            // 1) 缓存投递：io 单线程顺序读缓存并回传，所有树根的缓存数据很快到齐
            io.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        String cached = readTreeCache(tree);
                        if (cached != null && gen == scanGen) {
                            // cached=true：仅缓存，JS 端标记为非权威树，打开时按「自动重扫」再决定是否重新加载
                            deliverPreload(gen, "window.__onTreePreload&&window.__onTreePreload(" + cached + ",true)");
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            if (!rescan) {
                return;
            }
            // 2) 全量重扫：preloadScanPool 单线程排队，非当前树逐个刷新，不抢前台扫描资源
            preloadScanPool.execute(new Runnable() {
                @Override
                public void run() {
                    boolean failed = true;
                    try {
                        String json = scanTreeJson(tree, gen);
                        if (json != null && gen == scanGen) {
                            writeTreeCache(tree, json);
                            deliverPreload(gen, "window.__onTreePreload&&window.__onTreePreload(" + json + ",false)");
                            failed = false;
                        }
                    } catch (Exception ignored) {
                    }
                    // 首页「刷新全部」串行推进用：成功时 JS 在 __onTreePreload(cached=false) 里推进，
                    // 这里只负责失败 / 被取消的情况，避免链路卡住等看门狗。
                    if (failed) {
                        js("window.__onBulkTreeDone&&window.__onBulkTreeDone("
                                + JSONObject.quote(tree.toString()) + ",true)");
                    }
                }
            });
        }

        // 单棵树全量扫描并返回 JSON；被取消或根失效返回 null
        private String scanTreeJson(Uri tree, int gen) throws Exception {
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            String rootName = queryName(tree, rootId);
            if (gen != scanGen || rootName == null || rootName.length() == 0) {
                return null;
            }
            final JSONObject root = new JSONObject();
            root.put("name", rootName);
            root.put("path", "");
            root.put("id", rootId);
            root.put("uri", tree.toString());
            root.put("dirs", new JSONArray());
            root.put("files", new JSONArray());
            final java.util.concurrent.atomic.AtomicInteger count =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicLong lastUi =
                    new java.util.concurrent.atomic.AtomicLong(0L);
            final java.util.concurrent.atomic.AtomicReference<Exception> firstErr =
                    new java.util.concurrent.atomic.AtomicReference<Exception>(null);
            final java.util.concurrent.Phaser phaser = new java.util.concurrent.Phaser(1);
            phaser.register();
            scanPool.execute(new DirTask(tree, rootId, root, "", phaser, count, lastUi, firstErr, gen));
            phaser.arriveAndAwaitAdvance();
            if (gen != scanGen) {
                return null;
            }
            Exception err = firstErr.get();
            if (err != null) {
                throw err;
            }
            return root.toString()
                    .replace("\u2028", "\\u2028")
                    .replace("\u2029", "\\u2029");
        }

        // 预加载回传：不校验 tree.equals(treeUri)，非当前树也照常送达
        private void deliverPreload(final int gen, final String code) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (gen == scanGen && !isFinishing()) {
                        web.evaluateJavascript(code, null);
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean deleteRecord(String uri) {
            return removeRecord(uri);
        }

        // 兼容旧页面：新版本返回键只认 appBack() 的返回值，这里保留上报但不再参与判定
        @JavascriptInterface
        public void setBackable(boolean can) {
            backable = can;
        }

        // 清 WebView 磁盘缓存（包括虚拟主机图片的缓存响应）
        @JavascriptInterface
        public void clearCache() {
            sizeCache.evictAll();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    web.clearCache(true);
                }
            });
            // MHT 相关临时目录：原生归档 cache/mht、内置解码产物 cache/mht_work、导出的 cache/mht_export
            io.execute(new Runnable() {
                @Override
                public void run() {
                    String[] dirs = {"mht", "mht_work", "mht_export"};
                    for (String d : dirs) {
                        deleteTree(new java.io.File(getCacheDir(), d));
                    }
                    // 按归档记住的解码方式也属于阅读缓存，一并清掉（关掉"记住解码方式"时本就不会写入）
                    SharedPreferences.Editor ed = prefs.edit();
                    for (String k : prefs.getAll().keySet()) {
                        if (k.startsWith("mhtDecode:")) ed.remove(k);
                    }
                    ed.apply();
                }
            });
        }

        // 递归删除目录 / 文件
        private void deleteTree(java.io.File f) {
            if (f == null || !f.exists()) return;
            if (f.isDirectory()) {
                java.io.File[] fs = f.listFiles();
                if (fs != null) {
                    for (java.io.File c : fs) deleteTree(c);
                }
            }
            f.delete();
        }

        // 清目录树索引缓存（filesDir/treecache），与历史记录一一对应；索引在扫描优化启用后写入
        @JavascriptInterface
        public void clearTreeCache() {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    java.io.File dir = new java.io.File(getFilesDir(), "treecache");
                    if (dir.isDirectory()) {
                        java.io.File[] fs = dir.listFiles();
                        if (fs != null) {
                            for (java.io.File f : fs) {
                                f.delete();
                            }
                        }
                    }
                }
            });
        }

        // 清指定根目录的树索引缓存，供主页长按单文件夹清理使用
        @JavascriptInterface
        public void clearTreeCacheFor(final String uri) {
            if (uri == null || uri.length() == 0) return;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    java.io.File f = treeCacheFile(Uri.parse(uri));
                    if (f != null && f.isFile()) f.delete();
                }
            });
        }

        // 清阅读器个性设置（视频长按倍速、循环单次、浮球位置）；其余设置在 JS localStorage
        @JavascriptInterface
        public void clearReaderPrefs() {
            prefs.edit().remove("vpLoop").remove("vpMode").remove("vpHoldSpeed")
                    .remove(TaskBall.PREF_X).remove(TaskBall.PREF_Y).apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (taskBall != null) {
                        taskBall.resetPosition();
                    }
                }
            });
        }

        // 清视频 / MHT 的原生进度（按文件存的播放毫秒与滚动比例）
        @JavascriptInterface
        public void clearMediaPos() {
            SharedPreferences.Editor ed = prefs.edit();
            for (String k : prefs.getAll().keySet()) {
                if (k.startsWith("vpos:") || k.startsWith("mpos:")) ed.remove(k);
            }
            ed.apply();
        }

        // 异步抓视频首帧，立即返回；完成或超时后通过 window.__onThumb 回调，绝不阻塞 JS
        // tree 为文件所属授权树 uri，跨根缩略图时必须传入，否则回退当前活动树
        @JavascriptInterface
        public void requestVideoThumb(final String id, final String token, final String tree) {
            if (id == null || id.length() == 0) {
                js("window.__onThumb&&window.__onThumb(" + JSONObject.quote(token) + ",'')");
                return;
            }
            final Uri t = (tree != null && tree.length() > 0) ? Uri.parse(tree) : treeUri;
            if (t == null) {
                js("window.__onThumb&&window.__onThumb(" + JSONObject.quote(token) + ",'')");
                return;
            }
            final java.util.concurrent.atomic.AtomicBoolean done =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            thumbPool.execute(new Runnable() {
                @Override
                public void run() {
                    if (done.get()) return;
                    String out = "";
                    MediaMetadataRetriever r = new MediaMetadataRetriever();
                    try {
                        Uri doc = DocumentsContract.buildDocumentUriUsingTree(t, id);
                        r.setDataSource(MainActivity.this, doc);
                        Bitmap bmp = null;
                        if (Build.VERSION.SDK_INT >= 27) {
                            bmp = r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 960);
                            if (bmp == null) bmp = r.getScaledFrameAtTime(200000,
                                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 960);
                        } else {
                            bmp = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                            if (bmp == null) bmp = r.getFrameAtTime(200000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                        }
                        if (bmp == null) {
                            // 视频内嵌封面图（部分 MP4 带，无需解码视频帧）
                            byte[] embedded = r.getEmbeddedPicture();
                            if (embedded != null && embedded.length > 0) {
                                bmp = android.graphics.BitmapFactory.decodeByteArray(embedded, 0, embedded.length);
                            }
                        }
                        if (bmp != null) {
                            float scale = Math.min(1f, Math.min(480f / bmp.getWidth(), 960f / bmp.getHeight()));
                            int w = Math.max(1, Math.round(bmp.getWidth() * scale));
                            int h = Math.max(1, Math.round(bmp.getHeight() * scale));
                            Bitmap scaled = bmp;
                            if (w != bmp.getWidth() || h != bmp.getHeight()) {
                                scaled = Bitmap.createScaledBitmap(bmp, w, h, true);
                            }
                            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                            scaled.compress(Bitmap.CompressFormat.JPEG, 82, bos);
                            out = "data:image/jpeg;base64," + android.util.Base64.encodeToString(
                                    bos.toByteArray(), android.util.Base64.NO_WRAP);
                            if (scaled != bmp) {
                                scaled.recycle();
                            }
                            bmp.recycle();
                        }
                    } catch (Exception e) {
                        out = "";
                    } finally {
                        try {
                            r.release();
                        } catch (Exception ignored) {
                        }
                    }
                    if (done.compareAndSet(false, true)) {
                        final String result = out;
                        js("window.__onThumb&&window.__onThumb(" + JSONObject.quote(token) + ","
                                + JSONObject.quote(result) + ")");
                    }
                }
            });
            // 抓帧超时可调（性能配置），到时前端放弃；底层任务随后自然结束，不影响其他封面
            int timeoutSec = Math.max(1, Math.min(30, prefInt("thumbTimeoutSec", 4)));
            thumbTimer.schedule(new Runnable() {
                @Override
                public void run() {
                    if (done.compareAndSet(false, true)) {
                        js("window.__onThumb&&window.__onThumb(" + JSONObject.quote(token) + ",'')");
                    }
                }
            }, timeoutSec, TimeUnit.SECONDS);
        }

        // 拉起原生 ExoPlayer 播放页；ids/names 为同文件夹视频列表，index 为当前项。
        // 多开浮球的位置与任务快照由 TaskBall 直接读 prefs，无需 intent 传递
        // tree 为文件所属授权树 uri，跨根播放时必须传入，否则回退当前活动树
        @JavascriptInterface
        public void playVideo(String id, String name, float speed, float hold,
                              String[] ids, String[] names, int index, String tree,
                              String[] trees, String settingsJson, int coverMode) {
            if (id == null || id.length() == 0) {
                return;
            }
            Uri t = (tree != null && tree.length() > 0) ? Uri.parse(tree) : treeUri;
            if (t == null) {
                return;
            }
            Intent in = new Intent(MainActivity.this, VideoActivity.class);
            in.putExtra(VideoActivity.EX_TREE, t.toString());
            in.putExtra(VideoActivity.EX_ID, id);
            in.putExtra(VideoActivity.EX_NAME, name == null ? "" : name);
            in.putExtra(VideoActivity.EX_SPEED, speed);
            in.putExtra(VideoActivity.EX_HOLD, hold);
            if (settingsJson != null && settingsJson.length() > 0) {
                in.putExtra(VideoActivity.EX_SETTINGS, settingsJson);
            }
            if (coverMode == 1) {
                in.putExtra(VideoActivity.EX_COVER, true);
            }
            if (ids != null && ids.length > 1) {
                java.util.ArrayList<String> idList = new java.util.ArrayList<>(java.util.Arrays.asList(ids));
                java.util.ArrayList<String> nameList = names != null
                        ? new java.util.ArrayList<>(java.util.Arrays.asList(names))
                        : new java.util.ArrayList<String>();
                in.putStringArrayListExtra(VideoActivity.EX_LIST, idList);
                in.putStringArrayListExtra(VideoActivity.EX_LIST + "n", nameList);
                // 播单可能来自收藏/直达分组，逐项带上所属根，跨根也能切
                if (trees != null && trees.length > 0) {
                    in.putStringArrayListExtra(VideoActivity.EX_LIST + "t",
                            new java.util.ArrayList<>(java.util.Arrays.asList(trees)));
                }
                in.putExtra(VideoActivity.EX_INDEX, index);
            }
            startActivityForResult(in, REQ_VIDEO);
        }

        // 拉起 MHT/MHTML 网页归档浏览页
        // tree 为文件所属授权树 uri，跨根打开时必须传入，否则回退当前活动树
        @JavascriptInterface
        public void openMht(String id, String name, String tree, String settingsJson) {
            openMhtList(id, name, tree, settingsJson, null, 0);
        }

        // 带同目录归档列表的打开方式：listJson = [{id,name}]，index 为当前项下标（用于播单切换）
        @JavascriptInterface
        public void openMhtList(String id, String name, String tree, String settingsJson,
                                String listJson, int index) {
            if (id == null || id.length() == 0) {
                return;
            }
            Uri t = (tree != null && tree.length() > 0) ? Uri.parse(tree) : treeUri;
            if (t == null) {
                return;
            }
            Intent in = new Intent(MainActivity.this, MhtActivity.class);
            in.putExtra(MhtActivity.EX_TREE, t.toString());
            in.putExtra(MhtActivity.EX_ID, id);
            in.putExtra(MhtActivity.EX_NAME, name == null ? "" : name);
            in.putExtra(MhtActivity.EX_SETTINGS, settingsJson);
            if (listJson != null && listJson.length() > 0) {
                in.putExtra(MhtActivity.EX_LIST, listJson);
                in.putExtra(MhtActivity.EX_INDEX, index);
            }
            startActivityForResult(in, REQ_MHT);
        }

        // 收藏导出：拉起 SAF 创建文档，写入 JSON
        @JavascriptInterface
        public void exportFavs(final String json) {
            if (json == null) return;
            pendingFavExportJson = json;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType("application/json");
                    in.putExtra(Intent.EXTRA_TITLE, "favs-" + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date()) + ".json");
                    try {
                        startActivityForResult(in, REQ_FAV_EXPORT);
                    } catch (Exception e) {
                        pendingFavExportJson = null;
                        js("window.__onJsonExportDone&&window.__onJsonExportDone(false)");
                    }
                }
            });
        }

        // 收藏导入：拉起 SAF 选择 JSON，读取后回传 JS
        @JavascriptInterface
        public void importFavs() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType("application/json");
                    try {
                        startActivityForResult(in, REQ_FAV_IMPORT);
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        // 标签导出：拉起 SAF 创建文档（默认名 tags-日期.json），写入 JSON
        @JavascriptInterface
        public void saveJson(final String fileName, final String json) {
            if (json == null) return;
            pendingTagExportJson = json;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType("application/json");
                    String name = (fileName == null || fileName.length() == 0)
                            ? ("tags-" + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date()) + ".json")
                            : fileName;
                    in.putExtra(Intent.EXTRA_TITLE, name);
                    try {
                        startActivityForResult(in, REQ_TAG_EXPORT);
                    } catch (Exception e) {
                        pendingTagExportJson = null;
                        js("window.__onJsonExportDone&&window.__onJsonExportDone(false)");
                    }
                }
            });
        }

        // 标签导入：拉起 SAF 选择 JSON，读取后回传 JS
        @JavascriptInterface
        public void pickJson() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType("application/json");
                    try {
                        startActivityForResult(in, REQ_TAG_IMPORT);
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        // ===== 通用二进制导出（备份 zip）=====
        @JavascriptInterface
        public void saveBytes(final String fileName, final String b64, final String mime) {
            if (b64 == null) return;
            pendingBytesB64 = b64;
            pendingBytesMime = mime;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType(mime == null || mime.length() == 0 ? "application/octet-stream" : mime);
                    String name = (fileName == null || fileName.length() == 0) ? "backup.zip" : fileName;
                    in.putExtra(Intent.EXTRA_TITLE, name);
                    try {
                        startActivityForResult(in, REQ_BYTES_EXPORT);
                    } catch (Exception e) {
                        pendingBytesB64 = null;
                        js("window.__onExportDone&&window.__onExportDone(false)");
                    }
                }
            });
        }

        @JavascriptInterface
        public void pickZip() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType("application/zip");
                    in.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                            "application/zip", "application/x-zip-compressed", "application/octet-stream"});
                    try {
                        startActivityForResult(in, REQ_ZIP_IMPORT);
                    } catch (Exception ignored) {
                        js("window.__onZipPickCancel&&window.__onZipPickCancel()");
                    }
                }
            });
        }

        // 背景图选图：不走 <input type=file>，直接拉起系统图片选择，结果由 onActivityResult
        // 读成 base64 后回调 window.__onWallImagePicked（信号确定，不依赖 WebView 的 change）。
        @JavascriptInterface
        public void pickWallImage() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent in = new Intent(Intent.ACTION_GET_CONTENT);
                    in.addCategory(Intent.CATEGORY_OPENABLE);
                    in.setType("image/*");
                    try {
                        startActivityForResult(Intent.createChooser(in, "选择背景图"), REQ_WALL_IMAGE);
                    } catch (Exception e) {
                        js("window.__onWallImagePicked&&window.__onWallImagePicked('')");
                    }
                }
            });
        }

        // ===== App 数据 JSON 文件：files/appdata/<key>.json（属于 App 数据，不是缓存）=====
        @JavascriptInterface
        public String readData(String key) {
            java.io.FileInputStream fis = null;
            try {
                java.io.File f = dataFile(key);
                if (f == null || !f.isFile()) return null;
                int len = (int) f.length();
                byte[] b = new byte[len];
                fis = new java.io.FileInputStream(f);
                int off = 0, r;
                while (off < len && (r = fis.read(b, off, len - off)) > 0) off += r;
                return off == len ? new String(b, 0, off, "UTF-8") : null;
            } catch (Exception e) {
                return null;
            } finally {
                if (fis != null) try {
                    fis.close();
                } catch (Exception ignored) {
                }
            }
        }

        @JavascriptInterface
        public void writeData(final String key, final String json) {
            if (json == null) return;
            final java.io.File f = dataFile(key);
            if (f == null) return;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        java.io.File tmp = new java.io.File(f.getParentFile(), f.getName() + ".tmp");
                        java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp);
                        try {
                            fos.write(json.getBytes("UTF-8"));
                            fos.getFD().sync();
                        } finally {
                            fos.close();
                        }
                        if (!tmp.renameTo(f)) tmp.delete();
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        // ===== 历史文件夹 + 目录树缓存（不含 SAF 授权，导入后需重新授权）=====
        @JavascriptInterface
        public String dumpRecordsAndTrees() {
            try {
                JSONObject out = new JSONObject();
                JSONArray arr = new JSONArray(prefs.getString(K_RECORDS, "[]"));
                out.put("records", arr);
                JSONObject trees = new JSONObject();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.optJSONObject(i);
                    String uri = r == null ? "" : r.optString("uri", "");
                    if (uri.length() == 0) continue;
                    String c = readTreeCache(Uri.parse(uri));
                    if (c != null) trees.put(uri, c);
                }
                out.put("trees", trees);
                return out.toString();
            } catch (Exception e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public boolean restoreRecordsAndTrees(String json) {
            try {
                JSONObject o = new JSONObject(json);
                JSONArray recs = o.optJSONArray("records");
                if (recs != null) prefs.edit().putString(K_RECORDS, recs.toString()).apply();
                JSONObject trees = o.optJSONObject("trees");
                if (trees != null) {
                    java.util.Iterator<String> it = trees.keys();
                    while (it.hasNext()) {
                        String uri = it.next();
                        String c = trees.optString(uri, "");
                        if (uri.length() > 0 && c.length() > 0) {
                            try {
                                writeTreeCache(Uri.parse(uri), c);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
                return recs != null;
            } catch (Exception e) {
                return false;
            }
        }

        // 数据文件：files/appdata/<安全化 key>.json，目录不存在就建
        private java.io.File dataFile(String key) {
            String safe = key == null ? "" : key.replaceAll("[^A-Za-z0-9_.-]", "_");
            if (safe.length() == 0) return null;
            java.io.File dir = new java.io.File(getFilesDir(), "appdata");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) return null;
            return new java.io.File(dir, safe + ".json");
        }

        // JS 任务列表变化时同步快照给原生浮球（含当前任务 id）
        @JavascriptInterface
        public void syncTaskBall(final String json, final int currentId) {
            prefs.edit()
                    .putString(TaskBall.PREF_JSON, json == null ? "[]" : json)
                    .putInt(TaskBall.PREF_CUR, currentId)
                    .apply();
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (taskBall != null) taskBall.refreshTasks();
                }
            });
        }

        // 选封面模式：临时隐藏浮球（不改「多浏览页浮球」开关，退出模式再显示）
        @JavascriptInterface
        public void setTaskBallHidden(final boolean hidden) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (taskBall != null) taskBall.setHidden(hidden);
                }
            });
        }

        // ---- 应用锁（设置页用；密码只存原生 prefs 的哈希）----
        @JavascriptInterface
        public String getAppLockState() {
            JSONObject o = new JSONObject();
            try {
                o.put("on", AppLock.enabled(prefs));
                o.put("hasPwd", AppLock.hasPassword(prefs));
                o.put("policy", AppLock.policy(prefs));
                o.put("fails", AppLock.fails(prefs));
            } catch (Exception ignored) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public boolean checkAppLockPwd(String pwd) {
            return AppLock.check(prefs, pwd);
        }

        @JavascriptInterface
        public boolean setAppLockPwd(String pwd) {
            boolean ok = AppLock.setPassword(prefs, pwd);
            if (ok && appLock != null) appLock.applyRecentsFlag();
            return ok;
        }

        @JavascriptInterface
        public void setAppLockOn(boolean on) {
            AppLock.setEnabled(prefs, on);
            if (!on) AppLock.clearPassword(prefs);
            else AppLock.markSessionUnlocked();
            if (appLock != null) appLock.applyRecentsFlag();
        }

        @JavascriptInterface
        public void setAppLockPolicy(String pol) {
            AppLock.setPolicy(prefs, pol);
        }

        // 沉浸阅读态浮球变暗；浏览态恒亮
        @JavascriptInterface
        public void setTaskBallDim(final boolean dim) {            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (taskBall != null) taskBall.setDim(dim);
                }
            });
        }

        @JavascriptInterface
        public String vurl(String id, String name) {
            try {
                return "https://" + HOST + "/i?d=" + URLEncoder.encode(id, "UTF-8")
                        + "&n=" + URLEncoder.encode(name == null ? "" : name, "UTF-8");
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void setVolumeKeys(final boolean on) {
            volumeKeys = on;
        }

        @JavascriptInterface
        public void setViewer(final boolean on) {
            viewerOn = on;
            // 离开阅读器时兜底清掉屏幕常亮，防止标志残留
            if (!on) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    }
                });
            }
        }

        // 图片阅读器屏幕常亮开关
        @JavascriptInterface
        public void setKeepScreen(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Window w = getWindow();
                    if (on) {
                        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    } else {
                        w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    }
                }
            });
        }

        // 阅读器内横屏锁定：1 锁横屏，0 恢复跟随系统
        @JavascriptInterface
        public void setOrient(final int o) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    setRequestedOrientation(o == 1
                            ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                            : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
                }
            });
        }
    }
}
