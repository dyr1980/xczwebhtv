package com.fongmi.chaquo;

import android.content.Context;

import java.io.File;

import com.chaquo.python.PyObject;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.UriUtil;
import com.github.catvod.utils.Util;
import com.google.gson.Gson;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class Spider extends com.github.catvod.crawler.Spider {

    private final PyObject app;
    private final PyObject obj;
    private final String api;
    private final Gson gson;

    public Spider(PyObject app, PyObject obj, String api) {
        this.gson = new Gson();
        this.app = app;
        this.obj = obj;
        this.api = api;
    }

    @Override
    public void init(Context context, String extend) {
        PyObject dependence = app.callAttr("getDependence", obj);
        if (dependence != null) for (PyObject item : dependence.asList()) download(item + ".py");
        obj.put("siteKey", siteKey);
        app.callAttr("init", obj, extend);
    }

    @Override
    public String homeContent(boolean filter) {
        return app.callAttr("homeContent", obj, filter).toString();
    }

    @Override
    public String homeVideoContent() {
        return app.callAttr("homeVideoContent", obj).toString();
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        return app.callAttr("categoryContent", obj, tid, pg, filter, gson.toJson(extend)).toString();
    }

    @Override
    public String detailContent(List<String> ids) {
        return app.callAttr("detailContent", obj, gson.toJson(ids)).toString();
    }

    @Override
    public String searchContent(String key, boolean quick) {
        return app.callAttr("searchContent", obj, key, quick).toString();
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) {
        return app.callAttr("searchContent", obj, key, quick, pg).toString();
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        return app.callAttr("playerContent", obj, flag, id, gson.toJson(vipFlags)).toString();
    }

    @Override
    public String liveContent(String url) {
        return app.callAttr("liveContent", obj, url).toString();
    }

    @Override
    public boolean manualVideoCheck() {
        return app.callAttr("manualVideoCheck", obj).toBoolean();
    }

    @Override
    public boolean isVideoFormat(String url) {
        return app.callAttr("isVideoFormat", obj, url).toBoolean();
    }

    @Override
    public Object[] proxy(Map<String, String> params) throws Exception {
        List<PyObject> list = app.callAttr("localProxy", obj, gson.toJson(params)).asList();
        // Python 端返回不足 3 项时直接放弃，避免下标越界把播放线程打崩。
        if (list == null || list.size() < 3) return null;
        boolean base64 = list.size() > 4 && list.get(4) != null && list.get(4).toInt() == 1;
        boolean header = list.size() > 3 && list.get(3) != null;
        Object[] result = new Object[4];
        result[0] = toIntSafe(list.get(0), 200);
        result[1] = list.get(1) != null ? list.get(1).toString() : "application/octet-stream";
        result[2] = getStream(list.get(2), base64);
        // 没有流就别返回半成品数组，交给上层按"无响应"处理。
        if (result[2] == null) return null;
        result[3] = header ? getHeader(list.get(3)) : null;
        return result;
    }

    @Override
    public String action(String action) {
        return app.callAttr("action", obj, action).toString();
    }

    @Override
    public void destroy() {
        try {
            app.callAttr("destroy", obj);
        } catch (Exception ignored) {
        }
    }

    private Map<String, String> getHeader(PyObject obj) {
        try {
            Map<String, String> header = new HashMap<>();
            for (Map.Entry<PyObject, PyObject> entry : obj.asMap().entrySet()) header.put(entry.getKey().toString(), entry.getValue().toString());
            return header;
        } catch (Exception e) {
            return null;
        }
    }

    private ByteArrayInputStream getStream(PyObject o, boolean base64) {
        if (o == null) return null;
        try {
            if (o.type().toString().contains("bytes")) return new ByteArrayInputStream(o.toJava(byte[].class));
            String content = o.toString();
            if (base64 && content.contains("base64,")) content = content.split("base64,", 2)[1];
            byte[] bytes = base64 ? Util.decode(content) : content.getBytes(StandardCharsets.UTF_8);
            return new ByteArrayInputStream(bytes);
        } catch (Exception e) {
            // 解码/类型转换失败就放弃这一路，不把异常抛到播放线程。
            return null;
        }
    }

    private static int toIntSafe(PyObject o, int def) {
        try {
            return o != null ? o.toInt() : def;
        } catch (Exception e) {
            return def;
        }
    }

    private static final long DEPENDENCE_CACHE_TTL = 6L * 60L * 60L * 1000L;

    private void download(String name) {
        File cache = Path.py(name + ".py");
        boolean fresh = cache.exists() && cache.length() > 0
                && System.currentTimeMillis() - cache.lastModified() < DEPENDENCE_CACHE_TTL;
        if (fresh) return;
        File tmp = Path.py(name + ".py.tmp");
        try {
            app.callAttr("download", tmp.getAbsolutePath(), UriUtil.resolve(api, name + ".py"));
            if (tmp.exists() && tmp.length() > 0) {
                if (cache.exists() && !cache.delete()) {
                    android.util.Log.w("python-spider", "delete cache failed: " + name);
                    return;
                }
                if (!tmp.renameTo(cache)) {
                    // 改名失败也不能让站点整体不可用：保留旧文件继续跑。
                    android.util.Log.w("python-spider", "rename failed: " + name);
                }
            } else if (!cache.exists()) {
                throw new IllegalStateException("empty dependence script: " + name);
            }
        } catch (RuntimeException e) {
            // 依赖下载失败时优先沿用旧缓存，避免整站直接报废。
            if (!cache.exists()) throw e;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }
}
