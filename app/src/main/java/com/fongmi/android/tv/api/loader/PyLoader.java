package com.fongmi.android.tv.api.loader;

import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.chaquo.Loader;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderNull;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class PyLoader {

    private final ConcurrentHashMap<String, Spider> spiders;
    private final Loader loader;
    private volatile String recent;

    public PyLoader() {
        spiders = new ConcurrentHashMap<>();
        loader = new Loader();
    }

    public void clear() {
        spiders.values().forEach(Spider::destroy);
        spiders.clear();
        recent = null;
    }

    public void setRecent(String recent) {
        this.recent = recent;
    }

    public Spider getSpider(String key, String api, String ext) {
        Spider cached = spiders.get(key);
        if (cached != null && !(cached instanceof SpiderNull)) return cached;
        if (cached != null) spiders.remove(key, cached);
        try {
            // 加载失败时不要把 SpiderNull 留在缓存里，否则该站点在本次运行期间再也无法恢复。
            return spiders.computeIfAbsent(key, k -> create(k, api, ext));
        } catch (Throwable e) {
            e.printStackTrace();
            return new SpiderNull();
        }
    }

    private Spider create(String key, String api, String ext) {
        try {
            Spider spider = loader.spider(api);
            spider.siteKey = key;
            spider.init(App.get(), normalizeExt(ext));
            return spider;
        } catch (Throwable e) {
            throw new IllegalStateException("load python spider failed: " + key, e);
        }
    }

    private String normalizeExt(String ext) {
        String value = TextUtils.isEmpty(ext) ? "" : ext.trim();
        // Many live Python spiders treat ext as an option object and call .get().
        // TV-style configs commonly express an empty extension as [], which would
        // otherwise deserialize to a list and crash those spiders during init.
        return "[]".equals(value) ? "{}" : value;
    }

    public Object[] proxy(Map<String, String> params) throws Exception {
        if (recent == null) return null;
        Spider spider = spiders.get(recent);
        if (spider == null || spider instanceof SpiderNull) return null;
        return spider.proxy(params);
    }
}
