package com.coloryr.mml.serversync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 资源镜像的收集与定位。
 *
 * 清单里的下载地址是绝对地址，指向发布端的某个目录。国内常有同一份内容的副本，
 * 目录结构完全一致；把副本配成镜像，客户端就会先从副本取文件，副本取不到再回落到清单里的地址。
 *
 * 一条镜像有两种写法：
 *
 * - `新基址`：只给地址。发布基址由本轮清单地址推出（清单地址去掉最后一段），
 *   清单与文件放在一起时用这种写法
 * - `原基址=新基址`：把清单地址里以「原基址」开头的部分换掉。清单地址与文件地址
 *   不在同一个站点时用这种写法，例如清单走国内镜像、文件仍写在主站绝对地址
 *
 * 候选镜像按两层合并，前面的优先：
 *
 * 1. 显式来源：{@code --mirror}、{@code -Dmml.serverSync.mirrors} 与环境变量
 *    {@code MML_SERVER_SYNC_MIRRORS}，由 {@link Runner} 与 {@link Agent} 汇总进
 *    {@link Options#mirrors}
 * 2. 镜像列表文件：与自更新索引放在同样的目录，文件名 {@link #FILE_NAME}，一行一条
 *
 * 与清单源不同，镜像没有失败记录：单个文件的 4xx 只代表这一个文件不可用
 * （例如国内站点对大文件要求登录），不代表整个镜像坏了。
 */
final class Mirrors {
    /** 镜像列表文件名，与自更新索引一样放在 jar 同目录 */
    static final String FILE_NAME = "mml-server-sync-mirrors.txt";

    private Mirrors() {}

    /** 一条镜像：把 `from` 换成 `to`；`from` 为空表示发布基址由清单地址推出 */
    static final class Mirror {
        final String from;
        final String to;

        Mirror(String from, String to) {
            this.from = from;
            this.to = to;
        }
    }

    /**
     * 合并出本轮要尝试的资源镜像。
     *
     * - `options`: 本次选项
     *
     * # 返回值
     *
     * 去重后的镜像列表，顺序即尝试顺序；一项都没有时返回空列表
     */
    static List<Mirror> resolve(Options options) {
        List<Mirror> out = new ArrayList<>();
        if (options.mirrors != null) {
            for (String value : options.mirrors) {
                addAll(out, split(value));
            }
        }
        if (!options.noMirrorsFile) {
            Path file = file(options);
            if (file != null) {
                try {
                    List<Mirror> lines = parse(Files.readAllBytes(file));
                    if (!lines.isEmpty()) {
                        Log.info(Text.of(Msg.MIRROR_LIST_LOADED, file, lines.size()));
                    }
                    for (Mirror line : lines) {
                        add(out, line);
                    }
                } catch (IOException e) {
                    Log.info(Text.of(Msg.MIRROR_LIST_UNREADABLE, file, reason(e)));
                } catch (RuntimeException e) {
                    Log.info(Text.of(Msg.MIRROR_LIST_UNREADABLE, file, reason(e)));
                }
            }
        }
        return out;
    }

    /**
     * 逐行解析镜像列表内容。
     *
     * 编码 UTF-8，CRLF 与 LF 都算换行；每行去掉首尾空白，空行与 {@code #} 开头的行跳过；
     * 同一写法只保留第一次出现。
     *
     * - `data`: 文件内容
     *
     * # 返回值
     *
     * 镜像列表，可能为空
     */
    static List<Mirror> parse(byte[] data) {
        List<Mirror> out = new ArrayList<>();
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
            add(out, of(value));
        }
        return out;
    }

    /**
     * 定位镜像列表文件。
     *
     * 显式指定 {@code --mirrors-file} 时直接用它，不校验存在性；否则按
     * {@link Updater#configDirs()} 的顺序找第一个含有 {@link #FILE_NAME} 的目录，
     * 与自更新索引、清单源共用同一套查找位置。
     *
     * - `options`: 本次选项
     *
     * # 返回值
     *
     * 镜像列表文件；没配置也没找到时返回 null
     */
    static Path file(Options options) {
        if (options.mirrorsFile != null) {
            return options.mirrorsFile.toAbsolutePath().normalize();
        }
        for (Path dir : Updater.configDirs()) {
            Path candidate = dir.resolve(FILE_NAME);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 解析一条写法：`新基址` 或 `原基址=新基址`；不合格时返回 null */
    private static Mirror of(String value) {
        String text = value.trim();
        if (text.isEmpty()) {
            return null;
        }
        int eq = text.indexOf('=');
        if (eq < 0) {
            return new Mirror("", slash(text));
        }
        String from = slash(text.substring(0, eq).trim());
        String to = slash(text.substring(eq + 1).trim());
        if (to.isEmpty()) {
            return null;
        }
        return new Mirror(from, to);
    }

    /** 补尾斜杠：基址当作目录用，拼相对路径时少一个斜杠就少一层 */
    private static String slash(String value) {
        if (value.isEmpty() || value.endsWith("/")) {
            return value;
        }
        return value + "/";
    }

    /** 逗号或分号分隔的多条镜像 */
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

    private static void addAll(List<Mirror> target, List<String> values) {
        for (String value : values) {
            add(target, of(value));
        }
    }

    /** 去掉首尾空白后加入，重复项只保留第一次出现 */
    private static void add(List<Mirror> target, Mirror mirror) {
        if (mirror == null || mirror.to.isEmpty()) {
            return;
        }
        for (Mirror item : target) {
            if (item.from.equals(mirror.from) && item.to.equals(mirror.to)) {
                return;
            }
        }
        target.add(mirror);
    }

    private static String reason(Throwable e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty() ? e.toString() : message.trim();
    }
}
