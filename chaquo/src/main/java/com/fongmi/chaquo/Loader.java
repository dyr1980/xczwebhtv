package com.fongmi.chaquo;

import android.text.TextUtils;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.net.OkHttp;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Response;

public class Loader {

    private static final long SOURCE_CACHE_TTL = 6L * 60L * 60L * 1000L;   // 快速路径窗口
    private static final long SOURCE_FAIL_BACKOFF = 5L * 60L * 1000L;      // 失败退避窗口
    private static final long SOURCE_WAIT_TIMEOUT = 25L * 1000L;           // 等待 in-flight 的超时

    private final ConcurrentHashMap<String, CompletableFuture<String>> inflight = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    private final PyObject app;

    public Loader() {
        if (!Python.isStarted()) Python.start(Platform.create());
        try {
            Python.getInstance().getModule("webhtv_logging").callAttr("install");
        } catch (RuntimeException error) {
            SpiderDebug.log("python-spider", error);
        }
        app = Python.getInstance().getModule("app");
    }

    public Spider spider(String api) {
        String name = scriptName(api);
        String source = source(api, name);
        PyObject obj = app.callAttr("spider", Path.py().getAbsolutePath(), source, name);
        return new Spider(app, obj, api);
    }

    private String source(String api, String name) {
        if (!api.startsWith("http")) return api;
        File cache = Path.py(name);
        File failMark = new File(cache.getAbsolutePath() + ".fail");

        // 1) 快速路径：TTL 内直接复用
        if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < SOURCE_CACHE_TTL) {
            String cached = Path.read(cache);
            if (!TextUtils.isEmpty(cached)) return cached;
        }
        // 2) 失败退避：坏源退避期内用旧缓存
        if (cache.exists() && failMark.exists()
                && System.currentTimeMillis() - failMark.lastModified() < SOURCE_FAIL_BACKOFF) {
            String cached = Path.read(cache);
            if (!TextUtils.isEmpty(cached)) return cached;
        }

        // 3) 并发去重：同一 api 并发时只下载一次
        CompletableFuture<String> future = inflight.computeIfAbsent(api,
                k -> CompletableFuture.supplyAsync(() -> download(api, name), executor));
        try {
            return future.get(SOURCE_WAIT_TIMEOUT, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            Throwable cause = (e instanceof java.util.concurrent.ExecutionException && e.getCause() != null)
                    ? e.getCause() : e;
            touchQuietly(failMark);
            String cached = Path.read(cache);
            if (!TextUtils.isEmpty(cached)) return cached;
            throw new IllegalStateException("Unable to download python script: " + api, cause);
        } finally {
            inflight.remove(api, future);
        }
    }

    // 只做"下载 + 落盘"，成功删 .fail；异常向上抛，由 source() 统一兜底
    private String download(String api, String name) {
        File cache = Path.py(name);
        File failMark = new File(cache.getAbsolutePath() + ".fail");
        try (Response response = OkHttp.newCall(OkHttp.client(15000), api).execute()) {
            if (!response.isSuccessful()) throw new IllegalStateException("HTTP " + response.code());
            String source = response.body().string();
            if (TextUtils.isEmpty(source)) throw new IllegalStateException("Empty python script");
            Path.write(cache, source.getBytes(StandardCharsets.UTF_8));
            if (failMark.exists()) failMark.delete();
            return source;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("download failed: " + api, e);
        }
    }

    private void touchQuietly(File file) {
        try {
            if (!file.exists()) file.createNewFile();
            file.setLastModified(System.currentTimeMillis());
        } catch (Exception ignored) {
        }
    }

    private String scriptName(String api) {
        String lower = api.toLowerCase();
        String suffix = lower.contains(".py") ? ".py" : ".script";
        return Util.md5(api) + suffix;
    }
}
