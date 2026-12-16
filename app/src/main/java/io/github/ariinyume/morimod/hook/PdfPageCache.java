package io.github.ariinyume.morimod.hook;

import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.ProxyInfo;
import java.net.InetSocketAddress;
import java.net.Proxy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.ariinyume.morimod.config.MoriConfig;
import io.github.ariinyume.morimod.config.Protocol;
import io.github.ariinyume.morimod.config.RemoteConfig;
import io.github.ariinyume.morimod.util.AppEnv;
import io.github.ariinyume.morimod.util.BuildInfo;
import io.github.ariinyume.morimod.util.XposedCompat;
import io.github.libxposed.api.XposedInterface;

/**
 * PDF 页图离线缓存（v0.2.12 实验性原型）。
 *
 * <h3>原理（宿主 2.26.1 静态 + 真机反编译实证）</h3>
 * <ul>
 *   <li>PDF 每页是 CDN 上的 {@code optimized/<pageHash>.jpg}（907×1280 置乱页图）；
 *       宿主 {@code getAudioFilePath(workno,name)} 先查 {@code isDownloaded(name)}，
 *       为真就走 {@code getLocalPath(name)} = {@code files/dlsitesound/<name>}，
 *       否则才申请签名 URL。</li>
 *   <li>于是插件把页图原样存进宿主自己的 {@code files/dlsitesound/}，重启后宿主就把
 *       这些页图当成「已下载」直接读本地。</li>
 * </ul>
 *
 * <h3>做法</h3>
 * <ol>
 *   <li>钩 {@code NetworkingModule.sendRequest}（RN 的 fetch 出口）观察 URL：
 *       看到 {@code ziptree.json}（带 CloudFront 签名）或 {@code download_token?workno=}
 *       （带 Authorization 头）就拿到 workno + 取数凭据。</li>
 *   <li>后台线程自行拉 ziptree → 解析 {@code playfile[*].pdf.page[*].optimized.name} →
 *       逐页 GET（原样字节）写入 {@code files/dlsitesound/<name>} 并在清单留名。</li>
 *   <li>钩 {@code java.io.File.delete()}：宿主 {@code checkDownloadIntegrity} 会把
 *       不在 Realm 离线 DB 里的文件的删掉（v0.2.12 实证：expo FileSystemFile.delete
 *       最终走 {@code File.delete()}）；命中我们清单的页图直接拒绝删除。</li>
 * </ol>
 * <p>⚠️ 限制：宿主 {@code isDownloaded} 的 Set 每进程只建一次（无清单失效）。
 * 首次运行当次会话不生效，<b>下次冷启动</b>才离线可读。所有钩子仅在开关打开时动作，
 * 关闭后逻辑首行短路、不注册新钩子。
 */
public final class PdfPageCache {

    private static final String TAG = "[MoriMod:PdfCache] ";

    /** 页图名（ziptree 里的 optimized.name）：32 位十六进制 md5 + .jpg，绝不含路径分隔符。 */
    private static final Pattern PAGE_NAME = Pattern.compile("^[0-9a-fA-F]{32}\\.jpg$");
    private static final Pattern WORKNO_IN_PATH = Pattern.compile("/(RJ\\d{6,12})/ziptree\\.json");
    private static final Pattern WORKNO_IN_QUERY = Pattern.compile("workno=(RJ\\d{6,12})");

    private static volatile boolean sOn;
    /** 「已联网」假状态开关：只控制 NetInfo 伪造，独立于页图缓存总开关。 */
    private static volatile boolean sSpoof;
    private static volatile ClassLoader sCl;
    private static volatile boolean sNetTried;
    private static volatile boolean sNetHooked;
    private static volatile boolean sFileTried;
    private static volatile boolean sFileHooked;
    private static volatile boolean sNetInfoTried;
    private static volatile boolean sNetInfoHooked;
    private static final AtomicInteger sNetInfoLogs = new AtomicInteger();

    /** 我们写过的页图文件名（内存 + 落盘清单，用于 File.delete 保护）。 */
    private static final Set<String> sTracked = ConcurrentHashMap.newKeySet();
    private static volatile boolean sManifestLoaded;
    /** 自己删除（清缓存）时放行 File.delete 保护钩子。 */
    private static final ThreadLocal<Boolean> ALLOW_DELETE =
            ThreadLocal.withInitial(() -> Boolean.FALSE);
    /** 已处理的清除指令序号（避免旧配置里的历史指令在冷启动时重放）。 */
    private static volatile long sLastClearSeq;

    /** workno → 最近一次处理时间（避免 ziptree / download_token 两路重复触发）。 */
    private static final Map<String, Long> sHandled = new ConcurrentHashMap<>();

    private static final AtomicInteger sPageReqLogs = new AtomicInteger();
    private static final AtomicInteger sProtectLogs = new AtomicInteger();
    private static final AtomicInteger sNotTrackedLogs = new AtomicInteger();

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "MoriPdfCache");
        t.setDaemon(true);
        return t;
    });

    private PdfPageCache() {
    }

    public static void install(ClassLoader cl) {
        sCl = cl;
        try {
            RemoteConfig.addListener(PdfPageCache::onConfig);
        } catch (Throwable t) {
            XposedCompat.log(TAG + "addListener failed: " + t);
        }
        onConfig();
    }

    private static void onConfig() {
        MoriConfig cfg = RemoteConfig.get();
        boolean want = cfg != null && cfg.pdfCache;
        boolean wantSpoof = cfg != null && cfg.pdfNetSpoof;
        if (want) {
            ensureHooks();
            if (!sOn) {
                sOn = true;
                XposedCompat.log(TAG + "on（实验性）：PDF 页图离线缓存");
            }
        } else if (sOn) {
            sOn = false;
            XposedCompat.log(TAG + "off");
        }
        // 「已联网」假状态可单独开（它只钩 NetInfo，不依赖页图缓存总开关）
        if (wantSpoof) ensureHooks();
        if (sSpoof != wantSpoof) {
            sSpoof = wantSpoof;
            XposedCompat.log(TAG + "netSpoof=" + (wantSpoof ? "on" : "off"));
        }
        handleClearRequest(cfg);
    }

    /** 设置页通过配置字段 pdfClearKey / pdfClearSeq 下发「清除单本 PDF」指令。 */
    private static void handleClearRequest(MoriConfig cfg) {
        if (cfg == null) return;
        long seq = cfg.pdfClearSeq;
        if (seq <= 0) return;
        Context ctx = AppEnv.app();
        if (ctx == null) return;
        long last = sLastClearSeq;
        if (last <= 0) {
            last = readLastClearSeq(ctx);
            sLastClearSeq = last;
        }
        if (seq <= last) return;
        sLastClearSeq = seq;
        writeLastClearSeq(ctx, seq);
        final String key = cfg.pdfClearKey == null ? "" : cfg.pdfClearKey;
        if (key.isEmpty()) return;
        XposedCompat.log(TAG + "clear requested key=" + key + " seq=" + seq);
        submit(() -> clearEntry(key));
    }

    private static File lastSeqFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), "morimod_pdfcache"), "last_clear_seq.txt");
    }

    private static long readLastClearSeq(Context ctx) {
        try {
            File f = lastSeqFile(ctx);
            if (!f.exists()) return 0L;
            byte[] b = new byte[(int) Math.min(f.length(), 64)];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int n = in.read(b);
                if (n <= 0) return 0L;
                return Long.parseLong(new String(b, 0, n, StandardCharsets.UTF_8).trim());
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void writeLastClearSeq(Context ctx, long seq) {
        try {
            File f = lastSeqFile(ctx);
            File d = f.getParentFile();
            if (d != null && !d.exists()) d.mkdirs();
            FileOutputStream fo = new FileOutputStream(f);
            try {
                fo.write(Long.toString(seq).getBytes(StandardCharsets.UTF_8));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void ensureHooks() {
        if (!sNetTried) {
            sNetTried = true;
            try {
                Class<?> nm = XposedCompat.findClass(
                        "com.facebook.react.modules.network.NetworkingModule", sCl);
                XposedInterface.Hooker h = new XposedCompat.VoidHook() {
                    @Override
                    protected void afterVoid(XposedInterface.Chain chain) {
                        try {
                            Object a1 = chain.getArg(1);
                            if (a1 instanceof String) {
                                inspectUrl((String) a1, chain);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                };
                int n1 = XposedCompat.hookAllMethods(nm, "sendRequest", h);
                int n2 = XposedCompat.hookAllMethods(nm, "sendRequestInternalReal", h);
                sNetHooked = (n1 + n2) > 0;
                XposedCompat.log(TAG + "net hooks sendRequest=" + n1 + " internal=" + n2);
            } catch (Throwable t) {
                XposedCompat.log(TAG + "hook NetworkingModule failed: " + t);
            }
        }
        if (!sFileTried) {
            sFileTried = true;
            try {
                sFileHooked = XposedCompat.hookMethod(
                        File.class, "delete", new Class<?>[0],
                        new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                try {
                                    if (sOn && !Boolean.TRUE.equals(ALLOW_DELETE.get())) {
                                        Object self = chain.getThisObject();
                                        if (self instanceof File && shouldProtect((File) self)) {
                                            int n = sProtectLogs.incrementAndGet();
                                            if (n <= 12) {
                                                XposedCompat.log(TAG + "protect delete "
                                                        + ((File) self).getName());
                                            }
                                            return Boolean.FALSE;
                                        }
                                    }
                                } catch (Throwable ignored) {
                                }
                                return chain.proceed();
                            }
                        }, TAG);
                if (sFileHooked) XposedCompat.log(TAG + "file delete hook ok");
            } catch (Throwable t) {
                XposedCompat.log(TAG + "hook File.delete failed: " + t);
            }
        }
        if (!sNetInfoTried) {
            sNetInfoTried = true;
            try {
                Class<?> nm = XposedCompat.findClass(
                        "com.reactnativecommunity.netinfo.NetInfoModule", sCl);
                XposedInterface.Hooker h = new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (sSpoof) {
                            try {
                                Object promise = chain.getArg(1);
                                if (promise != null) {
                                    XposedCompat.callMethod(promise, "resolve", fakeConnectedState());
                                    int n = sNetInfoLogs.incrementAndGet();
                                    if (n <= 5) {
                                        XposedCompat.log(TAG + "netinfo fake connected #" + n);
                                    }
                                    return null;
                                }
                            } catch (Throwable t) {
                                XposedCompat.log(TAG + "netinfo spoof err " + t);
                            }
                        }
                        return chain.proceed();
                    }
                };
                int n = XposedCompat.hookAllMethods(nm, "getCurrentState", h);
                sNetInfoHooked = n > 0;
                XposedCompat.log(TAG + "netinfo hook getCurrentState=" + n);
            } catch (Throwable t) {
                XposedCompat.log(TAG + "hook NetInfoModule failed: " + t);
            }
        }
    }

    /** 伪造 NetInfo.getCurrentState 的返回：永远「已联网」。
     *  宿主离线时靠 isOfflineNow() → NetInfo.fetch().isConnected 决定是否弹
     *  「内容未下载，如需查看请连接网络」；接口层本身离线失败会走本地缓存。 */
    private static Object fakeConnectedState() throws Throwable {
        Class<?> argsCls = XposedCompat.findClass("com.facebook.react.bridge.Arguments", sCl);
        Object map = XposedCompat.callStaticMethod(argsCls, "createMap");
        XposedCompat.callMethod(map, "putString", "type", "wifi");
        XposedCompat.callMethod(map, "putBoolean", "isConnected", Boolean.TRUE);
        XposedCompat.callMethod(map, "putBoolean", "isInternetReachable", Boolean.TRUE);
        Object details = XposedCompat.callStaticMethod(argsCls, "createMap");
        XposedCompat.callMethod(details, "putBoolean", "isConnectionExpensive", Boolean.FALSE);
        XposedCompat.callMethod(map, "putMap", "details", details);
        return map;
    }

    // ── 网络观察 ──────────────────────────────────────────────────────

    private static void inspectUrl(String url, XposedInterface.Chain chain) {
        if (!sOn || url == null) return;
        try {
            String noQuery = url;
            int q = noQuery.indexOf('?');
            if (q >= 0) noQuery = noQuery.substring(0, q);

            if (noQuery.contains("/optimized/") && noQuery.endsWith(".jpg")) {
                int n = sPageReqLogs.incrementAndGet();
                if (n <= 8) {
                    XposedCompat.log(TAG + "pageReq " + tail(noQuery));
                }
                return;
            }

            if (url.contains("ziptree.json")) {
                Matcher m = WORKNO_IN_PATH.matcher(url);
                if (!m.find()) {
                    m = WORKNO_IN_QUERY.matcher(url);
                }
                if (!m.find(0)) return;
                String workno = m.group(1);
                if (!claimWork(workno)) return;
                XposedCompat.log(TAG + "seen ziptree workno=" + workno);
                final String u = url;
                submit(() -> {
                    try {
                        prefetch(workno, u, null, true);
                    } catch (Throwable t) {
                        XposedCompat.log(TAG + "prefetch(ziptree) fail " + t);
                    }
                });
                return;
            }

            if (url.contains("download_token")) {
                Matcher mw = WORKNO_IN_QUERY.matcher(url);
                if (!mw.find()) return;
                String workno = mw.group(1);
                String auth = findHeader(chain.getArg(3), "authorization");
                if (auth == null) return;
                if (!claimWork(workno)) return;
                XposedCompat.log(TAG + "seen download_token workno=" + workno
                        + " auth=true");
                final String u = url;
                submit(() -> {
                    try {
                        prefetch(workno, u, auth, false);
                    } catch (Throwable t) {
                        XposedCompat.log(TAG + "prefetch(token) fail " + t);
                    }
                });
            }
        } catch (Throwable t) {
            XposedCompat.log(TAG + "inspectUrl err " + t);
        }
    }

    private static boolean claimWork(String workno) {
        long now = System.currentTimeMillis();
        Long last = sHandled.get(workno);
        if (last != null && now - last < 10 * 60_000L) return false;
        sHandled.put(workno, now);
        return true;
    }

    private static void submit(Runnable r) {
        try {
            EXEC.execute(r);
        } catch (Throwable t) {
            XposedCompat.log(TAG + "submit failed " + t);
        }
    }

    /** RN fetch 的 headers 是 ReadableArray<ReadableArray[2]>：[[name, value], ...]。 */
    private static String findHeader(Object headers, String want) {
        if (headers == null) return null;
        try {
            Object sizeObj = XposedCompat.callMethod(headers, "size");
            int n = sizeObj instanceof Number ? ((Number) sizeObj).intValue() : 0;
            for (int i = 0; i < n; i++) {
                Object pair = XposedCompat.callMethod(headers, "getArray", i);
                if (pair == null) continue;
                Object name = XposedCompat.callMethod(pair, "getString", 0);
                Object value = XposedCompat.callMethod(pair, "getString", 1);
                if (name instanceof String && want.equalsIgnoreCase((String) name)
                        && value instanceof String) {
                    return (String) value;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ── 预取 ──────────────────────────────────────────────────────────

    /**
     * @param srcUrl   ziptree.json 的完整签名 URL，或 download_token 的完整 URL
     * @param auth     仅 download_token 分支有：Authorization 头的原值
     * @param isZiptreeUrl true = srcUrl 就是 ziptree 签名地址
     */
    private static void prefetch(String workno, String srcUrl, String auth, boolean isZiptreeUrl)
            throws Exception {
        if (!sOn) return;
        long t0 = System.currentTimeMillis();
        String base;
        String qs;
        if (isZiptreeUrl) {
            int idx = srcUrl.indexOf("ziptree.json");
            base = srcUrl.substring(0, idx);
            qs = srcUrl.substring(idx + "ziptree.json".length());
            if (qs.startsWith("?")) qs = qs.substring(1);
        } else {
            HttpRes tr = httpGet(srcUrl, auth, 512 * 1024);
            if (tr == null || tr.code != 200) {
                XposedCompat.log(TAG + "download_token http fail code=" + (tr == null ? -1 : tr.code));
                sHandled.remove(workno);
                return;
            }
            JSONObject td = new JSONObject(new String(tr.body, StandardCharsets.UTF_8));
            base = td.optString("url", "");
            qs = "";
            JSONObject params = td.optJSONObject("params");
            if (params != null) {
                qs = joinParams(params);
            } else {
                qs = td.optString("querystring", "");
            }
            if (base.isEmpty()) {
                XposedCompat.log(TAG + "download_token no url");
                sHandled.remove(workno);
                return;
            }
        }
        if (!base.endsWith("/")) base = base + "/";

        String zurl = base + "ziptree.json" + (qs.isEmpty() ? "" : "?" + qs);
        HttpRes zr = httpGet(zurl, null, 4 * 1024 * 1024);
        if (zr == null || zr.code != 200) {
            XposedCompat.log(TAG + "ziptree http fail code=" + (zr == null ? -1 : zr.code));
            sHandled.remove(workno);
            return;
        }
        List<PdfEntry> pdfs = parsePdfs(workno, new String(zr.body, StandardCharsets.UTF_8));
        LinkedHashSet<String> uniq = new LinkedHashSet<>();
        for (PdfEntry e : pdfs) uniq.addAll(e.pages);
        List<String> pages = new ArrayList<>(uniq);
        XposedCompat.log(TAG + "prefetch start workno=" + workno + " pages=" + pages.size()
                + " pdfs=" + pdfs.size());
        if (pages.isEmpty()) return;

        Context ctx = AppEnv.app();
        if (ctx == null) {
            XposedCompat.log(TAG + "no host context");
            sHandled.remove(workno);
            return;
        }
        File dir = new File(ctx.getFilesDir(), "dlsitesound");
        if (!dir.exists() && !dir.mkdirs()) {
            XposedCompat.log(TAG + "mkdir dlsitesound failed");
            return;
        }
        loadManifestIfNeeded();

        int ok = 0, skip = 0, fail = 0;
        long bytes = 0;
        for (String name : pages) {
            if (!sOn) {
                XposedCompat.log(TAG + "abort: switch off");
                return;
            }
            if (!PAGE_NAME.matcher(name).matches()) {
                fail++;
                continue;
            }
            File out = new File(dir, name);
            if (out.exists() && out.length() > 0) {
                sTracked.add(name);
                skip++;
                continue;
            }
            String purl = base + "optimized/" + name + (qs.isEmpty() ? "" : "?" + qs);
            HttpRes pr = httpGet(purl, null, 4 * 1024 * 1024);
            if (pr == null || pr.code != 200 || pr.body.length == 0) {
                fail++;
                continue;
            }
            if (!writeAtomic(out, pr.body)) {
                fail++;
                continue;
            }
            sTracked.add(name);
            manifestAdd(ctx, name);
            ok++;
            bytes += pr.body.length;
        }
        // 把「作品 → 每本 PDF → 页图名」写进索引（设置页按 PDF 清理的数据源）
        try {
            mergeIndex(ctx, dir, pdfs);
        } catch (Throwable t) {
            XposedCompat.log(TAG + "index save err " + t);
        }
        XposedCompat.log(TAG + "prefetch done workno=" + workno + " ok=" + ok + " skip=" + skip
                + " fail=" + fail + " bytes=" + bytes + " ms=" + (System.currentTimeMillis() - t0));
        broadcastIndex(ctx);
    }

    private static String joinParams(JSONObject params) {
        StringBuilder sb = new StringBuilder();
        java.util.Iterator<String> it = params.keys();
        while (it.hasNext()) {
            String k = it.next();
            String v = String.valueOf(params.opt(k));
            if (sb.length() > 0) sb.append('&');
            sb.append(k).append('=').append(v);
        }
        return sb.toString();
    }

    /** 一本 PDF 及其页图名。 */
    private static final class PdfEntry {
        String workno;
        String pdf;
        String title;
        final List<String> pages = new ArrayList<>();
    }

    /** 从 ziptree JSON 解析每本 PDF 的页图 optimized.name（保持顺序、去重）。 */
    private static List<PdfEntry> parsePdfs(String workno, String json) {
        List<PdfEntry> out = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(json);
            HashMap<String, String> names = new HashMap<>();
            walkTree(root.optJSONArray("tree"), names);
            JSONObject playfile = root.optJSONObject("playfile");
            if (playfile == null) return out;
            Iterator<String> it = playfile.keys();
            while (it.hasNext()) {
                String pdfHash = it.next();
                JSONObject item = playfile.optJSONObject(pdfHash);
                if (item == null) continue;
                if (!"pdf".equals(item.optString("type"))) continue;
                JSONObject pdf = item.optJSONObject("pdf");
                if (pdf == null) continue;
                JSONArray page = pdf.optJSONArray("page");
                if (page == null) continue;
                LinkedHashSet<String> set = new LinkedHashSet<>();
                for (int i = 0; i < page.length(); i++) {
                    JSONObject pg = page.optJSONObject(i);
                    if (pg == null) continue;
                    JSONObject opt = pg.optJSONObject("optimized");
                    if (opt == null) continue;
                    String n = opt.optString("name", "");
                    if (PAGE_NAME.matcher(n).matches()) set.add(n);
                }
                if (set.isEmpty()) continue;
                PdfEntry e = new PdfEntry();
                e.workno = workno;
                e.pdf = pdfHash;
                e.title = names.containsKey(pdfHash) ? names.get(pdfHash) : pdfHash;
                e.pages.addAll(set);
                out.add(e);
            }
        } catch (Throwable t) {
            XposedCompat.log(TAG + "parse ziptree err " + t);
        }
        return out;
    }

    private static void walkTree(JSONArray tree, Map<String, String> names) {
        if (tree == null) return;
        for (int i = 0; i < tree.length(); i++) {
            JSONObject node = tree.optJSONObject(i);
            if (node == null) continue;
            JSONArray children = node.optJSONArray("children");
            if (children != null) {
                walkTree(children, names);
            } else {
                String hash = node.optString("hashname", "");
                String name = node.optString("name", "");
                if (!hash.isEmpty() && !name.isEmpty()) names.put(hash, name);
            }
        }
    }

    // ── 索引：workno|pdf → 页图名（供设置页按 PDF 清理）─────────────────

    private static File indexFile(Context ctx) {
        return new File(new File(ctx.getFilesDir(), "morimod_pdfcache"), "index.json");
    }

    private static JSONObject readIndex(Context ctx) {
        try {
            File f = indexFile(ctx);
            if (!f.exists() || f.length() <= 0) return new JSONObject();
            byte[] buf = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try {
                int off = 0;
                while (off < buf.length) {
                    int r = in.read(buf, off, buf.length - off);
                    if (r < 0) break;
                    off += r;
                }
            } finally {
                in.close();
            }
            return new JSONObject(new String(buf, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    private static synchronized void writeIndex(Context ctx, JSONObject index) {
        try {
            File f = indexFile(ctx);
            File d = f.getParentFile();
            if (d != null && !d.exists()) d.mkdirs();
            File tmp = new File(d, "index.json.tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            try {
                fo.write(index.toString().getBytes(StandardCharsets.UTF_8));
                fo.getFD().sync();
            } finally {
                fo.close();
            }
            if (f.exists()) f.delete();
            if (!tmp.renameTo(f)) tmp.delete();
        } catch (Throwable t) {
            XposedCompat.log(TAG + "writeIndex err " + t);
        }
    }

    /** 把本次 ziptree 解析出的 PDF 合并进 index.json（旧条目保留）。 */
    private static void mergeIndex(Context ctx, File dlsiteDir, List<PdfEntry> pdfs) {
        JSONObject index = readIndex(ctx);
        JSONObject entries;
        try {
            entries = index.optJSONObject("entries");
            if (entries == null) {
                entries = new JSONObject();
                index.put("entries", entries);
            }
            for (PdfEntry e : pdfs) {
                JSONObject je = new JSONObject();
                je.put("workno", e.workno);
                je.put("pdf", e.pdf);
                je.put("title", e.title);
                JSONArray arr = new JSONArray();
                long total = 0;
                for (String name : e.pages) {
                    arr.put(name);
                    File f = new File(dlsiteDir, name);
                    if (f.exists()) total += f.length();
                }
                je.put("pages", arr);
                je.put("bytes", total);
                entries.put(e.workno + "|" + e.pdf, je);
            }
        } catch (Throwable t) {
            XposedCompat.log(TAG + "mergeIndex err " + t);
            return;
        }
        writeIndex(ctx, index);
        XposedCompat.log(TAG + "index merged entries=" + index.optJSONObject("entries").length());
    }

    /** 把索引广播给模块设置页（设置页存在自身 prefs）。 */
    public static void broadcastIndex(Context ctx) {
        if (ctx == null) ctx = AppEnv.app();
        if (ctx == null) return;
        try {
            JSONObject idx = readIndex(ctx);
            Intent i = new Intent(Protocol.ACTION_PDF_INDEX);
            i.putExtra(Protocol.EXTRA_PDF_INDEX, idx.toString());
            i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            i.setPackage(BuildInfo.applicationId());
            ctx.sendBroadcast(i);
            int n = idx.optJSONObject("entries") == null
                    ? 0 : idx.optJSONObject("entries").length();
            XposedCompat.log(TAG + "index broadcast entries=" + n);
        } catch (Throwable t) {
            XposedCompat.log(TAG + "broadcastIndex err " + t);
        }
    }

    /** 设置页广播 ACTION_PDF_INDEX_REQ 时由 ConfigBus 调进来。 */
    public static void onIndexRequested(Context ctx) {
        broadcastIndex(ctx);
    }

    /** 清除单本 PDF 的页图（同页图若被其他 PDF 引用则保留）。 */
    private static void clearEntry(String key) {
        Context ctx = AppEnv.app();
        if (ctx == null) {
            XposedCompat.log(TAG + "clear no ctx");
            return;
        }
        long t0 = System.currentTimeMillis();
        JSONObject index = readIndex(ctx);
        JSONObject entries = index.optJSONObject("entries");
        if (entries == null) {
            broadcastIndex(ctx);
            return;
        }
        JSONObject target = entries.optJSONObject(key);
        if (target == null) {
            XposedCompat.log(TAG + "clear miss key=" + key);
            broadcastIndex(ctx);
            return;
        }
        // 其他条目仍引用的页图集合
        Set<String> keep = ConcurrentHashMap.newKeySet();
        Iterator<String> kit = entries.keys();
        while (kit.hasNext()) {
            String k = kit.next();
            if (key.equals(k)) continue;
            JSONObject oe = entries.optJSONObject(k);
            if (oe == null) continue;
            JSONArray arr = oe.optJSONArray("pages");
            if (arr == null) continue;
            for (int i = 0; i < arr.length(); i++) keep.add(arr.optString(i, ""));
        }
        JSONArray pages = target.optJSONArray("pages");
        File dir = new File(ctx.getFilesDir(), "dlsitesound");
        loadManifestIfNeeded();
        int removed = 0, shared = 0, missing = 0;
        long freed = 0;
        if (pages != null) {
            for (int i = 0; i < pages.length(); i++) {
                String name = pages.optString(i, "");
                if (!PAGE_NAME.matcher(name).matches()) continue;
                if (keep.contains(name)) {
                    shared++;
                    continue;
                }
                sTracked.remove(name);
                File f = new File(dir, name);
                if (!f.exists()) {
                    missing++;
                    continue;
                }
                long len = f.length();
                boolean ok = false;
                ALLOW_DELETE.set(Boolean.TRUE);
                try {
                    ok = f.delete();
                } finally {
                    ALLOW_DELETE.set(Boolean.FALSE);
                }
                if (ok) {
                    removed++;
                    freed += len;
                }
            }
        }
        try {
            entries.remove(key);
        } catch (Throwable ignored) {
        }
        writeIndex(ctx, index);
        rewriteManifest(ctx);
        XposedCompat.log(TAG + "clear done key=" + key + " removed=" + removed
                + " shared=" + shared + " missing=" + missing + " freed=" + freed
                + " ms=" + (System.currentTimeMillis() - t0));
        broadcastIndex(ctx);
    }

    /** 重写 pages.txt 为当前受保护文件清单（去掉已清除的页图）。 */
    private static synchronized void rewriteManifest(Context ctx) {
        try {
            File mf = manifestFile(ctx);
            File d = mf.getParentFile();
            if (d != null && !d.exists()) d.mkdirs();
            File tmp = new File(d, "pages.txt.tmp");
            FileOutputStream fo = new FileOutputStream(tmp);
            try {
                StringBuilder sb = new StringBuilder();
                for (String n : sTracked) {
                    if (PAGE_NAME.matcher(n).matches()) sb.append(n).append('\n');
                }
                fo.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                fo.getFD().sync();
            } finally {
                fo.close();
            }
            if (mf.exists()) mf.delete();
            if (!tmp.renameTo(mf)) tmp.delete();
        } catch (Throwable t) {
            XposedCompat.log(TAG + "rewriteManifest err " + t);
        }
    }

    // ── 文件保护 ──────────────────────────────────────────────────────

    private static boolean shouldProtect(File f) {
        if (f == null) return false;
        try {
            String name = f.getName();
            File parent = f.getParentFile();
            if (parent == null || !"dlsitesound".equals(parent.getName())) return false;
            if (!PAGE_NAME.matcher(name).matches()) return false;
            // ★ 启动早期 AppEnv.app() 可能还没注入：直接从 dlsitesound 的上级目录找
            //   files/morimod_pdfcache/pages.txt 加载清单，不依赖 Context。
            if (!sManifestLoaded) {
                File filesDir = parent.getParentFile();
                if (filesDir != null) loadManifestFrom(filesDir);
            }
            if (!sTracked.contains(name)) {
                int n = sNotTrackedLogs.incrementAndGet();
                if (n <= 8) XposedCompat.log(TAG + "delete candidate(untracked) " + name);
                return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static synchronized void loadManifestFrom(File filesDir) {
        if (sManifestLoaded || filesDir == null) return;
        try {
            File mf = new File(new File(filesDir, "morimod_pdfcache"), "pages.txt");
            if (!mf.exists()) {
                // 清单文件还没出现过：先不锁死，等写第一个页图前再试
                return;
            }
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(mf),
                            StandardCharsets.UTF_8));
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (PAGE_NAME.matcher(line).matches()) sTracked.add(line);
                }
            } finally {
                br.close();
            }
            sManifestLoaded = true;
            XposedCompat.log(TAG + "manifest loaded n=" + sTracked.size());
        } catch (Throwable t) {
            XposedCompat.log(TAG + "manifest load err " + t);
        }
    }

    private static File manifestFile(Context ctx) {
        File d = new File(ctx.getFilesDir(), "morimod_pdfcache");
        return new File(d, "pages.txt");
    }

    private static void loadManifestIfNeeded() {
        if (sManifestLoaded) return;
        Context ctx = AppEnv.app();
        if (ctx == null) return;
        loadManifestFrom(ctx.getFilesDir());
    }

    private static synchronized void manifestAdd(Context ctx, String name) {
        try {
            File mf = manifestFile(ctx);
            File d = mf.getParentFile();
            if (d != null && !d.exists()) d.mkdirs();
            FileOutputStream fo = new FileOutputStream(mf, true);
            try {
                fo.write((name + "\n").getBytes(StandardCharsets.UTF_8));
            } finally {
                fo.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean writeAtomic(File out, byte[] body) {
        File tmp = new File(out.getParentFile(), out.getName() + ".part");
        try {
            FileOutputStream fo = new FileOutputStream(tmp);
            try {
                fo.write(body);
                fo.getFD().sync();
            } finally {
                fo.close();
            }
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) {
                tmp.delete();
                return false;
            }
            return true;
        } catch (Throwable t) {
            try {
                tmp.delete();
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    // ── HTTP ──────────────────────────────────────────────────────────

    private static final class HttpRes {
        int code;
        byte[] body;
    }

    /** 当前默认网络配置的系统 HTTP 代理（如本地 VPN/代理提供的 HTTP 端口）；无则 null。 */
    private static Proxy systemProxy() {
        try {
            Context ctx = AppEnv.app();
            if (ctx == null) return null;
            ConnectivityManager cm = (ConnectivityManager) ctx
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            android.net.Network net = cm.getActiveNetwork();
            if (net == null) return null;
            LinkProperties lp = cm.getLinkProperties(net);
            if (lp == null) return null;
            ProxyInfo pi = lp.getHttpProxy();
            if (pi == null || pi.getHost() == null || pi.getPort() <= 0) return null;
            return new Proxy(Proxy.Type.HTTP,
                    new InetSocketAddress(pi.getHost(), pi.getPort()));
        } catch (Throwable t) {
            return null;
        }
    }

    private static HttpRes httpGet(String url, String auth, int maxBytes) {
        HttpURLConnection c = null;
        try {
            Proxy proxy = systemProxy();
            c = (HttpURLConnection) (proxy != null
                    ? new URL(url).openConnection(proxy)
                    : new URL(url).openConnection());
            c.setConnectTimeout(12000);
            c.setReadTimeout(25000);
            c.setRequestMethod("GET");
            c.setRequestProperty("Accept", "*/*");
            if (auth != null && !auth.isEmpty()) {
                c.setRequestProperty("Authorization", auth);
            }
            HttpRes r = new HttpRes();
            r.code = c.getResponseCode();
            InputStream in;
            if (r.code >= 200 && r.code < 400) {
                in = c.getInputStream();
            } else {
                in = c.getErrorStream();
            }
            if (in != null) {
                try {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    int total = 0;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > maxBytes) break;
                        bo.write(buf, 0, n);
                    }
                    r.body = bo.toByteArray();
                } finally {
                    in.close();
                }
            }
            return r;
        } catch (Throwable t) {
            XposedCompat.log(TAG + "httpGet err " + t.getClass().getSimpleName()
                    + " " + tail(url));
            return null;
        } finally {
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String tail(String url) {
        if (url == null) return "-";
        int q = url.indexOf('?');
        String s = q >= 0 ? url.substring(0, q) : url;
        int i = s.lastIndexOf('/');
        return i >= 0 ? s.substring(i + 1) : s;
    }
}
