package com.lctechgroup.imgbrowser;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// 极简 MIME / multipart 解析，只覆盖 MHT(MHTML) 用得到的子集：
// 头部、boundary 分段、base64 / quoted-printable、charset、Content-Location / Content-ID。
// 思路：整段按 ISO-8859-1 解成字符串（一字节对一字符，可无损回写），再做分段与头部处理。
final class MhtDoc {

    static final Charset LATIN1 = Charset.forName("ISO-8859-1");

    static final class Part {
        String mime = "application/octet-stream";
        String charset = null;
        String location = null;   // Content-Location 原值
        String fileName = null;   // Content-Disposition 的 filename
        String cid = null;        // Content-ID 原值
        byte[] data = new byte[0];
        boolean root = false;

        String text() {
            String cs = charset;
            // 头部没写 charset 时按 HTML 里的 <meta> 嗅探；中文站点常见「声明缺失/写错」，
            // 一律按 UTF-8 解会整篇乱码（Chromium 原生渲染会自己嗅探，所以 App 原生看着正常）
            if (cs == null || cs.length() == 0) {
                String head = new String(data, 0, Math.min(data.length, 2048), LATIN1).toLowerCase(Locale.ROOT);
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("charset\\s*=\\s*[\"']?([a-z0-9_\\-]+)").matcher(head);
                if (m.find()) cs = m.group(1);
            }
            if (cs != null && isSingleByte(cs) && looksUtf8(data)) cs = "UTF-8";
            Charset c = Charset.forName("UTF-8");
            if (cs != null && cs.length() > 0) {
                try {
                    c = Charset.forName(cs);
                } catch (Exception ignored) {
                }
            }
            return new String(data, c);
        }

        private static boolean isSingleByte(String cs) {
            String s = cs.toLowerCase(Locale.ROOT);
            return s.equals("iso-8859-1") || s.equals("latin1") || s.equals("windows-1252")
                    || s.equals("us-ascii") || s.equals("ascii");
        }

        // 粗验 UTF-8 合法性：声明成单字节编码但实际是 UTF-8 时据此纠正
        private static boolean looksUtf8(byte[] b) {
            int i = 0, n = Math.min(b.length, 8192);
            while (i < n) {
                int c = b[i] & 0xFF;
                if (c < 0x80) {
                    i++;
                    continue;
                }
                int need;
                if ((c & 0xE0) == 0xC0) need = 1;
                else if ((c & 0xF0) == 0xE0) need = 2;
                else if ((c & 0xF8) == 0xF0) need = 3;
                else return false;
                if (i + need >= n) return true;
                for (int k = 1; k <= need; k++) {
                    if ((b[i + k] & 0xC0) != 0x80) return false;
                }
                i += need + 1;
            }
            return true;
        }

        boolean isImage() {
            return mime.startsWith("image/");
        }
    }

    final List<Part> parts = new ArrayList<>();
    Part root;
    private final Map<String, Part> byCid = new HashMap<>();
    private final Map<String, Part> byLoc = new HashMap<>();

    static MhtDoc parse(byte[] raw) throws Exception {
        if (raw == null || raw.length == 0) throw new Exception("空文件");
        int hs = indexOf(raw, new byte[]{13, 10, 13, 10}, 0);
        int sep = 4;
        if (hs < 0) {
            hs = indexOf(raw, new byte[]{10, 10}, 0);
            sep = 2;
        }
        if (hs < 0) throw new Exception("不是标准 MHT：缺少头部");
        Map<String, String> hh = headers(new String(raw, 0, hs, LATIN1));
        String boundary = param(hh.get("content-type"), "boundary");
        if (boundary == null || boundary.length() == 0) throw new Exception("不是标准 MHT：缺少 boundary");

        String body = new String(raw, hs + sep, raw.length - hs - sep, LATIN1);
        String delim = "--" + boundary;
        int pos = findBoundary(body, delim, 0);
        if (pos < 0) throw new Exception("不是标准 MHT：找不到分段");

        MhtDoc doc = new MhtDoc();
        while (pos >= 0) {
            int p = pos + delim.length();
            // 结束分隔是 "--boundary--"
            if (body.startsWith("--", p)) break;
            while (p < body.length() && (body.charAt(p) == ' ' || body.charAt(p) == '\t')) p++;
            while (p < body.length() && (body.charAt(p) == '\r' || body.charAt(p) == '\n')) p++;
            int next = findBoundary(body, delim, p);
            int end = next < 0 ? body.length() : next;
            if (p > end) break;
            // 分隔行前面的那一个 CRLF 属于 MIME 封装，不属于分段原始内容。
            int segEnd = end;
            if (segEnd > p && body.charAt(segEnd - 1) == '\n') {
                segEnd--;
                if (segEnd > p && body.charAt(segEnd - 1) == '\r') segEnd--;
            } else if (segEnd > p && body.charAt(segEnd - 1) == '\r') {
                segEnd--;
            }
            String seg = body.substring(p, segEnd);
            pos = next;
            if (seg.trim().length() == 0) continue;

            int b1 = seg.indexOf("\r\n\r\n");
            int b2 = seg.indexOf("\n\n");
            int bh;
            int bl;
            if (b1 >= 0 && (b2 < 0 || b1 <= b2)) {
                bh = b1;
                bl = 4;
            } else if (b2 >= 0) {
                bh = b2;
                bl = 2;
            } else {
                continue;
            }
            Map<String, String> ph = headers(seg.substring(0, bh));
            String cte = ph.get("content-transfer-encoding");
            String bodyStr = seg.substring(bh + bl);

            Part part = new Part();
            String ct = ph.get("content-type");
            if (ct != null) {
                String m = ct.split(";")[0].trim();
                if (m.length() > 0) part.mime = m.toLowerCase(Locale.ROOT);
                part.charset = param(ct, "charset");
            }
            part.location = ph.get("content-location");
            part.cid = ph.get("content-id");
            part.fileName = param(ph.get("content-disposition"), "filename");
            if (part.fileName == null) part.fileName = param(ph.get("content-disposition"), "name");
            part.data = decodeBody(bodyStr, cte);
            doc.parts.add(part);
        }
        if (doc.parts.isEmpty()) throw new Exception("不是标准 MHT：没有分段");

        String snap = hh.get("snapshot-content-location");
        if (snap != null && snap.trim().length() > 0) {
            String s = normLoc(snap);
            for (Part p : doc.parts) {
                if (p.mime.startsWith("text/html") && normLoc(p.location).equals(s)) {
                    p.root = true;
                    doc.root = p;
                    break;
                }
            }
        }
        // 没有 Snapshot 头（非 Chromium 生成）时取最大的 text/html：
        // 多段 HTML 里广告 / 统计 iframe 通常很小，取第一个会打开错误的那一篇
        if (doc.root == null) {
            for (Part p : doc.parts) {
                if (!p.mime.startsWith("text/html")) continue;
                if (doc.root == null || p.data.length > doc.root.data.length) doc.root = p;
            }
            if (doc.root != null) doc.root.root = true;
        }
        if (doc.root == null) {
            for (Part p : doc.parts) {
                if (p.mime.startsWith("text/html")) {
                    p.root = true;
                    doc.root = p;
                    break;
                }
            }
        }
        if (doc.root == null) {
            doc.root = doc.parts.get(0);
            doc.root.root = true;
        }

        for (Part p : doc.parts) {
            if (p.root) continue;
            if (p.cid != null && p.cid.length() > 0) doc.byCid.put(normCid(p.cid), p);
            if (p.location != null && p.location.length() > 0) {
                doc.indexLoc(p.location, p);
                String path = pathOf(p.location);
                if (path != null && path.length() > 0) {
                    doc.indexLoc(path, p);
                    doc.indexLoc(baseName(path), p);
                }
                doc.indexLoc(baseName(p.location), p);
            }
        }
        return doc;
    }

    // 比较 Content-Location 与 Snapshot-Content-Location 时忽略大小写 / 锚点 / 查询串 / 末尾斜杠
    static String normLoc(String u) {
        if (u == null) return "";
        String s = u.trim().toLowerCase(Locale.ROOT);
        int h = s.indexOf('#');
        if (h >= 0) s = s.substring(0, h);
        int q = s.indexOf('?');
        if (q >= 0) s = s.substring(0, q);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    // 同名文件只允许无歧义索引；一旦发生碰撞就禁用该别名，完整地址仍可精确命中。
    private void indexLoc(String key, Part p) {
        if (key == null || key.length() == 0) return;
        if (!byLoc.containsKey(key)) {
            byLoc.put(key, p);
        } else if (byLoc.get(key) != p) {
            byLoc.put(key, null);
        }
    }

    // 把一个引用解析到具体分段：cid: 优先；相对地址按正文或 CSS 自己的 Content-Location 解析。
    Part resolve(String ref) {
        return resolve(ref, root == null ? null : root.location);
    }

    Part resolve(String ref, String base) {
        if (ref == null) return null;
        String r = ref.trim();
        if (r.length() == 0 || r.startsWith("#") || r.startsWith("data:") || r.startsWith("blob:")) return null;
        if (r.toLowerCase(Locale.ROOT).startsWith("cid:")) return byCid.get(normCid(r));
        String clean = r;
        Part p = byLoc.get(clean);
        if (p != null) return p;
        if (base != null && base.length() > 0) {
            try {
                String abs = new java.net.URI(base).resolve(clean).normalize().toString();
                p = byLoc.get(abs);
                if (p != null) return p;
                String path = pathOf(abs);
                if (path != null) {
                    p = byLoc.get(path);
                    if (p != null) return p;
                }
            } catch (Exception ignored) {
            }
        }
        while (clean.startsWith("./")) clean = clean.substring(2);
        p = byLoc.get(clean);
        if (p != null) return p;
        p = byLoc.get(baseName(clean));
        if (p != null) return p;
        int q = clean.indexOf('?');
        if (q > 0) return resolve(clean.substring(0, q), base);
        int h = clean.indexOf('#');
        if (h > 0) return resolve(clean.substring(0, h), base);
        return null;
    }

    private static String normCid(String s) {
        String v = s.trim();
        if (v.toLowerCase(Locale.ROOT).startsWith("cid:")) v = v.substring(4);
        if (v.startsWith("<") && v.endsWith(">")) v = v.substring(1, v.length() - 1);
        return v.trim().toLowerCase(Locale.ROOT);
    }

    private static String pathOf(String url) {
        int i = url.indexOf("://");
        if (i < 0) return null;
        int j = url.indexOf('/', i + 3);
        if (j < 0) return null;
        String p = url.substring(j);
        int cut = p.indexOf('?');
        if (cut >= 0) p = p.substring(0, cut);
        cut = p.indexOf('#');
        if (cut >= 0) p = p.substring(0, cut);
        return p;
    }

    static String baseName(String s) {
        String v = s;
        int cut = v.indexOf('?');
        if (cut >= 0) v = v.substring(0, cut);
        cut = v.indexOf('#');
        if (cut >= 0) v = v.substring(0, cut);
        int i = v.lastIndexOf('/');
        return i >= 0 ? v.substring(i + 1) : v;
    }

    private static Map<String, String> headers(String block) {
        Map<String, String> out = new HashMap<>();
        String[] lines = block.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        String last = null;
        for (String line : lines) {
            if (line.length() == 0) continue;
            if ((line.charAt(0) == ' ' || line.charAt(0) == '\t') && last != null) {
                out.put(last, out.get(last) + " " + line.trim());
                continue;
            }
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String name = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
            String val = line.substring(c + 1).trim();
            out.put(name, val);
            last = name;
        }
        return out;
    }

    // 取形如 key="value" / key=value / key*=... 的参数
    static String param(String header, String key) {
        if (header == null) return null;
        String[] ps = header.split(";");
        for (String p : ps) {
            String s = p.trim();
            int e = s.indexOf('=');
            if (e <= 0) continue;
            String k = s.substring(0, e).trim().toLowerCase(Locale.ROOT);
            if (!k.equals(key.toLowerCase(Locale.ROOT))) continue;
            String v = s.substring(e + 1).trim();
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) v = v.substring(1, v.length() - 1);
            return v;
        }
        return null;
    }

    private static byte[] decodeBody(String s, String cte) {
        String e = cte == null ? "" : cte.trim().toLowerCase(Locale.ROOT);
        if (e.startsWith("base64")) {
            StringBuilder sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c > 32 && c != 127) sb.append(c);
            }
            try {
                return android.util.Base64.decode(sb.toString(), android.util.Base64.DEFAULT);
            } catch (Exception ex) {
                return s.getBytes(LATIN1);
            }
        }
        if (e.startsWith("quoted-printable")) return qpDecode(s);
        return s.getBytes(LATIN1);
    }

    private static byte[] qpDecode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '=') {
                // 软换行
                if (i + 1 < s.length() && s.charAt(i + 1) == '\r' && i + 2 < s.length() && s.charAt(i + 2) == '\n') {
                    i += 3;
                    continue;
                }
                if (i + 1 < s.length() && s.charAt(i + 1) == '\n') {
                    i += 2;
                    continue;
                }
                if (i + 2 < s.length()) {
                    int hi = hex(s.charAt(i + 1));
                    int lo = hex(s.charAt(i + 2));
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi << 4) | lo);
                        i += 3;
                        continue;
                    }
                }
                out.write('=');
                i++;
                continue;
            }
            out.write(c & 0xFF);
            i++;
        }
        return out.toByteArray();
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    // MIME boundary 必须独占一行；正文里出现的同名字符串不能当分隔符。
    private static int findBoundary(String body, String delim, int from) {
        int p = body.indexOf(delim, Math.max(0, from));
        while (p >= 0) {
            boolean lineStart = p == 0 || body.charAt(p - 1) == '\n' || body.charAt(p - 1) == '\r';
            int tail = p + delim.length();
            if (tail + 1 < body.length() && body.charAt(tail) == '-' && body.charAt(tail + 1) == '-') tail += 2;
            while (tail < body.length() && (body.charAt(tail) == ' ' || body.charAt(tail) == '\t')) tail++;
            boolean lineEnd = tail >= body.length() || body.charAt(tail) == '\r' || body.charAt(tail) == '\n';
            if (lineStart && lineEnd) return p;
            p = body.indexOf(delim, p + delim.length());
        }
        return -1;
    }

    private static int indexOf(byte[] data, byte[] target, int from) {
        outer:
        for (int i = Math.max(0, from); i <= data.length - target.length; i++) {
            for (int j = 0; j < target.length; j++) {
                if (data[i + j] != target[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
