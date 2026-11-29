package com.coloryr.mml.serversync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 清单源的收集与定位。
 *
 * 候选源按三层合并，前面的优先：
 *
 * 1. 显式来源：{@code --source}、{@code -Dmml.serverSync.sources} 与环境变量
 *    {@code MML_SERVER_SYNC_SOURCES}，由 {@link Runner} 与 {@link Agent} 汇总进
 *    {@link Options#sources}
 * 2. 源列表文件：与自更新索引放在同样的目录，文件名 {@link #FILE_NAME}，一行一个清单地址，
 *    {@code #} 开头为注释；与自更新索引只取第一条不同，这里多行全部生效
 * 3. {@code --manifest} 或 javaagent 参数里的地址，作为最后的默认源
 *
 * 顺序只由配置决定，唯一例外是「失败记录」（{@link #FAIL_FILE}）：某个源在 {@link #FAIL_TTL_MS}
 * 内失败过，本轮就降到候选末尾，免得每次启动都先在一个不通的源上白等一轮超时。
 * 只降级、不提升 —— 修好的源还在原位，配置顺序仍然是主要依据。
 */
final class Sources {
    /** 源列表文件名，与自更新索引一样放在 jar 同目录 */
    static final String FILE_NAME = "mml-server-sync-sources.txt";
    /** 失败记录，位于状态目录；一行一条「时间戳 地址」 */
    static final String FAIL_FILE = "failed-sources.txt";
    /** 失败记录的保鲜期，过了就重新按配置顺序尝试 */
    static final long FAIL_TTL_MS = 30 * 60 * 1000L;

    private Sources() {}

    /**
     * 合并出本轮要尝试的清单源。
     *
     * - `options`: 本次选项
     *
     * # 返回值
     *
     * 去重后的候选源，顺序即尝试顺序；一项都没有时返回空列表
     */
    static List<String> resolve(Options options) {
        List<String> out = new ArrayList<>();
        if (options.sources != null) {
            for (String value : options.sources) {
                addAll(out, split(value));
            }
        }
        if (!options.noSourcesFile) {
            Path file = file(options);
            if (file != null) {
                try {
                    List<String> lines = parse(Files.readAllBytes(file));
                    if (!lines.isEmpty()) {
                        Log.info(Text.of(Msg.SOURCES_FILE_LOADED, file, lines.size()));
                    }
                    for (String line : lines) {
                        add(out, line);
                    }
                } catch (IOException e) {
                    Log.info(Text.of(Msg.SOURCES_FILE_UNREADABLE, file, reason(e)));
                } catch (RuntimeException e) {
                    Log.info(Text.of(Msg.SOURCES_FILE_UNREADABLE, file, reason(e)));
                }
            }
        }
        add(out, options.manifest);
        return demoteFailed(options, out);
    }

    /**
     * 把最近失败过的源挪到末尾。
     *
     * 相对顺序保持原样：没失败过的源按配置顺序，失败过的一批按配置顺序排在后面。
     *
     * - `options`: 本次选项
     * - `candidates`: 按配置顺序排好的候选源
     *
     * # 返回值
     *
     * 调整后的候选源
     */
    private static List<String> demoteFailed(Options options, List<String> candidates) {
        if (candidates.size() < 2) {
            return candidates;
        }
        Map<String, Long> failed = failures(options);
        if (failed.isEmpty()) {
            return candidates;
        }
        List<String> fresh = new ArrayList<>();
        List<String> stale = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String url : candidates) {
            Long at = failed.get(url);
            if (at != null && now - at < FAIL_TTL_MS) {
                Log.info(Text.of(Msg.SOURCE_DEMOTED, url, (now - at) / 1000L));
                stale.add(url);
            } else {
                fresh.add(url);
            }
        }
        if (stale.isEmpty()) {
            return candidates;
        }
        fresh.addAll(stale);
        return fresh;
    }

    /**
     * 记下这个源刚才失败了，本轮之后的启动先试别的源。
     *
     * 记录写不进去只打一行日志：降级是优化，不是同步的前置条件。
     *
     * - `options`: 本次选项
     * - `url`: 失败的清单地址
     */
    static void failed(Options options, String url) {
        if (url == null || url.trim().isEmpty()) {
            return;
        }
        Map<String, Long> map = failures(options);
        map.put(url.trim(), System.currentTimeMillis());
        write(options, map);
    }

    /**
     * 这个源刚才通了，清掉它的失败记录。
     *
     * - `options`: 本次选项
     * - `url`: 命中的清单地址
     */
    static void reachable(Options options, String url) {
        if (url == null || url.trim().isEmpty()) {
            return;
        }
        Map<String, Long> map = failures(options);
        if (map.remove(url.trim()) != null) {
            write(options, map);
        }
    }

    /** 读失败记录，一行一条「时间戳 地址」；坏行跳过 */
    private static Map<String, Long> failures(Options options) {
        Map<String, Long> out = new LinkedHashMap<>();
        Path file = failFile(options);
        if (file == null || !Files.isRegularFile(file)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String value = line.trim();
                int space = value.indexOf(' ');
                if (space <= 0) {
                    continue;
                }
                try {
                    out.put(value.substring(space + 1).trim(),
                            Long.parseLong(value.substring(0, space).trim()));
                } catch (NumberFormatException ignored) {
                    // 时间戳坏掉就丢掉这一条，不影响其它源
                }
            }
        } catch (IOException ignored) {
            // 记录读不了按没有记录处理
        } catch (RuntimeException ignored) {
            // 同上
        }
        return out;
    }

    private static void write(Options options, Map<String, Long> map) {
        Path file = failFile(options);
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            if (map.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            StringBuilder text = new StringBuilder();
            for (Map.Entry<String, Long> entry : map.entrySet()) {
                text.append(entry.getValue()).append(' ').append(entry.getKey())
                        .append(System.lineSeparator());
            }
            Files.write(file, text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.info(Text.of(Msg.SOURCES_FAILURE_RECORD_UNWRITABLE, file, reason(e)));
        } catch (RuntimeException e) {
            Log.info(Text.of(Msg.SOURCES_FAILURE_RECORD_UNWRITABLE, file, reason(e)));
        }
    }

    /**
     * 逐行解析源列表内容。
     *
     * 编码 UTF-8，CRLF 与 LF 都算换行；每行去掉首尾空白，空行与 {@code #} 开头的行跳过；
     * 同一地址只保留第一次出现。
     *
     * - `data`: 文件内容
     *
     * # 返回值
     *
     * 地址列表，可能为空
     */
    static List<String> parse(byte[] data) {
        List<String> out = new ArrayList<>();
        if (data == null || data.length == 0) {
            return out;
        }
        String text = new String(data, StandardCharsets.UTF_8);
        if (!text.isEmpty() && text.charAt(0) == 0xFEFF) {
            text = text.substring(1);
        }
        for (String line : text.split("\r?\n")) {
            String value = line.trim();
            if (value.isEmpty() || value.startsWith("#")) {
                continue;
            }
            add(out, value);
        }
        return out;
    }

    /**
     * 定位源列表文件。
     *
     * 显式指定 {@code --sources-file} 时直接用它，不校验存在性；否则按
     * {@link Updater#configDirs()} 的顺序找第一个含有 {@link #FILE_NAME} 的目录，
     * 与自更新索引共用同一套查找位置。
     *
     * - `options`: 本次选项
     *
     * # 返回值
     *
     * 源列表文件；没配置也没找到时返回 null
     */
    static Path file(Options options) {
        if (options.sourcesFile != null) {
            return options.sourcesFile.toAbsolutePath().normalize();
        }
        for (Path dir : Updater.configDirs()) {
            Path candidate = dir.resolve(FILE_NAME);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 是否配了任何清单源。
     *
     * 与 {@link #resolve} 的区别：不整理顺序、不读失败记录、也不打日志，
     * 供 {@link Runner} 在 {@code --manifest} 缺省时判断还能不能跑。
     *
     * - `options`: 本次选项
     *
     * # 返回值
     *
     * 显式源、可读的源列表文件、{@code --manifest} 三者任一有地址时返回 true
     */
    static boolean configured(Options options) {
        if (options.manifest != null && !options.manifest.trim().isEmpty()) {
            return true;
        }
        if (options.sources != null) {
            for (String value : options.sources) {
                if (!split(value).isEmpty()) {
                    return true;
                }
            }
        }
        if (!options.noSourcesFile) {
            Path file = file(options);
            if (file != null) {
                try {
                    if (!parse(Files.readAllBytes(file)).isEmpty()) {
                        return true;
                    }
                } catch (IOException ignored) {
                    // 读不了按未配置处理，交给调用方报缺少参数
                } catch (RuntimeException ignored) {
                    // 同上
                }
            }
        }
        return false;
    }

    private static Path failFile(Options options) {
        if (options.stateDir == null) {
            return null;
        }
        return options.stateDir.resolve(FAIL_FILE);
    }

    /** 逗号或分号分隔的多个地址 */
    private static List<String> split(String value) {
        List<String> out = new ArrayList<>();
        if (value == null) {
            return out;
        }
        for (String part : value.split("[,;]")) {
            String item = part.trim();
            if (!item.isEmpty()) {
                out.add(item);
            }
        }
        return out;
    }

    private static void addAll(List<String> target, List<String> values) {
        for (String value : values) {
            add(target, value);
        }
    }

    /** 去掉首尾空白后加入，重复项只保留第一次出现 */
    private static void add(List<String> target, String value) {
        if (value == null) {
            return;
        }
        String text = value.trim();
        if (text.isEmpty() || target.contains(text)) {
            return;
        }
        target.add(text);
    }

    private static String reason(Throwable e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty() ? e.toString() : message.trim();
    }
}
