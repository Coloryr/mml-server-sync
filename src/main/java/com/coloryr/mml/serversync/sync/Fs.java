package com.coloryr.mml.serversync.sync;

import java.io.IOException;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.coloryr.mml.serversync.util.Cancels;
import com.coloryr.mml.serversync.util.Msg;
import com.coloryr.mml.serversync.util.Text;

/** 清单路径、删除与 zip 解压的安全工具。 */
public final class Fs {
    /** 回收站不可用（headless、JDK 8、系统不支持）时置位，之后不再尝试 */
    private static volatile boolean trashUnavailable;

    private Fs() {}

    /**
     * 把清单路径规范成相对路径。
     *
     * @param raw 清单路径
     * @return 规范化后的相对路径
     * @throws IOException 路径为空、为绝对路径或包含 .. 时
     */
    public static Path normalizeRelative(String raw) throws IOException {
        String value = raw == null ? "" : raw.trim().replace('\\', '/');
        if (value.isEmpty()) {
            throw new IOException(Text.of(Msg.THE_MANIFEST_CONTAINS_AN_EMPTY_PATH));
        }
        if (value.startsWith("/") || value.matches("^[A-Za-z]:.*")) {
            throw new IOException(Text.of(Msg.MANIFEST_PATH_MUST_NOT_BE_ABSOLUTE) + raw);
        }
        List<String> parts = new ArrayList<>();
        for (String part : value.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                throw new IOException(Text.of(Msg.MANIFEST_PATH_MUST_NOT_CONTAIN) + raw);
            }
            parts.add(part);
        }
        if (parts.isEmpty()) {
            throw new IOException(Text.of(Msg.MANIFEST_PATH_IS_EMPTY) + raw);
        }
        Path out = null;
        for (String part : parts) {
            out = out == null ? Paths.get(part) : out.resolve(part);
        }
        return out;
    }

    /**
     * 是不是 D:\x / D:/x 这种带盘符的 Windows 路径。
     *
     * @param value 路径
     * @return 带盘符且用 / 或 \ 分隔时 true
     */
    public static boolean isWindowsPath(String value) {
        if (value == null || value.length() < 3 || value.charAt(1) != ':') {
            return false;
        }
        char separator = value.charAt(2);
        if (separator != '\\' && separator != '/') {
            return false;
        }
        char drive = value.charAt(0);
        return (drive >= 'a' && drive <= 'z') || (drive >= 'A' && drive <= 'Z');
    }

    /**
     * 是不是带协议的地址，如 https: / file:。
     *
     * @param value 地址
     * @return 以 scheme: 开头时 true
     */
    public static boolean hasScheme(String value) {
        return value != null && value.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*");
    }

    /**
     * 把清单路径解析到根目录下，拒绝越界。
     *
     * @param root 根目录
     * @param raw 清单路径
     * @return 本地绝对路径
     * @throws IOException 路径非法或越界时
     */
    public static Path resolveSafe(Path root, String raw) throws IOException {
        Path base = root.toAbsolutePath().normalize();
        Path rel = normalizeRelative(raw);
        Path target = base.resolve(rel).normalize();
        if (!target.startsWith(base) || target.equals(base)) {
            throw new IOException(Text.of(Msg.PATH_ESCAPES_THE_TARGET_DIRECTORY) + raw);
        }
        return target;
    }

    /**
     * 路径比较用的规范键：统一分隔符、折叠大小写、去掉 `./` 与空段。
     *
     * 只用于比较，不用于落盘：返回的是小写键，在区分大小写的文件系统上不能直接解析。
     *
     * @return 规范键；路径无效或越界时返回空串
     */
    public static String pathKey(String raw) {
        String value = raw == null ? "" : raw.trim().replace('\\', '/');
        if (value.isEmpty() || value.startsWith("/")
                || (value.length() >= 2 && value.charAt(1) == ':'
                && Character.isLetter(value.charAt(0)))) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (String part : value.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                return "";
            }
            if (out.length() > 0) {
                out.append('/');
            }
            out.append(part);
        }
        return out.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * 只删指定文件。
     *
     * @param file 目标文件
     */
    public static void deleteFile(Path file) throws IOException {
        Files.deleteIfExists(file);
    }

    /**
     * 删除文件或目录：优先移入回收站，系统不支持时退回直接删除。
     *
     * 与 MML 的 `move_to_trash` 对齐：删除条目、`Over` 覆盖前的旧目录都走这里，
     * 误删还能从回收站捞回来。
     *
     * @param target 目标文件或目录
     * @throws IOException 删除失败时
     */
    public static void deleteToTrash(Path target) throws IOException {
        if (!Files.exists(target)) {
            return;
        }
        if (moveToTrash(target)) {
            return;
        }
        if (Files.isDirectory(target)) {
            deleteDirectory(target);
        } else {
            Files.deleteIfExists(target);
        }
    }

    /**
     * 尝试把文件或目录移入系统回收站。
     *
     * Java 9+ 的 `Desktop.moveToTrash` 反射调用：编译目标是 Java 8，不能直接引用；
     * 没有图形环境、系统不支持（如多数 Linux 桌面）或调用失败时返回 false，
     * 由调用方退回直接删除。结果按进程缓存，失败后不再反复尝试。
     *
     * @param target 目标文件或目录
     * @return 真的移入回收站时 true
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean moveToTrash(Path target) {
        if (trashUnavailable || !Files.exists(target)) {
            return false;
        }
        try {
            Class<?> desktopClass = Class.forName("java.awt.Desktop");
            Object desktop = desktopClass.getMethod("getDesktop").invoke(null);
            if (desktop == null) {
                trashUnavailable = true;
                return false;
            }
            Class<?> actionClass = Class.forName("java.awt.Desktop$Action");
            Object action = Enum.valueOf((Class<Enum>) actionClass, "MOVE_TO_TRASH");
            Object supported = desktopClass.getMethod("isSupported", actionClass)
                    .invoke(desktop, action);
            if (!Boolean.TRUE.equals(supported)) {
                trashUnavailable = true;
                return false;
            }
            Object result = desktopClass.getMethod("moveToTrash", java.io.File.class)
                    .invoke(desktop, target.toFile());
            if (Boolean.TRUE.equals(result)) {
                return true;
            }
            trashUnavailable = true;
            return false;
        } catch (Throwable e) {
            // 无图形环境（headless）、安卓启动器的 AWT 未就绪、JDK 8 没有这个方法
            trashUnavailable = true;
            return false;
        }
    }

    /**
     * 删除目录及其中所有文件。
     *
     * @param dir 目录
     */
    public static void deleteDirectory(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 删除目录，但跳过 `keep` 判定为真的文件；目录里还有被保护文件时保留该目录。
     *
     * @param dir 要清理的目录
     * @param root 游戏目录，用于算出相对路径交给 `keep`
     * @param keep 入参是相对 `root` 的路径键，返回 true 表示保留
     * @return 被保留的文件数
     */
    public static int deleteDirectory(Path dir, Path root, Predicate<String> keep) throws IOException {
        if (!Files.exists(dir)) {
            return 0;
        }
        Path base = root.toAbsolutePath().normalize();
        final int[] kept = {0};
        Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                String key = pathKey(base.relativize(file.toAbsolutePath().normalize()).toString());
                if (!key.isEmpty() && keep.test(key)) {
                    kept[0]++;
                    return FileVisitResult.CONTINUE;
                }
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path directory, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                try (Stream<Path> children = Files.list(directory)) {
                    if (children.findAny().isPresent()) {
                        // 还有被保护的文件：目录必须留下
                        return FileVisitResult.CONTINUE;
                    }
                }
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
        return kept[0];
    }

    /**
     * 压缩包里没有任何文件；用于「空包 + Over=true = 删除目录」的显式删除。
     *
     * @param archive 压缩包
     * @return 没有任何文件条目时 true；打不开或格式不支持时按有内容处理
     */
    public static boolean isEmptyArchive(Path archive) {
        try {
            if (isZip(archive)) {
                return isEmptyZip(archive);
            }
            if (isTar(archive)) {
                return isEmptyTar(archive);
            }
        } catch (IOException | RuntimeException ignored) {
            // 打不开时按有内容处理，交给正常解压报错
        }
        return false;
    }

    /**
     * zip 里没有任何文件或目录条目；用于「空包 + Over=true = 删除目录」的显式删除
     *
     * @param zip 压缩包
     * @return 没有任何条目时 true
     */
    public static boolean isEmptyZip(Path zip) throws IOException {
        try (ZipFile file = new ZipFile(zip.toFile(), StandardCharsets.UTF_8)) {
            return !file.entries().hasMoreElements();
        }
    }

    /**
     * 按扩展名解压：zip / jar、tar、tar.gz / tgz。
     *
     * 其它格式（tar.xz、7z 等）直接报错：本工具不引第三方依赖，x z / 7z 解不开。
     *
     * @param archive 压缩包
     * @param target 解压目录
     * @param base 是否基础包（需要额外元数据保护）
     * @param skip 条目名过滤；为 null 表示全部解压
     * @throws IOException 格式不支持或解压失败时
     */
    public static void extractArchive(Path archive, Path target, boolean base, Predicate<String> skip)
            throws IOException {
        if (isZip(archive)) {
            extractZip(archive, target, base, skip);
            return;
        }
        if (isTar(archive)) {
            extractTar(archive, target, base, skip, isGzipTar(archive));
            return;
        }
        throw new IOException(Text.of(Msg.ONLY_ZIP_ARCHIVES_ARE_SUPPORTED) + archive.getFileName());
    }

    /**
     * 是否 zip 格式（按扩展名）。
     *
     * @param archive 压缩包
     * @return zip / jar 时 true
     */
    private static boolean isZip(Path archive) {
        String name = archive.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".zip") || name.endsWith(".jar");
    }

    /**
     * 是否 tar 格式（按扩展名），含 gzip 压缩的 tar。
     *
     * @param archive 压缩包
     * @return tar / tar.gz / tgz 时 true
     */
    private static boolean isTar(Path archive) {
        String name = archive.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".tar") || name.endsWith(".tar.gz") || name.endsWith(".tgz");
    }

    /**
     * 是否 gzip 压缩的 tar。
     *
     * @param archive 压缩包
     * @return tar.gz / tgz 时 true
     */
    private static boolean isGzipTar(Path archive) {
        String name = archive.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".tar.gz") || name.endsWith(".tgz");
    }

    /**
     * 解压 zip。
     *
     * @param zip 压缩包
     * @param target 解压目录
     * @param base 是否基础包（需要额外元数据保护）
     */
    public static void extractZip(Path zip, Path target, boolean base) throws IOException {
        extractZip(zip, target, base, null);
    }

    /**
     * 解压 zip；`skip` 判定为真的条目不解压（仍做越界校验），用于让屏蔽规则盖住归档内容。
     *
     * @param skip 入参是压缩包内的条目名；为 null 表示全部解压
     */
    public static void extractZip(Path zip, Path target, boolean base, Predicate<String> skip)
            throws IOException {
        if (!zip.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
            throw new IOException(Text.of(Msg.ONLY_ZIP_ARCHIVES_ARE_SUPPORTED) + zip);
        }
        List<ZipEntry> entries = new ArrayList<>();
        try (ZipFile file = new ZipFile(zip.toFile(), StandardCharsets.UTF_8)) {
            Enumeration<? extends ZipEntry> enumeration = file.entries();
            while (enumeration.hasMoreElements()) {
                entries.add(enumeration.nextElement());
            }
            for (ZipEntry entry : entries) {
                String name = entry.getName();
                if (name == null || name.trim().isEmpty()) {
                    continue;
                }
                resolveSafe(target, name);
                if (base) {
                    checkBaseEntry(name);
                }
            }
            for (ZipEntry entry : entries) {
                Cancels.check();
                String name = entry.getName();
                if (name == null || name.trim().isEmpty()) {
                    continue;
                }
                Path out = resolveSafe(target, name);
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                    continue;
                }
                if (skip != null && skip.test(name)) {
                    continue;
                }
                Files.createDirectories(out.getParent());
                try (InputStream input = file.getInputStream(entry);
                     OutputStream output = Files.newOutputStream(out, StandardOpenOption.CREATE,
                             StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        output.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    /**
     * 解压 tar / tar.gz。
     *
     * 先扫一遍条目名校验越界与基础包元数据，再真正解压：与 zip 分支一样，半路失败不留半套文件。
     * 只处理普通文件与目录；符号链接、硬链接、设备文件一律跳过（不跟随）。
     *
     * @param archive 压缩包
     * @param target 解压目录
     * @param base 是否基础包
     * @param skip 条目名过滤；为 null 表示全部解压
     * @param gzip 是否 gzip 压缩
     * @throws IOException 解压失败时
     */
    private static void extractTar(Path archive, Path target, boolean base, Predicate<String> skip,
                                   boolean gzip) throws IOException {
        // 第一遍：只校验名字，避免解到一半才发现越界
        walkTar(archive, gzip, (name, type, size, input) -> {
            resolveSafe(target, name);
            if (base) {
                checkBaseEntry(name);
            }
        });
        // 第二遍：真正写盘
        walkTar(archive, gzip, (name, type, size, input) -> {
            if (type == '0' || type == 0 || type == '7') {
                Path out = resolveSafe(target, name);
                if (skip != null && skip.test(name)) {
                    return;
                }
                Cancels.check();
                Files.createDirectories(out.getParent());
                try (OutputStream output = Files.newOutputStream(out, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    copyExactly(input, output, size);
                }
            } else if (type == '5') {
                Files.createDirectories(resolveSafe(target, name));
            }
        });
    }

    /**
     * tar 条目访问器。
     */
    private interface TarVisitor {
        /**
         * 访问一个条目；需要自己读走该条目的数据（没读完由调用方跳过剩余部分）。
         *
         * @param name 条目名
         * @param type 类型标志
         * @param size 数据长度
         * @param input 数据流
         * @throws IOException 读失败时
         */
        void visit(String name, char type, long size, InputStream input) throws IOException;
    }

    /**
     * 顺序遍历 tar 条目：处理 GNU 长文件名，跳过 pax 与链接类条目。
     *
     * @param archive 压缩包
     * @param gzip 是否 gzip 压缩
     * @param visitor 访问器
     * @throws IOException 读失败时
     */
    private static void walkTar(Path archive, boolean gzip, TarVisitor visitor) throws IOException {
        try (InputStream file = Files.newInputStream(archive)) {
            CountingInput input = new CountingInput(
                    gzip ? new GZIPInputStream(file, 64 * 1024) : file);
            byte[] header = new byte[512];
            String longName = null;
            while (true) {
                int read = readFully(input, header);
                if (read == 0 || read < header.length || isZeroBlock(header)) {
                    return;
                }
                String name = tarName(header);
                long size = tarSize(header);
                char type = (char) (header[156] & 0xFF);
                long before = input.count;
                if (type == 'L') {
                    // GNU 长文件名：数据就是下一个条目的名字
                    longName = readText(input, size);
                } else if (type != 'x' && type != 'g') {
                    String entryName = cleanTarName(longName == null ? name : longName);
                    longName = null;
                    if (!entryName.isEmpty() && (type == '0' || type == 0 || type == '7'
                            || type == '5' || type == '2' || type == '1')) {
                        visitor.visit(entryName, type, size, input);
                    }
                }
                // 访问器没读走的部分由这里跳过，再加上条目数据的 512 字节对齐
                long consumed = input.count - before;
                skipBytes(input, Math.max(0L, size - consumed) + padding(size));
            }
        }
    }

    /** 带计数的输入流：遍历 tar 时据此判断访问器读走了多少 */
    private static final class CountingInput extends FilterInputStream {
        long count;

        CountingInput(InputStream input) {
            super(input);
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) {
                count++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count += read;
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            long skipped = super.skip(count);
            this.count += skipped;
            return skipped;
        }
    }

    /**
     * 清理 tar 条目名：去掉 `./` 前缀与结尾斜杠。
     *
     * bsdtar / GNU tar 常写成 `./config/a.cfg` 或目录 `./`；直接交给
     * {@link #resolveSafe} 会被判成空路径。
     *
     * @param raw 头里的原始名字
     * @return 可直接解析的相对路径；整条是根目录时为空串
     */
    private static String cleanTarName(String raw) {
        String name = raw == null ? "" : raw.replace('\\', '/').trim();
        while (name.startsWith("./")) {
            name = name.substring(2);
        }
        while (name.endsWith("/")) {
            name = name.substring(0, name.length() - 1);
        }
        return ".".equals(name) ? "" : name;
    }

    /**
     * 条目数据的 512 字节对齐填充。
     *
     * @param size 数据长度
     * @return 需要补齐的字节数
     */
    private static long padding(long size) {
        return (512 - (size % 512)) % 512;
    }

    /**
     * 读满一个缓冲区。
     *
     * @param input 数据流
     * @param buffer 缓冲区
     * @return 实际读到的字节数；0 表示流已结束
     */
    private static int readFully(InputStream input, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = input.read(buffer, offset, buffer.length - offset);
            if (read < 0) {
                break;
            }
            offset += read;
        }
        return offset;
    }

    /**
     * 是否全零块（tar 结束标记）。
     *
     * @param block 512 字节块
     * @return 全零时 true
     */
    private static boolean isZeroBlock(byte[] block) {
        for (byte value : block) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 读 tar 头里的条目名：ustar 前缀 + 名字。
     *
     * @param header 512 字节头
     * @return 条目名
     */
    private static String tarName(byte[] header) {
        String name = text(header, 0, 100);
        boolean ustar = header[257] == 'u' && header[258] == 's' && header[259] == 't'
                && header[260] == 'a' && header[261] == 'r';
        if (ustar) {
            String prefix = text(header, 345, 155);
            if (!prefix.isEmpty()) {
                return prefix + "/" + name;
            }
        }
        return name;
    }

    /**
     * 读 tar 头里的数据长度：八进制，或高位置位的 base-256。
     *
     * @param header 512 字节头
     * @return 数据长度
     * @throws IOException 字段不合法时
     */
    private static long tarSize(byte[] header) throws IOException {
        if ((header[124] & 0x80) != 0) {
            long value = header[124] & 0x7F;
            for (int i = 125; i < 136; i++) {
                value = (value << 8) | (header[i] & 0xFF);
            }
            return value;
        }
        String text = text(header, 124, 12);
        if (text.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(text, 8);
        } catch (NumberFormatException e) {
            throw new IOException(Text.of(Msg.UNSUPPORTED_ARCHIVE_FORMAT) + text);
        }
    }

    /**
     * 读固定长度的 NUL 结尾文本。
     *
     * @param header 头
     * @param offset 起始
     * @param length 最大长度
     * @return 去掉首尾空白与 NUL 的文本
     */
    private static String text(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).trim();
    }

    /**
     * 读一段文本数据（GNU 长文件名）。
     *
     * @param input 数据流
     * @param size 长度
     * @return 文本
     */
    private static String readText(InputStream input, long size) throws IOException {
        byte[] data = new byte[(int) Math.min(size, 8192L)];
        int offset = 0;
        while (offset < data.length) {
            int read = input.read(data, offset, data.length - offset);
            if (read < 0) {
                break;
            }
            offset += read;
        }
        skipBytes(input, size - offset);
        return new String(data, 0, offset, StandardCharsets.UTF_8).trim();
    }

    /**
     * 跳过指定字节数。
     *
     * @param input 数据流
     * @param count 字节数
     */
    private static void skipBytes(InputStream input, long count) throws IOException {
        long remaining = count;
        byte[] buffer = new byte[8 * 1024];
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) {
                return;
            }
            remaining -= read;
        }
    }

    /**
     * 精确复制指定字节数。
     *
     * @param input 数据流
     * @param output 输出流
     * @param count 字节数
     */
    private static void copyExactly(InputStream input, OutputStream output, long count)
            throws IOException {
        long remaining = count;
        byte[] buffer = new byte[64 * 1024];
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) {
                throw new IOException(Text.of(Msg.ARCHIVE_TRUNCATED));
            }
            output.write(buffer, 0, read);
            remaining -= read;
        }
    }

    /**
     * tar 里没有任何普通文件（只有目录/扩展头）。
     *
     * @param archive 压缩包
     * @return 没有文件时 true
     */
    private static boolean isEmptyTar(Path archive) throws IOException {
        final boolean[] empty = {true};
        walkTar(archive, isGzipTar(archive), (name, type, size, input) -> {
            if (type == '0' || type == 0 || type == '7') {
                empty[0] = false;
            }
        });
        return empty[0];
    }

    /**
     * 基础包不允许覆盖启动器元数据与 server.json。
     *
     * @param raw 压缩包条目名
     */
    private static void checkBaseEntry(String raw) throws IOException {
        String value = raw.replace('\\', '/').replaceAll("^/+", "");
        String[] parts = value.split("/", -1);
        String first = parts.length > 0 ? parts[0].toLowerCase(Locale.ROOT) : "";
        if (first.equals("game.json") || first.equals("icon.png")
                || first.equals("server.json") || first.equals("server.json.sha1")
                || first.equals("server.json.old") || first.equals("server_instance_ids.json")) {
            throw new IOException(Text.of(Msg.THE_BASE_PACK_MUST_NOT_OVERWRITE_LAUNCHER_METADATA) + raw);
        }
        if (first.equals(".minecraft") && parts.length > 1) {
            String second = parts[1].toLowerCase(Locale.ROOT);
            if (second.equals("server.json") || second.equals("server.json.sha1")
                    || second.equals("server.json.old")
                    || second.equals("server_instance_ids.json")) {
                throw new IOException(Text.of(Msg.THE_BASE_PACK_MUST_NOT_OVERWRITE_THE_SERVER_MANIFEST) + raw);
            }
        }
    }

    /**
     * dir 是否在 ancestor 之下（不含 ancestor 本身）。
     *
     * @param dir 子路径
     * @param ancestor 祖先路径
     * @return 在之下时 true
     */
    public static boolean under(String dir, String ancestor) {
        return dir.startsWith(ancestor) && dir.length() > ancestor.length()
                && dir.charAt(ancestor.length()) == '/';
    }

    /**
     * 复制文件。
     *
     * @param from 源文件
     * @param to 目标文件
     */
    public static void copy(Path from, Path to) throws IOException {
        Files.createDirectories(to.getParent());
        Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING);
    }
}
