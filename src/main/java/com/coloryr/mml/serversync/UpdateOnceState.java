package com.coloryr.mml.serversync;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一次更新的完成记录：规范化逻辑路径 → 已完成的最高轮次。
 *
 * 记录只增不减：玩家之后修改或删除该文件、普通更新与 `--force` 都不清除它，
 * 发布端提高轮次时才会重新处理这一个文件。文件里存的是小写路径键，
 * 写入用临时文件加原子替换，避免中途退出留下半份记录。
 */
final class UpdateOnceState {
    /** 状态文件名，放在状态目录下 */
    static final String FILE_NAME = "update-once-state.json";
    /** 文件格式版本；不认识时按「读不懂」处理，本轮暂缓一次更新 */
    private static final int VERSION = 1;

    /** 规范化路径 → 最高已完成轮次；按路径排序，便于人工核对 */
    private final Map<String, Integer> completed = new TreeMap<>();

    private UpdateOnceState() {}

    static UpdateOnceState empty() {
        return new UpdateOnceState();
    }

    /** 该路径已完成的最高轮次；没有记录时返回 0 */
    int completed(String rawPath) {
        Integer value = completed.get(Fs.pathKey(rawPath));
        return value == null ? 0 : value;
    }

    /** 记下该路径已完成到哪一轮；轮次比已有记录低时不回退 */
    void record(String rawPath, int generation) {
        String key = Fs.pathKey(rawPath);
        if (key.isEmpty() || generation <= 0) {
            return;
        }
        Integer old = completed.get(key);
        if (old != null && old >= generation) {
            return;
        }
        completed.put(key, generation);
    }

    int size() {
        return completed.size();
    }

    /**
     * 读状态目录里的完成记录。
     *
     * 文件不存在按空记录处理（首次使用一次更新）；内容读不懂、版本不认识、
     * 条目不是正整数一律返回 null，由调用方决定本轮暂不处理一次更新文件。
     *
     * - `stateDir`: 状态目录
     *
     * # 返回值
     *
     * 读到的记录；读不懂时返回 null
     */
    static UpdateOnceState load(Path stateDir) {
        Path file = stateDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return empty();
        }
        try {
            Map<String, Object> root = Json.map(Json.parse(Files.readAllBytes(file)));
            if (root == null || Json.number(root, "Version", -1) != VERSION) {
                return null;
            }
            UpdateOnceState out = empty();
            Map<String, Object> files = Json.map(root.get("Files"));
            if (files == null) {
                return out;
            }
            for (Map.Entry<String, Object> pair : files.entrySet()) {
                String key = Fs.pathKey(pair.getKey());
                if (key.isEmpty() || !(pair.getValue() instanceof Number)) {
                    return null;
                }
                long generation = ((Number) pair.getValue()).longValue();
                if (generation <= 0 || generation > Integer.MAX_VALUE) {
                    return null;
                }
                Integer old = out.completed.get(key);
                if (old == null || old.intValue() < (int) generation) {
                    out.completed.put(key, (int) generation);
                }
            }
            return out;
        } catch (IOException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * 写回完成记录；记录为空时删掉文件，不留下空壳。
     *
     * - `stateDir`: 状态目录
     */
    void save(Path stateDir) throws IOException {
        Files.createDirectories(stateDir);
        Path target = stateDir.resolve(FILE_NAME);
        if (completed.isEmpty()) {
            Files.deleteIfExists(target);
            return;
        }
        Path temp = stateDir.resolve(FILE_NAME + ".tmp");
        Files.write(temp, bytes());
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        Files.deleteIfExists(temp);
    }

    private byte[] bytes() {
        StringBuilder out = new StringBuilder();
        out.append("{\n");
        out.append("  \"Version\": ").append(VERSION).append(",\n");
        out.append("  \"Files\": {\n");
        int index = 0;
        for (Map.Entry<String, Integer> pair : completed.entrySet()) {
            out.append("    \"").append(escape(pair.getKey())).append("\": ")
                    .append(pair.getValue().intValue());
            out.append(++index < completed.size() ? ",\n" : "\n");
        }
        out.append("  }\n");
        out.append("}\n");
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }
}
