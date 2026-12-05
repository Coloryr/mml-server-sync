package com.coloryr.mml.serversync.sync;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.coloryr.mml.serversync.util.Json;
import com.coloryr.mml.serversync.util.Msg;
import com.coloryr.mml.serversync.util.Text;

/**
 * MML 服务器清单 server.json。
 *
 * 同步协议全部在这份清单的 `Sync` 段里，不再有旁文件：
 * 清单源、下载源、分片索引、一次更新都随清单下发。
 */
public final class Manifest {
    public final String name;
    public final String version;
    public final String packVersion;
    public final List<FileEntry> files;
    public final List<ArchiveEntry> archives;
    public final BaseEntry base;
    /** 外链基础压缩包地址；M²L 专有，本同步器不处理 */
    public final String baseArchive;
    /** 同步扩展段；清单没有时为空实现 */
    public final SyncInfo sync;

    private Manifest(String name, String version, String packVersion, List<FileEntry> files,
                     List<ArchiveEntry> archives, BaseEntry base, String baseArchive, SyncInfo sync) {
        this.name = name;
        this.version = version;
        this.packVersion = packVersion;
        this.files = Collections.unmodifiableList(files);
        this.archives = Collections.unmodifiableList(archives);
        this.base = base;
        this.baseArchive = baseArchive == null ? "" : baseArchive.trim();
        this.sync = sync;
    }

    /**
     * 解析 server.json。
     *
     * @param data 清单字节
     * @return 解析出的清单
     * @throws IOException JSON 非法或缺少必需字段时
     */
    public static Manifest parse(byte[] data) throws IOException {
        Map<String, Object> root = Json.map(Json.parse(data));
        if (root == null) {
            throw new IOException(Text.of(Msg.THE_MANIFEST_ROOT_IS_NOT_A_JSON_OBJECT));
        }
        List<Object> rawFiles = Json.list(root.get("Files"));
        if (rawFiles == null) {
            throw new IOException(Text.of(Msg.NOT_AN_MML_SERVER_JSON_MISSING_THE_FILES_ARRAY));
        }
        List<FileEntry> files = new ArrayList<>();
        for (Object raw : rawFiles) {
            Map<String, Object> item = Json.map(raw);
            if (item == null) {
                continue;
            }
            String path = Json.string(item, "File");
            if (path.trim().isEmpty()) {
                throw new IOException(Text.of(Msg.FILES_CONTAINS_AN_EMPTY_PATH));
            }
            files.add(new FileEntry(path, Json.string(item, "ProjectId"),
                    Json.string(item, "FileId"), Json.string(item, "Url"),
                    Json.string(item, "Sha1"), Json.string(item, "Sha256"),
                    Json.bool(item, "Custom"), Json.bool(item, "Optional"),
                    Json.string(item, "Text")));
        }
        List<ArchiveEntry> archives = new ArrayList<>();
        List<Object> rawArchives = Json.list(root.get("Archives"));
        if (rawArchives != null) {
            for (Object raw : rawArchives) {
                Map<String, Object> item = Json.map(raw);
                if (item == null) {
                    continue;
                }
                ArchiveAction action = ArchiveAction.of(Json.string(item, "Action", "action"));
                String file = Json.string(item, "File");
                String dir = Json.string(item, "Path");
                if (dir.trim().isEmpty()
                        || (action == ArchiveAction.EXTRACT && file.trim().isEmpty())) {
                    throw new IOException(Text.of(Msg.ARCHIVES_CONTAINS_AN_EMPTY_FILE_OR_TARGET_DIRECTORY));
                }
                archives.add(new ArchiveEntry(file, dir, Json.bool(item, "Over"),
                        Json.string(item, "Url"), Json.string(item, "Sha1"),
                        Json.string(item, "Sha256"), action));
            }
        }
        BaseEntry base = null;
        Map<String, Object> rawBase = Json.map(root.get("Base"));
        if (rawBase != null) {
            String file = Json.string(rawBase, "File");
            if (file.trim().isEmpty()) {
                throw new IOException(Text.of(Msg.BASE_IS_MISSING_THE_FILE_NAME));
            }
            base = new BaseEntry(file, Json.string(rawBase, "Url"),
                    Json.string(rawBase, "Sha1"), Json.string(rawBase, "Sha256"));
        }
        SyncInfo sync = SyncInfo.parse(root, files);
        return new Manifest(Json.string(root, "Name"), Json.string(root, "Version"),
                Json.string(root, "PackVersion"), files, archives, base,
                Json.string(root, "BaseArchive"), sync);
    }

    /**
     * 把清单里的相对 URL 按清单自身地址解析；MML 生成时通常已是绝对地址。
     *
     * @param manifestUrl 清单地址
     */
    public void resolveUrls(String manifestUrl) {
        if (manifestUrl == null || manifestUrl.trim().isEmpty()) {
            return;
        }
        for (FileEntry item : files) {
            item.url = resolveAgainst(manifestUrl, item.url);
        }
        for (ArchiveEntry item : archives) {
            item.url = resolveAgainst(manifestUrl, item.url);
        }
        if (base != null) {
            base.url = resolveAgainst(manifestUrl, base.url);
        }
    }

    /**
     * 把相对地址按清单地址解析。
     *
     * @param base 清单地址
     * @param url 条目里的地址
     * @return 绝对地址
     */
    private static String resolveAgainst(String base, String url) {
        String value = url == null ? "" : url.trim();
        if (value.isEmpty()) {
            return "";
        }
        if (Fs.hasScheme(value)) {
            return value;
        }
        try {
            URI root = URI.create(base);
            if (value.startsWith("/")) {
                return root.resolve(value).toString();
            }
            String rel = value.replace('\\', '/');
            String encoded = encodePath(rel);
            return root.resolve(encoded).toString();
        } catch (RuntimeException e) {
            return value;
        }
    }

    private static String encodePath(String path) {
        String[] parts = path.split("/", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                out.append('/');
            }
            out.append(encodeSegment(parts[i]));
        }
        return out.toString();
    }

    private static String encodeSegment(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return value;
        }
    }

    public static final class FileEntry {
        final String path;
        final String pid;
        final String fid;
        String url;
        final String sha1;
        final String sha256;
        final boolean custom;
        /** 是否可选模组：首次同步时装成禁用，玩家可以自己启用 */
        final boolean optional;
        /** 发布端写的简介，展示在自选模组弹窗里 */
        final String text;

        FileEntry(String path, String pid, String fid, String url, String sha1, String sha256,
                  boolean custom, boolean optional, String text) {
            this.path = path.replace('\\', '/');
            this.pid = trim(pid);
            this.fid = trim(fid);
            this.url = trim(url);
            this.sha1 = trim(sha1);
            this.sha256 = trim(sha256);
            this.custom = custom;
            this.optional = optional;
            this.text = text == null ? "" : text;
        }

        String identity() {
            return pid.isEmpty() ? "path:" + path : "pid:" + pid;
        }

        String fileName() {
            int i = path.lastIndexOf('/');
            return i >= 0 ? path.substring(i + 1) : path;
        }
    }

    /**
     * 配置条目要做什么。
     */
    public enum ArchiveAction {
        EXTRACT,
        DELETE_PATH,
        DELETE_FILE;

        static ArchiveAction of(String value) throws IOException {
            String text = value == null ? "" : value.trim();
            if (text.isEmpty() || "extract".equalsIgnoreCase(text)) {
                return EXTRACT;
            }
            if ("deletePath".equalsIgnoreCase(text)) {
                return DELETE_PATH;
            }
            if ("deleteFile".equalsIgnoreCase(text)) {
                return DELETE_FILE;
            }
            throw new IOException(Text.of(Msg.UNKNOWN_ARCHIVE_ACTION) + value);
        }

        public boolean isDelete() {
            return this != EXTRACT;
        }
    }

    public static final class ArchiveEntry {
        final String file;
        final String dir;
        final boolean deleteOld;
        String url;
        final String sha1;
        final String sha256;
        final ArchiveAction action;

        ArchiveEntry(String file, String dir, boolean deleteOld, String url, String sha1,
                     String sha256, ArchiveAction action) {
            this.file = file.replace('\\', '/');
            this.dir = dir.replace('\\', '/');
            this.deleteOld = deleteOld;
            this.url = trim(url);
            this.sha1 = trim(sha1);
            this.sha256 = trim(sha256);
            this.action = action == null ? ArchiveAction.EXTRACT : action;
        }
    }

    public static final class BaseEntry {
        final String file;
        String url;
        final String sha1;
        final String sha256;

        BaseEntry(String file, String url, String sha1, String sha256) {
            this.file = file.replace('\\', '/');
            this.url = trim(url);
            this.sha1 = trim(sha1);
            this.sha256 = trim(sha256);
        }
    }

    /** 清单顶层的同步字段：Sources / DownloadSources / Chunks / UpdateOnce，缺一个就少一个功能 */
    public static final class SyncInfo {
        public final List<String> sources;
        public final List<DownloadSource> downloadSources;
        public final ChunkIndex chunks;
        public final List<UpdateOnceRule> updateOnce;

        SyncInfo(List<String> sources, List<DownloadSource> downloadSources,
                 ChunkIndex chunks, List<UpdateOnceRule> updateOnce) {
            this.sources = Collections.unmodifiableList(sources);
            this.downloadSources = Collections.unmodifiableList(downloadSources);
            this.chunks = chunks;
            this.updateOnce = Collections.unmodifiableList(updateOnce);
        }

        static SyncInfo parse(Map<String, Object> root, List<FileEntry> files) {
            List<String> sources = new ArrayList<>();
            List<DownloadSource> downloads = new ArrayList<>();
            List<UpdateOnceRule> once = new ArrayList<>();
            ChunkIndex chunks = null;
            if (root == null) {
                return new SyncInfo(sources, downloads, null, once);
            }
            // 字段直接在清单顶层；旧包曾用 "Sync": { ... } 包裹，这里一并接受
            Map<String, Object> nested = Json.map(root.get("Sync"));
            List<Object> rawSources = Json.list(field(root, nested, "Sources"));
            if (rawSources != null) {
                for (Object item : rawSources) {
                    if (!(item instanceof String)) {
                        continue;
                    }
                    String url = ((String) item).trim();
                    if (url.isEmpty() || !isHttpUrl(url) || sources.contains(url)) {
                        continue;
                    }
                    sources.add(url);
                }
            }
            List<Object> rawDownloads = Json.list(field(root, nested, "DownloadSources"));
            if (rawDownloads != null) {
                for (Object item : rawDownloads) {
                    DownloadSource source = DownloadSource.parse(Json.map(item));
                    if (source != null && !downloads.contains(source)) {
                        downloads.add(source);
                    }
                }
            }
            Map<String, Object> rawChunks = Json.map(field(root, nested, "Chunks"));
            if (rawChunks != null) {
                Set<String> known = new HashSet<>();
                for (FileEntry item : files) {
                    known.add(item.path);
                }
                chunks = ChunkIndex.load(rawChunks, known);
            }
            List<Object> rawOnce = Json.list(field(root, nested, "UpdateOnce"));
            if (rawOnce != null) {
                for (Object item : rawOnce) {
                    UpdateOnceRule rule = UpdateOnceRule.parse(Json.map(item));
                    if (rule != null) {
                        once.add(rule);
                    }
                }
            }
            return new SyncInfo(sources, downloads, chunks, once);
        }

        /**
         * 取一个字段：清单顶层优先，其次旧的 `Sync` 包裹层。
         *
         * @param root 清单根对象
         * @param nested 旧的 Sync 对象，可为 null
         * @param key 字段名
         * @return 字段值；都没有时 null
         */
        private static Object field(Map<String, Object> root, Map<String, Object> nested, String key) {
            Object value = root.get(key);
            if (value != null) {
                return value;
            }
            return nested == null ? null : nested.get(key);
        }
    }

    /** 一条下载源：把 `from` 换成 `to`；`from` 为空表示由清单地址推出发布目录 */
    public static final class DownloadSource {
        public final String from;
        public final String to;

        DownloadSource(String from, String to) {
            this.from = from;
            this.to = to;
        }

        static DownloadSource parse(Map<String, Object> item) {
            if (item == null) {
                return null;
            }
            String to = normalizeBase(Json.string(item, "To", "to"));
            if (to.isEmpty() || !isHttpUrl(to)) {
                return null;
            }
            String from = normalizeBase(Json.string(item, "From", "from"));
            if (!from.isEmpty() && !isHttpUrl(from)) {
                return null;
            }
            return new DownloadSource(from, to);
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof DownloadSource)) {
                return false;
            }
            DownloadSource value = (DownloadSource) other;
            return from.equals(value.from) && to.equals(value.to);
        }

        @Override
        public int hashCode() {
            return (from + "\n" + to).hashCode();
        }
    }

    /** 一次更新条目的动作 */
    public enum OnceAction {
        /** 下载并写入文件；清单没有 Action 时按它处理 */
        ADD,
        /** 把客户端上的这个文件删掉，不下载 */
        DELETE;

        /**
         * 解析动作名称；空串按添加处理。
         *
         * @param value 清单里的 Action
         * @return 动作；不认识时 null，调用方丢弃这条规则
         */
        static OnceAction of(String value) {
            String text = value == null ? "" : value.trim();
            if (text.isEmpty() || "add".equalsIgnoreCase(text)) {
                return ADD;
            }
            if ("delete".equalsIgnoreCase(text)) {
                return DELETE;
            }
            return null;
        }

        /**
         * 是否删除条目。
         *
         * @return 删除时 true
         */
        public boolean isDelete() {
            return this == DELETE;
        }
    }

    /** 一条一次更新规则 */
    public static final class UpdateOnceRule {
        public final String file;
        public final int generation;
        public final boolean enabled;
        /** 动作：添加文件或删除文件 */
        public final OnceAction action;
        public final String url;
        public final String sha1;
        public final String sha256;
        public final boolean optional;
        /** 条目是压缩包：下载后解压到 path */
        public final boolean archive;
        /** 压缩包的解压目标目录，相对游戏目录 */
        public final String path;
        /** 解压前先删掉目标目录 */
        public final boolean over;

        UpdateOnceRule(String file, int generation, boolean enabled, OnceAction action, String url,
                       String sha1, String sha256, boolean optional, boolean archive, String path,
                       boolean over) {
            this.file = file == null ? "" : file.trim();
            this.generation = generation;
            this.enabled = enabled;
            this.action = action == null ? OnceAction.ADD : action;
            this.url = url == null ? "" : url.trim();
            this.sha1 = sha1 == null ? "" : sha1.trim();
            this.sha256 = sha256 == null ? "" : sha256.trim();
            this.optional = optional;
            this.archive = archive;
            this.path = path == null ? "" : path.trim();
            this.over = over;
        }

        static UpdateOnceRule parse(Map<String, Object> item) {
            if (item == null) {
                return null;
            }
            String file = Json.string(item, "File", "file", "Path", "path").trim();
            if (file.isEmpty()) {
                return null;
            }
            long generation = Json.number(item, "Generation", -1);
            if (generation <= 0 || generation > Integer.MAX_VALUE) {
                return null;
            }
            Object flag = item.get("Enabled");
            if (flag != null && !(flag instanceof Boolean)) {
                return null;
            }
            OnceAction action = OnceAction.of(Json.string(item, "Action", "action"));
            if (action == null) {
                return null;
            }
            String url = Json.string(item, "Url", "url").trim();
            String sha1 = Json.string(item, "Sha1", "sha1").trim();
            String sha256 = Json.string(item, "Sha256", "sha256").trim();
            boolean archive = Json.bool(item, "Archive");
            String path = Json.string(item, "Path", "path").trim();
            boolean over = Json.bool(item, "Over");
            // 删除条目只带路径；校验哈希可选，填了客户端只在内容匹配时删除
            if (!action.isDelete() && (url.isEmpty() || (sha1.isEmpty() && sha256.isEmpty()))) {
                return null;
            }
            // 压缩包条目必须有解压目标目录
            if (!action.isDelete() && archive && path.isEmpty()) {
                return null;
            }
            return new UpdateOnceRule(file, (int) generation,
                    flag == null || (Boolean) flag, action, url, sha1, sha256,
                    Json.bool(item, "Optional"), archive, path, over);
        }
    }

    /**
     * 基址补尾斜杠；非 http(s) 或空串原样返回。
     *
     * @param value 基址
     * @return 带尾斜杠的基址
     */
    private static String normalizeBase(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty() || !isHttpUrl(text)) {
            return text;
        }
        return text.endsWith("/") ? text : text + "/";
    }

    /**
     * 是否 http(s) 绝对地址。
     *
     * @param value 地址
     * @return 是 http(s) 时 true
     */
    private static boolean isHttpUrl(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
