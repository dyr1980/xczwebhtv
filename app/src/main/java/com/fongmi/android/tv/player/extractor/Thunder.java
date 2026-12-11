package com.fongmi.android.tv.player.extractor;

import android.net.Uri;
import android.os.SystemClock;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.exception.ExtractException;
import com.fongmi.android.tv.player.Source;
import com.fongmi.android.tv.utils.Download;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.UrlUtil;
import com.github.catvod.crawler.SpiderDebug;
import com.github.catvod.utils.Path;
import com.github.catvod.utils.Util;
import com.xunlei.downloadlib.XLTaskHelper;
import com.xunlei.downloadlib.parameter.GetTaskId;
import com.xunlei.downloadlib.parameter.TorrentFileInfo;
import com.xunlei.downloadlib.parameter.XLTaskInfo;

import java.io.File;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

public class Thunder implements Source.Extractor {

    // 详情页解析种子只在内存里等 20 秒（Source 那边 invokeAll 上限 30 秒，超时会被整体取消），
    // 拿不到文件列表就回退成“原始磁力”选集，交给点击播放时的 addMagnetTask 处理，避免整页详情失败。
    private static final int PARSE_WAIT = 200;
    // 点击播放时可以等更久，种子元数据慢一点也有机会播起来；单次解析 30 秒，
    // 失败补 tracker 再试一次，最坏情况大约一分钟出结果。
    private static final int PLAY_WAIT = 600;
    private static final int MAGNET_WAIT = 300;
    private static final String RAW_NAME = "磁力播放";

    // DHT 拿不到元数据时，用公开的种子元数据镜像走 HTTP 取 .torrent，
    // 迅雷 SDK 对 .torrent 文件不需要联网也能读出文件列表，等于绕开 DHT。
    private static final String META_MIRROR = "https://itorrents.net/torrent/%s.torrent";

    // 站点给的磁力大多不带 tr，冷种子在 DHT 里找不到 peer，补上公共 tracker 能显著提高命中率。
    private static final String[] TRACKERS = {
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.demonii.com:1337/announce",
            "udp://tracker.openbittorrent.com:80",
            "udp://exodus.desync.com:6969/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://open.stealth.si:80/announce"
    };

    private GetTaskId taskId;

    static String btih(String url) {
        java.util.regex.Matcher matcher = Pattern.compile("urn:btih:([0-9a-fA-F]{40})").matcher(url);
        return matcher.find() ? matcher.group(1).toUpperCase() : "";
    }

    static File mirrorTorrent(String url) {
        try {
            String hash = btih(url);
            if (hash.isEmpty()) return null;
            File file = new File(Path.thunder(Util.md5(url)), "meta.torrent");
            if (!file.exists() || file.length() == 0) Download.create(String.format(java.util.Locale.US, META_MIRROR, hash), file).get();
            if (!file.exists() || file.length() == 0) return null;
            SpiderDebug.log("thunder", "mirror metadata ok hash=%s size=%s", hash, file.length());
            return file;
        } catch (Throwable e) {
            SpiderDebug.log("thunder", "mirror metadata failed: %s", e.getMessage());
            return null;
        }
    }

    // 兜底选集的名字，带哈希尾巴，避免一页里出现多条同名“磁力播放”分不清。
    private static String rawName(String url) {
        try {
            java.util.regex.Matcher matcher = Pattern.compile("urn:btih:([0-9a-zA-Z]+)").matcher(url);
            if (matcher.find()) {
                String hash = matcher.group(1);
                return RAW_NAME + " " + hash.substring(Math.max(0, hash.length() - 6));
            }
        } catch (Throwable ignored) {
        }
        return RAW_NAME;
    }

    @Override
    public boolean match(Uri uri) {
        return List.of("magnet", "ed2k").contains(UrlUtil.scheme(uri));
    }

    @Override
    public String fetch(String url) throws Exception {
        // 原始磁力（没有 index 参数）以前会直接走进 addTorrentTask，path 是 "xt=urn:btih:..." 不是文件，
        // 立即抛 NumberFormatException。这里先解析种子、挑一个视频文件，再复用原来的起任务流程。
        if (url.startsWith("magnet") && !url.contains("index=")) return addMagnetTask(url);
        return url.startsWith("magnet") ? addTorrentTask(Uri.parse(url)) : addThunderTask(url);
    }

    private String addMagnetTask(String url) throws Exception {
        try {
            return resolveMagnet(url);
        } catch (Exception e) {
            // 站点给的磁力常常没有 tr，冷种子在 DHT 里找不到 peer。补上公共 tracker 再试一次。
            String retry = withTrackers(url);
            if (!retry.equals(url)) {
                SpiderDebug.log("thunder", "magnet retry with trackers: %s", e.getMessage());
                try {
                    return resolveMagnet(retry);
                } catch (Exception e2) {
                    e = e2;
                }
            }
            // 最后一招：走 HTTP 元数据镜像拿 .torrent，完全不依赖 DHT。
            File meta = mirrorTorrent(url);
            if (meta == null) throw e;
            List<TorrentFileInfo> medias = XLTaskHelper.get().getTorrentInfo(meta).getMedias();
            if (medias == null || medias.isEmpty()) throw e;
            TorrentFileInfo best = medias.stream().filter(this::isVideo).max(Comparator.comparingLong(TorrentFileInfo::getFileSize)).orElse(medias.get(0));
            SpiderDebug.log("thunder", "mirror pick name=%s index=%s", best.getFileName(), best.getFileIndex());
            return addTorrentTask(Uri.parse(best.getPlayUrl()));
        }
    }

    private String resolveMagnet(String url) throws Exception {
        File folder = Path.thunder(Util.md5(url));
        GetTaskId parsed = XLTaskHelper.get().parse(url, folder);
        SpiderDebug.log("thunder", "magnet parse start task=%s file=%s", parsed.getTaskId(), parsed.getSaveFile());
        waitTorrentDone(parsed);
        File torrent = parsed.getSaveFile();
        if (torrent == null || !torrent.exists()) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
        List<TorrentFileInfo> medias = XLTaskHelper.get().getTorrentInfo(torrent).getMedias();
        if (medias == null || medias.isEmpty()) throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
        TorrentFileInfo best = medias.stream().filter(this::isVideo).max(Comparator.comparingLong(TorrentFileInfo::getFileSize)).orElse(medias.get(0));
        SpiderDebug.log("thunder", "magnet pick name=%s size=%s index=%s", best.getFileName(), best.getFileSize(), best.getFileIndex());
        return addTorrentTask(Uri.parse(best.getPlayUrl()));
    }

    private static String withTrackers(String url) {
        if (!url.startsWith("magnet") || url.contains("tr=")) return url;
        StringBuilder builder = new StringBuilder(url);
        for (String tracker : TRACKERS) builder.append("&tr=").append(Uri.encode(tracker));
        return builder.toString();
    }

    private boolean isVideo(TorrentFileInfo info) {
        String ext = info.getExt();
        return ext != null && List.of("mp4", "mkv", "avi", "ts", "rmvb", "flv", "wmv", "mov", "m4v", "mpg", "mpeg", "webm").contains(ext.toLowerCase());
    }

    private void waitTorrentDone(GetTaskId task) {
        waitTorrentDone(task, MAGNET_WAIT);
    }

    private void waitTorrentDone(GetTaskId task, int times) {
        for (int i = 0; i < times; i++) {
            try {
                if (XLTaskHelper.get().getTaskInfo(task).getTaskStatus() == 2) return;
            } catch (Throwable e) {
                SpiderDebug.log("thunder", "torrent status error: %s", e.getMessage());
            }
            SystemClock.sleep(100);
        }
    }

    private String addTorrentTask(Uri uri) throws Exception {
        File torrent = new File(uri.getPath());
        File parent = torrent.getParentFile();
        String name = uri.getQueryParameter("name");
        int index = Integer.parseInt(uri.getQueryParameter("index"));
        taskId = XLTaskHelper.get().addTorrentTask(torrent, parent, index);
        for (int i = 0; i < PLAY_WAIT; i++) {
            XLTaskInfo info = XLTaskHelper.get().getBtSubTaskInfo(taskId, index).mTaskInfo;
            if (info.mTaskStatus == 3) throw new ExtractException(info.getErrorMsg());
            if (info.mTaskStatus != 0) return XLTaskHelper.get().getLocalUrl(new File(parent, name));
            SystemClock.sleep(100);
        }
        throw new ExtractException(ResUtil.getString(R.string.error_play_timeout));
    }

    private String addThunderTask(String url) {
        File folder = Path.thunder(Util.md5(url));
        taskId = XLTaskHelper.get().addThunderTask(url, folder);
        return XLTaskHelper.get().getLocalUrl(taskId.getSaveFile());
    }

    @Override
    public void stop() {
        if (taskId == null) return;
        XLTaskHelper.get().deleteTask(taskId);
        XLTaskHelper.get().release();
        taskId = null;
    }

    @Override
    public void exit() {
        XLTaskHelper.get().release();
    }

    public record Parser(String url) implements Callable<List<Episode>> {

        private static final Pattern PATTERN = Pattern.compile("(magnet|thunder|ed2k):.*");

        public static boolean match(String url) {
            return PATTERN.matcher(url).find() || isTorrent(url);
        }

        public static Parser get(String url) {
            return new Parser(url);
        }

        private static boolean isTorrent(String url) {
            return !url.startsWith("magnet") && url.split(";")[0].toLowerCase().endsWith(".torrent");
        }

        private Episode create(GetTaskId taskId) {
            return Episode.create(taskId.getFileName(), taskId.getRealUrl());
        }

        private Episode create(TorrentFileInfo info) {
            return Episode.create(info.getFileName(), info.getSize(), info.getPlayUrl());
        }

        @Override
        public List<Episode> call() {
            boolean torrent = isTorrent(url);
            GetTaskId taskId = null;
            try {
                taskId = XLTaskHelper.get().parse(url, Path.thunder(Util.md5(url)));
                if (!torrent && !taskId.getRealUrl().startsWith("magnet")) return Arrays.asList(create(taskId));
                if (torrent && url.startsWith("http")) Download.create(url, taskId.getSaveFile()).get();
                if (!torrent) waitDone(taskId);
                List<TorrentFileInfo> medias = XLTaskHelper.get().getTorrentInfo(taskId.getSaveFile()).getMedias();
                if (medias != null && !medias.isEmpty()) return medias.stream().map(this::create).toList();
                SpiderDebug.log("thunder", "torrent medias empty, fallback to raw magnet");
            } catch (Throwable e) {
                SpiderDebug.log("thunder", "torrent parse failed, fallback to raw magnet: %s", e.getMessage());
            } finally {
                if (taskId != null) XLTaskHelper.get().stopTask(taskId);
            }
            File meta = mirrorTorrent(url);
            if (meta != null) {
                try {
                    List<TorrentFileInfo> medias = XLTaskHelper.get().getTorrentInfo(meta).getMedias();
                    if (medias != null && !medias.isEmpty()) {
                        SpiderDebug.log("thunder", "mirror medias=%s", medias.size());
                        return medias.stream().map(this::create).toList();
                    }
                } catch (Throwable e) {
                    SpiderDebug.log("thunder", "mirror read failed: %s", e.getMessage());
                }
            }
            return Arrays.asList(Episode.create(rawName(url), url));
        }

        private void waitDone(GetTaskId taskId) {
            for (int i = 0; i < PARSE_WAIT; i++) {
                try {
                    if (XLTaskHelper.get().getTaskInfo(taskId).getTaskStatus() == 2) return;
                } catch (Throwable e) {
                    SpiderDebug.log("thunder", "torrent status error: %s", e.getMessage());
                }
                SystemClock.sleep(100);
            }
        }
    }
}
