package com.coloryr.mml.serversync.sync;

import java.awt.Component;
import java.awt.Container;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.JButton;

import com.coloryr.mml.serversync.host.Progress;
import com.coloryr.mml.serversync.ui.OptionalModsDialog;
import com.coloryr.mml.serversync.ui.ProgressWindow;
import com.coloryr.mml.serversync.update.Updater;
import com.coloryr.mml.serversync.util.CancelledException;
import com.coloryr.mml.serversync.util.Cancels;
import com.coloryr.mml.serversync.util.Json;
import com.coloryr.mml.serversync.util.Log;
import com.coloryr.mml.serversync.util.Msg;
import com.coloryr.mml.serversync.util.SyncAbortException;
import com.coloryr.mml.serversync.util.Text;

/** 一次服务器实例更新。 */
public final class Sync {
    /** 禁用后缀：与 MMC / HMCL 一致 */
    private static final String DISABLED_SUFFIX = ".disabled";
    /** 旧版禁用后缀，读取时仍认 */
    private static final String LEGACY_DISABLE_SUFFIX = ".disable";

    private final Options options;
    private final Downloader downloader;
    private final Path tempDir;
    /** 进度窗口；没有窗口时是空实现 */
    private final Progress ui;

    /** 远程清单，解析完成后供「自选模组」弹窗即时组装行数据 */
    private volatile Manifest manifest;
    /** 本轮 server_info.json：包名、版本、清单 SHA-1 都在这里；取不到时为空 */
    private InfoFile serverInfo = InfoFile.EMPTY;
    /** 自选模组的上次选择状态 */
    private OptionalState.Loaded optionalState = new OptionalState.Loaded(true);
    /** 本次的自选模组勾选：路径 → 是否下载/更新；事件线程（弹窗）与同步线程都会读写 */
    private final Map<String, Boolean> selections = new ConcurrentHashMap<>();
    /** 打开中的自选模组弹窗；玩家确认后清空 */
    private final AtomicReference<PendingChoice> pendingDialog = new AtomicReference<>();
    /** 本轮最近一次确认过的弹窗结果；弹窗线程写入，收尾时读取，null 表示还没有玩家确认过 */
    private volatile OptionalModsDialog.Result lastChoice;
    /** 玩家是否勾过「以后不再显示」：没勾时每次启动都弹窗，勾了只在有新增或变化时弹 */
    private boolean promptSuppressed;
    /** 一次更新规则里的路径：不在主清单里，也不参与普通比对、改名与删除 */
    private final Set<String> oncePaths = new HashSet<>();
    /** 本轮要应用的一次更新文件；这些条目已被移出主清单，下载任务由它们单独组装 */
    private final List<PendingOnce> pendingOnce = new ArrayList<>();
    /** 一次更新里的压缩包：下到临时文件，后面统一解压 */
    private final List<PendingOnceArchive> pendingOnceArchives = new ArrayList<>();
    /** 本轮要应用的一次更新删除条目：只把客户端上的文件删掉，不下载 */
    private final List<Manifest.UpdateOnceRule> pendingOnceDeletes = new ArrayList<>();
    /**
     * 上次同步时处于启用状态的自选模组身份（项目编号，缺编号时是路径）。
     *
     * 与 MML 的 kept_enabled 一致：发布端换了文件名时，玩家启用着的仍装成启用；
     * 没启用过的（含玩家停用的）按自选规则装成 .disabled。
     */
    private final Set<String> keptEnabled = new HashSet<>();

    public Sync(Options options, Progress ui) {
        this.options = options;
        this.downloader = new Downloader(options.apiKey, options.quiet);
        this.tempDir = options.stateDir.resolve("tmp");
        this.ui = ui == null ? Progress.NONE : ui;
    }

/** 打开中的自选模组弹窗：玩家确认后 latch 归零 */
    private static final class PendingChoice {
        final CountDownLatch done = new CountDownLatch(1);

        /** 等玩家确认；结果由 {@link #lastChoice} 取 */
        void await() throws InterruptedException {
            done.await();
        }
    }

    /**
     * 跑一次同步
     *
     * @return 一句话结果，给进度窗口与日志用
     */
    public String run() throws IOException {
        try {
            return runInner();
        } catch (IOException e) {
            // 游戏模式（javaagent 会带 --lenient）：服务器掉线、繁忙、传输中断都只跳过本次同步。
            // 这里不能把异常抛给 premain —— 那会让 JVM 直接终止，游戏根本起不来。
            // 开了 --ask-on-failure 时交给 Runner 弹窗，由玩家决定重试还是跳过。
            if (!options.lenient || options.askOnFailure) {
                throw e;
            }
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            Log.error(Text.of(Msg.SYNC_INTERRUPTED_SKIPPING_THIS_SYNC, reason));
            return Text.of(Msg.SYNC_INTERRUPTED_SYNC_SKIPPED);
        }
    }

    /**
     * 执行同步主流程。
     *
     * @return 一句话结果
     * @throws IOException 同步失败时
     */
    private String runInner() throws IOException {
        String manifestUrl;
        byte[] data;
        Manifest current;
        // 「以后不再显示」的标记先读：两条不下载任何文件的提前返回也要按它决定弹不弹
        promptSuppressed = OptionalState.promptSuppressed(options.stateDir);
        downloader.manifestTimeout(options.sourceTimeoutMs, options.sourceTimeoutMs);
        try {
            List<String> candidates = manifestCandidates();
            ManifestHit hit = acquireManifest(candidates);
            manifestUrl = hit.url;
            serverInfo = hit.info;
            if (hit.unchanged) {
                // 清单没下载：用本地那份取下载源，补勾自选模组时照样能走镜像
                Manifest localManifest = loadLocalManifestQuiet();
                if (localManifest != null) {
                    downloader.configureMirrors(mergedMirrors(localManifest), manifestUrl);
                }
                String summary = Text.of(Msg.MANIFEST_UNCHANGED_SKIPPING_SYNC);
                // 字节一致说明本地副本与远端相同，弹窗直接拿本地的组装
                String prompted = promptFromLocalManifest(manifestUrl);
                return prompted == null ? summary : prompted;
            }
            // 下载源：路径结构与清单的发布目录一致，取不到就回落到清单里的原地址
            downloader.configureMirrors(mergedMirrors(hit.manifest), manifestUrl);
            data = hit.data;
            current = hit.manifest;
            current.resolveUrls(manifestUrl);
        } catch (IOException e) {
            // 清单没拉到等于一个文件都没动：游戏模式只记日志，别让服务器掉线锁死启动
            // （--ask-on-failure 时抛给 Runner 弹窗，让玩家选重试还是跳过）
            if (!options.lenient || options.askOnFailure) {
                throw e;
            }
            Log.error(Text.of(Msg.MANIFEST_FETCH_FAILED_SKIPPING_THIS_SYNC) + e.getMessage());
            return Text.of(Msg.MANIFEST_FETCH_FAILED_SYNC_SKIPPED);
        }
        manifest = current;
        ui.title(displayName(current) + " · " + currentVersion(current));

        // 旧清单先读：自选模组的勾选要按项目身份从旧路径继承，否则换名后被当成新条目
        Manifest old = loadLocalManifest();
        List<Manifest.FileEntry> changedOptionals = prepareOptionals(current, old);

        // 「自选模组」入口常驻：清单就绪即可点，弹窗按当前状态即时组装。
        // 按钮按文字在窗口树里定位后直接挂监听：从 update/ 包运行时类加载器分裂，
        // 无法用具体窗口类型接线，扫描方式两种运行形态通用。
        if (canAsk()) {
            JButton button = findOptionalButton();
            if (button != null) {
                button.setEnabled(true);
                button.addActionListener(event -> openManageDialog());
            }
        }

        if (old == null) {
            info(Text.of(Msg.NO_LOCAL_RECORD_VERSION, currentVersion(current)));
        } else {
            info(Text.of(Msg.LOCAL_REMOTE_VERSION, packVersionOf(old), currentVersion(current)));
        }
        // 删旧文件之前先记下玩家启用着的自选模组：换文件名时按它延续启用状态
        rememberEnabledOptionals(old);
        // 清单指纹已经在这之前比过：指纹变了就按新清单同步，不再用 PackVersion 短路。
        // 与 MML 的原生行为对齐，发布端改了清单内容但忘记递增版本号时也能收敛。
        // 指纹命中的快速路径在 manifestUnchanged() 里已经返回。

        // 一次更新的条目不在主清单里，按清单里的 Sync.UpdateOnce 自己算下载计划
        prepareUpdateOnce(current, old);

        ui.stage(Text.of(Msg.CHECKING_LOCAL_FILES));
        validate(current);
        if (old != null) {
            validate(old);
        }
        ui.stage(Text.of(Msg.COMPARING_CHANGES));

        // 弹窗就绪即开：同步继续在后台跑，收尾时再来等确认结果
        if (shouldPrompt(changedOptionals.size())) {
            openDialog(buildRows(current),
                    promptHeader(changedOptionals.size(), countOptionals(current)), promptSuppressed);
        } else if (promptSuppressed && canAsk()) {
            info(Text.of(Msg.PROMPT_SUPPRESSED_HINT));
        }

        List<String> removedDirs = new ArrayList<>();
        Set<String> removedFiles = new HashSet<>();
        String selfJar = selfJarRelative();
        planRemovals(old, current, removedFiles, removedDirs, selfJar);
        if (options.dryRun) {
            printOptionalPlan(current);
            printPlan(current, old, removedFiles, removedDirs);
            // 一次更新只报个数：与普通条目一样，dry-run 不登记也不下载
            if (!pendingOnce.isEmpty()) {
                info(Text.of(Msg.PLAN_UPDATE_ONCE, pendingOnce.size()));
            }
            if (!pendingOnceDeletes.isEmpty()) {
                info(Text.of(Msg.PLAN_UPDATE_ONCE_DELETE, pendingOnceDeletes.size()));
            }
            return Text.of(Msg.PLAN_ONLY_NO_FILES_CHANGED);
        }
        Cancels.check();
        ui.stage(Text.of(Msg.CLEANING_OLD_FILES));
        if (!options.noDelete) {
            applyRemovals(removedFiles, removedDirs);
            applyUpdateOnceDeletes();
        } else {
            info(Text.of(Msg.NO_DELETE_SKIPPED, removedFiles.size(), removedDirs.size()));
            if (!pendingOnceDeletes.isEmpty()) {
                info(Text.of(Msg.NO_DELETE_SKIPPED_ONCE, pendingOnceDeletes.size()));
            }
        }

        // 下载计划必须用最终勾选：弹窗是异步打开的，先在这里等玩家确认，
        // 否则没勾的模组可能已经在后台被下载了。
        applyOptionalChoices(current);
        // 弹窗可能改了自选选择：一次更新条目不进弹窗，按最终选择重新定位落盘名
        retargetPendingOnce();

        boolean needBase = current.base != null && (old == null || old.base == null);
        List<PlannedFile> files = changedFiles(current, selfJar);
        // 分片信息随清单一起下发，没有待下载文件时也用不到
        ChunkIndex chunks = current.sync.chunks;
        List<ArchivePlan> archives = archivePlans(old, current, removedDirs);
        int archiveCount = 0;
        for (ArchivePlan plan : archives) {
            if (!plan.skip) {
                archiveCount++;
            }
        }
        int onceFiles = pendingOnce.size() + pendingOnceArchives.size();
        int total = files.size() + onceFiles + archiveCount + (needBase ? 1 : 0);
        info(Text.of(Msg.NEED_TO_HANDLE_ITEMS, total, files.size() + onceFiles,
                archiveCount, needBase ? 1 : 0));
        // 下载一步、解压一步，进度条按两步走
        ui.total(total + archiveCount + (needBase ? 1 : 0));

        Files.createDirectories(tempDir);
        Path baseTemp = null;
        List<DownloadTask> tasks = new ArrayList<>();
        if (needBase) {
            Manifest.BaseEntry base = current.base;
            baseTemp = tempDir.resolve(safeName(base.file));
            tasks.add(new DownloadTask(base.url, baseTemp, base.sha1, base.sha256, null, null));
        }

        for (PlannedFile planned : files) {
            ChunkIndex.Entry chunk = chunks == null ? null : chunks.entry(planned.item.path);
            tasks.add(new DownloadTask(null, planned.target, planned.item.sha1, planned.item.sha256,
                    planned.item, chunk));
        }

        // 一次更新条目不在主清单里，分片索引也过滤掉了它们，这里按整件下发
        for (PendingOnce once : pendingOnce) {
            tasks.add(new DownloadTask(null, once.target, once.rule.sha1, once.rule.sha256,
                    once.item, null));
        }
        for (PendingOnceArchive once : pendingOnceArchives) {
            tasks.add(new DownloadTask(once.rule.url, once.temp, once.rule.sha1, once.rule.sha256,
                    null, null));
        }

        List<ArchivePlan> downloaded = new ArrayList<>();
        int archiveIndex = 0;
        for (ArchivePlan plan : archives) {
            if (plan.skip) {
                continue;
            }
            // 删除条目没有压缩包：不下载，直接进执行列表
            if (plan.item.action.isDelete()) {
                downloaded.add(new ArchivePlan(plan.item, null, false));
                continue;
            }
            String url = plan.item.url.trim();
            if (url.isEmpty()) {
                throw new IOException(Text.of(Msg.CONFIG_ARCHIVE_HAS_NO_DOWNLOAD_URL) + plan.item.file);
            }
            Path temp = tempDir.resolve("archive-" + (archiveIndex++) + "-" + safeName(plan.item.file));
            tasks.add(new DownloadTask(url, temp, plan.item.sha1, plan.item.sha256, null, null));
            downloaded.add(new ArchivePlan(plan.item, temp, false));
        }

        ui.stage(Text.of(Msg.DOWNLOADING_FILES));
        int done = downloadAll(tasks, total);

        if (baseTemp != null) {
            Cancels.check();
            ui.stage(Text.of(Msg.EXTRACTING_BASE_PACK));
            Fs.extractArchive(baseTemp, options.baseDir, true, null);
            Files.deleteIfExists(baseTemp);
            info(Text.of(Msg.BASE_EXTRACTED_TO, options.baseDir));
            ui.step(++done, current.base.file);
        }

        downloaded.sort(Comparator.comparingInt((ArchivePlan plan) -> depth(plan.item.dir)));
        if (!downloaded.isEmpty()) {
            ui.stage(Text.of(Msg.EXTRACTING_ARCHIVES));
        }
        for (ArchivePlan plan : downloaded) {
            Cancels.check();
            Path target = Fs.resolveSafe(options.gameDir, plan.item.dir);
            if (plan.item.action.isDelete()) {
                applyArchiveDelete(plan.item, target);
                ui.step(++done, plan.item.dir);
                continue;
            }
            if (plan.item.deleteOld && Fs.isEmptyArchive(plan.temp)) {
                // 空包 + 覆盖 = 显式删除该目录（发布端用它替代「删条目」）。
                Fs.deleteToTrash(target);
                info(Text.of(Msg.EMPTY_ARCHIVE_REMOVES_DIR, plan.item.dir));
            } else {
                if (plan.item.deleteOld) {
                    clearArchiveDirectory(plan.item.dir, target);
                }
                Fs.extractArchive(plan.temp, target, false, null);
                info(Text.of(Msg.EXTRACTING_CONFIG_TARGET, plan.item.dir));
            }
            Files.deleteIfExists(plan.temp);
            ui.step(++done, plan.item.dir);
        }

        // 一次更新的压缩包：Over 先移走旧目录，再解压到 Path
        for (PendingOnceArchive once : pendingOnceArchives) {
            Cancels.check();
            if (once.rule.over) {
                Fs.deleteToTrash(once.target);
            }
            Fs.extractArchive(once.temp, once.target, false, null);
            info(Text.of(Msg.EXTRACTING_ONCE_ARCHIVE, once.rule.path));
            Files.deleteIfExists(once.temp);
            ui.step(++done, once.rule.path);
        }

        Cancels.check();
        // 换路径的旧自选模组必须在勾选确认后再删：自动弹窗是异步的，
        // planRemovals 执行时选择可能还没定。
        cleanupReplacedOptionals(old, current);

        ui.stage(Text.of(Msg.SAVING_STATE));
        // 唯一落盘：server.json 换成新清单，旧的那份留成 server.json.old
        saveInstanceManifest(data);
        OptionalState.save(options.stateDir, OptionalState.entries(selections, hashesOf(current)));
        // 镜像命中率：全走镜像时不打，免得每轮多一行噪声
        int mirrorMisses = downloader.mirrorMisses();
        if (mirrorMisses > 0) {
            info(Text.of(Msg.MIRROR_MISS_SUMMARY, mirrorMisses));
        }
        return Text.of(Msg.SYNC_COMPLETE_VERSION, currentVersion(current));
    }

    /**
     * 等自选模组弹窗确认，把结果并进本次勾选。
     *
     * @param current 当前清单
     */
    private void applyOptionalChoices(Manifest current) throws IOException {
        PendingChoice pending = pendingDialog.get();
        if (pending != null) {
            ui.stage(Text.of(Msg.WAITING_FOR_OPTIONAL_MOD_SELECTION));
            try {
                pending.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(Text.of(Msg.DOWNLOAD_INTERRUPTED), e);
            }
        }
        Cancels.check();
        consumeChoice();
        applySelections(current);
    }

    /**
     * 清理换了路径、且这次勾选了更新的旧自选模组。
     *
     * 自动弹窗和下载并行，planRemovals 执行时玩家还没确认；旧路径不能在那时删，否则玩家取消勾选后旧版本已经没了。
     *
     * @param old 旧清单
     * @param current 新清单
     */
    private void cleanupReplacedOptionals(Manifest old, Manifest current) throws IOException {
        if (old == null || options.noDelete) {
            return;
        }
        Map<String, Manifest.FileEntry> byIdentity = new HashMap<>();
        Set<String> live = new HashSet<>();
        for (Manifest.FileEntry item : current.files) {
            byIdentity.put(item.identity(), item);
            live.add(Fs.pathKey(item.path));
        }
        List<String> archiveDirs = new ArrayList<>();
        for (Manifest.ArchiveEntry item : current.archives) {
            String dir = Fs.pathKey(item.dir);
            if (!dir.isEmpty()) {
                archiveDirs.add(dir);
            }
        }
        String selfKey = Fs.pathKey(selfJarRelative());
        for (Manifest.FileEntry item : old.files) {
            Manifest.FileEntry replacement = byIdentity.get(item.identity());
            if (replacement == null || !replacement.optional
                    || replacement.path.equals(item.path)
                    || !Boolean.TRUE.equals(selections.get(replacement.path))) {
                continue;
            }
            String key = Fs.pathKey(item.path);
            if (key.isEmpty() || live.contains(key) || key.equals(selfKey)
                    || insideArchive(key, archiveDirs)) {
                continue;
            }
            Path target = safeRemovalTarget(item.path);
            if (target == null || existingVariant(target) == null) {
                continue;
            }
            deleteWithDisabled(target);
            info(Text.of(Msg.REMOVING_OLD_FILE_PATH, item.path));
        }
    }

    /**
     * 把玩家确认的结果并进勾选，并按需要记住「以后不再显示」
     *
     * @return 选择或「以后不再显示」的标记有变化时返回 true
     */
    private boolean consumeChoice() {
        if (lastChoice == null) {
            return false;
        }
        boolean changed = false;
        for (Map.Entry<String, Boolean> entry : lastChoice.selections.entrySet()) {
            if (!entry.getValue().equals(selections.put(entry.getKey(), entry.getValue()))) {
                changed = true;
            }
        }
        if (lastChoice.suppressPrompt != promptSuppressed) {
            try {
                OptionalState.savePromptSuppressed(options.stateDir, lastChoice.suppressPrompt);
                promptSuppressed = lastChoice.suppressPrompt;
                changed = true;
            } catch (IOException e) {
                // 标记写不进去只是下次还会弹，不值得把整次同步判失败
                Log.error(Text.of(Msg.FAILED_TO_SAVE_THE_OPTIONAL_PROMPT_STATE) + e.getMessage());
            }
        }
        return changed;
    }

    /**
     * 记录本次勾选结果并写日志：勾选 = 这次下载/更新，未勾 = 这次跳过。
     *
     * @param current 当前清单
     */
    private void applySelections(Manifest current) {
        ui.stage(Text.of(Msg.OPTIONAL_APPLY_STAGE));
        int updated = 0;
        int skipped = 0;
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional) {
                continue;
            }
            if (Boolean.TRUE.equals(selections.get(item.path))) {
                updated++;
            } else {
                skipped++;
            }
        }
        info(Text.of(Msg.OPTIONAL_APPLY_COUNT, updated, skipped));
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional) {
                continue;
            }
            info("  - " + (Boolean.TRUE.equals(selections.get(item.path))
                    ? Text.of(Msg.MARK_ENABLE) : Text.of(Msg.MARK_DISABLE)) + item.path);
        }
    }

    /**
     * 清单指纹命中、只改了勾选时，把这次新勾上但本地缺失 / 内容过期的自选模组补下。
     *
     * 指纹没变说明清单和上次一样，走不到下载阶段；但玩家可以在「每次启动」的弹窗里勾上上次跳过的模组，这时必须把文件取回来，否则选择只写进了状态文件。
     *
     * @param current 当前清单（本地副本，URL 已解析）
     */
    private void downloadSelectedOptionals(Manifest current) throws IOException {
        List<DownloadTask> tasks = new ArrayList<>();
        // 这条快速路径不走主流程，启用状态要现算：与 MML 的 kept_enabled 同义
        Manifest local = loadLocalManifest();
        Set<String> enabledBefore = new HashSet<>();
        if (local != null) {
            for (Manifest.FileEntry row : local.files) {
                if (!row.optional) {
                    continue;
                }
                Path old = existingVariantQuiet(row.path);
                if (old != null && !isDisabled(old)) {
                    enabledBefore.add(row.identity());
                }
            }
        }
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional || !Boolean.TRUE.equals(selections.get(item.path))) {
                continue;
            }
            Path target = Fs.resolveSafe(options.gameDir, item.path);
            Path existing = existingVariant(target);
            if (existing != null && Downloader.matches(existing, item.sha1, item.sha256)) {
                continue;
            }
            // 已有文件沿用原名；本地没有时按上次是否启用决定，首次安装装成禁用
            tasks.add(new DownloadTask(null,
                    optionalInstallPath(item, target, existing, enabledBefore.contains(item.identity())),
                    item.sha1, item.sha256, item, null));
        }
        if (tasks.isEmpty()) {
            return;
        }
        ui.total(tasks.size());
        ui.stage(Text.of(Msg.DOWNLOADING_FILES));
        downloadAll(tasks, tasks.size());
    }

/** 按钮回调：弹管理窗；已有弹窗开着、还没解析到清单或 dry-run 时忽略 */
    private void openManageDialog() {
        Manifest current = manifest;
        if (options.dryRun || current == null || pendingDialog.get() != null) {
            return;
        }
        openDialog(buildRows(current), Text.of(Msg.HEADER_MANAGE, countOptionals(current)),
                promptSuppressed);
    }

    /**
     * 打开勾选窗，返回可用于等待的句柄
     *
     * @param rows 要列出的条目
     * @param header 表格上方的说明文字
     * @param rememberChecked 「以后不再显示」的初始勾选状态
     * @return 本次弹窗的句柄；已有弹窗开着时返回 null
     */
    private PendingChoice openDialog(List<OptionalModsDialog.Row> rows, String header,
                                     boolean rememberChecked) {
        PendingChoice pending = new PendingChoice();
        if (!pendingDialog.compareAndSet(null, pending)) {
            return null;
        }
        try {
            javax.swing.JFrame parent = ownerFrame();
            javax.swing.SwingUtilities.invokeLater(() -> {
                try {
                    lastChoice = OptionalModsDialog.askForSelection(parent, rows, header,
                            rememberChecked);
                } finally {
                    pending.done.countDown();
                    pendingDialog.compareAndSet(pending, null);
                }
            });
        } catch (Throwable e) {
            // 弹窗打不开（没有显示服务器、AWT 初始化失败）：按没弹窗继续同步，不能中断更新
            System.setProperty(ProgressWindow.GUI_FAILED_KEY, "true");
            pending.done.countDown();
            pendingDialog.compareAndSet(pending, null);
            String message = e.getMessage();
            info(Text.of(Msg.FAILED_TO_OPEN_THE_OPTIONAL_MOD_DIALOG,
                    message == null || message.trim().isEmpty() ? e.getClass().getSimpleName() : message));
        }
        return pending;
    }

    /**
     * 记下上次同步时处于启用状态的自选模组身份。
     *
     * 与 MML 的 kept_enabled 同义：发布端换了文件名、本地又没有新路径的文件时，
     * 只有"上次启用着"的条目才装成启用，其余（含玩家停用的）装成 `.disabled`。
     *
     * @param old 旧清单；首次同步时为 null
     */
    private void rememberEnabledOptionals(Manifest old) {
        keptEnabled.clear();
        if (old == null) {
            return;
        }
        for (Manifest.FileEntry item : old.files) {
            if (!item.optional) {
                continue;
            }
            Path existing = existingVariantQuiet(item.path);
            if (existing != null && !isDisabled(existing)) {
                keptEnabled.add(item.identity());
            }
        }
    }

    /**
     * 自选模组该落到哪个文件名：已存在就沿用，否则按「上次是否启用」决定。
     *
     * @param item 清单条目
     * @param target 清单里的目标路径
     * @param existing 本地已有文件（含禁用副本）；没有时 null
     * @param enabledBefore 该条目的身份上次是否处于启用状态
     * @return 实际落盘路径
     */
    private static Path optionalInstallPath(Manifest.FileEntry item, Path target, Path existing,
                                            boolean enabledBefore) {
        if (existing != null) {
            return existing;
        }
        // 与 MML 一致：首次安装的自选模组装成禁用；上次启用过的（可能换了文件名）仍装成启用
        return enabledBefore ? target : withSuffix(target, DISABLED_SUFFIX);
    }

    /**
     * 读清单里的可选条目与上次的选择，填好本次的勾选
     *
     * @return 新增或内容有变化的可选条目；非空说明清单这边动过自选模组
     */
    private List<Manifest.FileEntry> prepareOptionals(Manifest current, Manifest old) {
        OptionalState.Loaded state = OptionalState.load(options.stateDir);
        optionalState = state;
        // MML 把「这次不更新」记在实例的 gui_setting.json 里：读过来当成本次的选择，
        // 换启动器时玩家的跳过不会被重新问一遍
        Set<String> mmlSkipped = mmlSkippedPaths();
        if (!mmlSkipped.isEmpty()) {
            info(Text.of(Msg.MML_SKIP_RECORD_USED, mmlSkipped.size()));
        }
        List<Manifest.FileEntry> changed = new ArrayList<>();
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional) {
                continue;
            }
            Boolean recorded = state.selected(item.path);
            if (recorded == null && old != null) {
                // 同一项目换了文件名：沿用旧路径下的选择，别把玩家勾过 / 停用的条目当成新条目
                for (Manifest.FileEntry row : old.files) {
                    if (!row.optional || !row.identity().equals(item.identity())) {
                        continue;
                    }
                    recorded = state.selected(row.path);
                    if (recorded == null) {
                        recorded = state.inherited(row.path);
                    }
                    break;
                }
            }
            if (recorded == null && mmlSkipped.contains(Fs.pathKey(item.path))) {
                // MML 那边上次跳过的条目：本次按未勾选处理，本地旧文件留着
                recorded = Boolean.FALSE;
            }
            if (recorded == null) {
                // 没换文件名但同族（方括号标签）变了：沿用同族上一次的选择
                recorded = state.inherited(item.path);
            }
            boolean selected;
            if (options.skip.contains(item.path)) {
                selected = false;
            } else if (recorded != null) {
                selected = recorded;
            } else {
                selected = canAsk();
            }
            selections.put(item.path, selected);
            if (!state.hashOf(item.path).equalsIgnoreCase(contentHash(item))) {
                changed.add(item);
            }
        }
        return changed;
    }

    /**
     * 读 MML 实例 `gui_setting.json` 里的跳过记录。
     *
     * 只看 `ServerPack.Skipped[].File`，忽略 `Kept`：本工具按新清单路径判断这次下不下，
     * 旧文件在本地与否由现有的「已有文件沿用原名」处理。文件不存在或读不懂时返回空表。
     *
     * @return 被跳过的清单路径（规范化键）
     */
    private Set<String> mmlSkippedPaths() {
        Set<String> out = new HashSet<>();
        Path file = options.baseDir.resolve("gui_setting.json");
        if (!Files.isRegularFile(file)) {
            return out;
        }
        try {
            Map<String, Object> root = Json.map(Json.parse(Files.readAllBytes(file)));
            Map<String, Object> pack = root == null ? null : Json.map(root.get("ServerPack"));
            List<Object> list = pack == null ? null : Json.list(pack.get("Skipped"));
            if (list == null) {
                return out;
            }
            for (Object raw : list) {
                Map<String, Object> item = Json.map(raw);
                String path = item == null ? "" : Json.string(item, "File", "file");
                String key = Fs.pathKey(path);
                if (!key.isEmpty()) {
                    out.add(key);
                }
            }
        } catch (IOException | RuntimeException e) {
            // 读不懂当没有记录，不影响本次同步
        }
        return out;
    }

    /**
     * 该不该弹自选模组窗
     *
     * 没勾「以后不再显示」时每次启动都弹；勾了就只在有新增或内容变化时弹——否则以后新增的自选模组玩家永远没机会启用。
     *
     * @param changedCount 新增或内容变化的可选条目数
     * @return 需要弹窗时返回 true
     */
    private boolean shouldPrompt(int changedCount) {
        return !options.dryRun && options.skip.isEmpty() && canAsk()
                && (!promptSuppressed || changedCount > 0);
    }

    /**
     * 弹窗标题：首次同步 / 每次启动 / 有新增或变化三种场景
     *
     * @param changedCount 新增或内容变化数
     * @param total 自选模组总数
     * @return 弹窗标题
     */
    private String promptHeader(int changedCount, int total) {
        if (optionalState.firstRun) {
            return Text.of(Msg.HEADER_FIRST_RUN);
        }
        if (promptSuppressed) {
            return Text.of(Msg.HEADER_CHANGES, changedCount);
        }
        return Text.of(Msg.HEADER_EVERY_START, total);
    }

    /**
     * 指纹命中时的弹窗：本地清单副本与远端字节相同，直接拿来组装行数据
     *
     * 已勾「以后不再显示」时连副本都不必解析——清单没变就不会有新增或变化，这条快速路径保持一次请求、零解析。
     *
     * @return 玩家改过选择时的一句话结果；不弹或没改动时为 null
     */
    private String promptFromLocalManifest(String manifestUrl) {
        if (!shouldPrompt(0)) {
            return null;
        }
        Manifest local = loadLocalManifest();
        if (local == null) {
            return null;
        }
        ui.title(displayName(local) + " · " + currentVersion(local));
        List<Manifest.FileEntry> changed = prepareOptionals(local, local);
        return promptOnUnchanged(local, changed.size(), manifestUrl);
    }

    /**
     * 没有文件要更新时弹窗，选完只补下这次新勾上的可选文件
     *
     * @return 玩家改过选择时的一句话结果；不弹或没改动时为 null
     */
    private String promptOnUnchanged(Manifest current, int changedCount, String manifestUrl) {
        if (!shouldPrompt(changedCount)) {
            return null;
        }
        ui.stage(Text.of(Msg.WAITING_FOR_OPTIONAL_MOD_SELECTION));
        PendingChoice pending = openDialog(buildRows(current),
                promptHeader(changedCount, countOptionals(current)), promptSuppressed);
        if (pending == null) {
            return null;
        }
        try {
            pending.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (!consumeChoice()) {
            return null;
        }
        try {
            downloadSelectedOptionals(current);
            applySelections(current);
            OptionalState.save(options.stateDir, OptionalState.entries(selections, hashesOf(current)));
        } catch (IOException e) {
            Log.error(Text.of(Msg.SYNC_FAILED_2) + e.getMessage());
        }
        return Text.of(Msg.OPTIONAL_CHOICES_SAVED);
    }

    /**
     * 弹窗行数据：状态区分新增 / 需更新 / 已同步，并带当前启用状态后缀
     *
     * @param current 当前清单
     * @return 弹窗行数据
     */
    private List<OptionalModsDialog.Row> buildRows(Manifest current) {
        List<OptionalModsDialog.Row> rows = new ArrayList<>();
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional) {
                continue;
            }
            Path existing = existingVariantQuiet(item.path);
            boolean isNew = optionalState.hashOf(item.path).isEmpty();
            boolean contentStale = existing == null
                    || !Downloader.matches(existing, item.sha1, item.sha256)
                    || !optionalState.hashOf(item.path).equalsIgnoreCase(contentHash(item));
            String status = isNew ? Text.of(Msg.ADDED)
                    : contentStale ? Text.of(Msg.STATUS_NEEDS_UPDATE) : Text.of(Msg.STATUS_UP_TO_DATE);
            if (existing != null) {
                status += isDisabled(existing) ? Text.of(Msg.DISABLED) : Text.of(Msg.ENABLED);
            }
            rows.add(new OptionalModsDialog.Row(item.path, item.fileName(),
                    item.text, status,
                    Boolean.TRUE.equals(selections.get(item.path))));
        }
        return rows;
    }

    /**
     * 自选模组的勾选条目 → 状态文件记录
     *
     * @param current 当前清单
     * @return 路径 → 内容哈希
     */
    private static Map<String, String> hashesOf(Manifest current) {
        Map<String, String> out = new HashMap<>();
        for (Manifest.FileEntry item : current.files) {
            if (item.optional) {
                out.put(item.path, contentHash(item));
            }
        }
        return out;
    }

    /**
     * 数清单里的自选模组。
     *
     * @param current 当前清单
     * @return 自选模组数量
     */
    private static int countOptionals(Manifest current) {
        int count = 0;
        for (Manifest.FileEntry item : current.files) {
            if (item.optional) {
                count++;
            }
        }
        return count;
    }

    /**
     * 候选清单源：本地清单里的 `Sync.Sources` + 实例设置的 URL。
     *
     * 清单里自带的源在取到清单后随 `server.json` 一起留在本地，主源挂掉时照样能用；
     * 实例设置的 URL 首次运行就是唯一入口，之后作为最后兜底。
     *
     * @return 去重后的候选，顺序即优先级
     */
    private List<String> manifestCandidates() {
        List<String> out = new ArrayList<>();
        // 命令行 / 属性 / 环境变量给的手动源优先级最高
        for (String value : options.sources) {
            String text = value == null ? "" : value.trim();
            if (!text.isEmpty() && !out.contains(text)) {
                out.add(text);
            }
        }
        Manifest local = loadLocalManifestQuiet();
        if (local != null) {
            for (String url : local.sync.sources) {
                if (!out.contains(url)) {
                    out.add(url);
                }
            }
        }
        String setting = options.manifest == null ? "" : options.manifest.trim();
        if (!setting.isEmpty()) {
            try {
                String url = toUrl(setting);
                if (!out.contains(url)) {
                    out.add(url);
                }
            } catch (IOException ignored) {
                // 设置里的路径非法时跳过，由后续候选兜底
            }
        }
        return out;
    }

    /**
     * 按候选顺序取清单：第一个取得到的源胜出。
     *
     * 没有指纹文件，所以每次都下载整份清单；与本地 `server.json` 字节相同时视为没变，
     * 直接跳过后续同步。某个源不通（DNS、超时、非 2xx、解析失败）就换下一个。
     *
     * @param candidates 候选清单源，顺序即优先级
     * @return 一次清单获取的结果
     * @throws IOException 所有候选都失败时
     */
    private ManifestHit acquireManifest(List<String> candidates) throws IOException {
        if (candidates.isEmpty()) {
            throw new IOException(Text.of(Msg.NO_MANIFEST_SOURCE_CONFIGURED));
        }
        byte[] local = localManifestBytes();
        IOException failure = null;
        int total = candidates.size();
        int index = 0;
        for (String candidate : candidates) {
            index++;
            String url = candidate;
            try {
                url = toUrl(candidate);
                if (index > 1) {
                    info(Text.of(Msg.SOURCE_TRYING, index, total, url));
                }
                // 先取同目录的 server_info.json：版本号、包名与清单 Sha1 都在这里
                InfoFile info = fetchInfo(infoUrl(url));
                if (!options.force && local != null && info.hasSha1()
                        && info.sha1.equalsIgnoreCase(localManifestSha1())) {
                    info(Text.of(Msg.MANIFEST_SHA1_UNCHANGED, info.sha1.substring(0, 8)));
                    return new ManifestHit(url, true, null, null, info);
                }
                ui.stage(Text.of(Msg.DOWNLOADING_MANIFEST));
                ui.total(0);
                byte[] fetched = downloader.fetch(url, null, (done, size) -> ui.step(0, size > 0
                        ? Text.of(Msg.MANIFEST_PROGRESS_TOTAL, mb(done), mb(size))
                        : Text.of(Msg.MANIFEST_PROGRESS, mb(done))));
                Manifest parsed = Manifest.parse(fetched);
                if (index > 1) {
                    info(Text.of(Msg.SOURCE_SELECTED, url));
                }
                boolean unchanged = local != null && java.util.Arrays.equals(local, fetched);
                return new ManifestHit(url, unchanged, fetched, parsed, info);
            } catch (IOException e) {
                failure = e;
                Log.info(Text.of(Msg.SOURCE_FAILED_TRYING_NEXT, url, reasonOf(e)));
            } catch (RuntimeException e) {
                failure = new IOException(reasonOf(e), e);
                Log.info(Text.of(Msg.SOURCE_FAILED_TRYING_NEXT, url, reasonOf(e)));
            }
        }
        throw failure == null ? new IOException(Text.of(Msg.NO_MANIFEST_SOURCE_CONFIGURED)) : failure;
    }

    /**
     * 本地 `server.json` 的原始字节；没有时返回 null。
     *
     * @return 本地清单字节
     */
    /**
     * 与清单同目录的 server_info.json 地址。
     *
     * @param manifestUrl 清单地址
     * @return 信息文件地址；推导不出来时空串
     */
    private static String infoUrl(String manifestUrl) {
        try {
            java.net.URI uri = java.net.URI.create(manifestUrl);
            String path = uri.getPath();
            if (path == null || path.isEmpty()) {
                return "";
            }
            int slash = path.lastIndexOf('/');
            if (slash < 0 || slash == path.length() - 1) {
                return "";
            }
            java.net.URI replaced = new java.net.URI(uri.getScheme(), uri.getAuthority(),
                    path.substring(0, slash + 1) + "server_info.json", uri.getQuery(), null);
            return replaced.toString();
        } catch (RuntimeException | java.net.URISyntaxException e) {
            return "";
        }
    }

    /**
     * 取 server_info.json；取不到或格式不对时返回空值。
     *
     * @param url 信息文件地址
     * @return 解析结果；没有时 {@link InfoFile#EMPTY}
     */
    private InfoFile fetchInfo(String url) {
        if (url.isEmpty()) {
            return InfoFile.EMPTY;
        }
        try {
            return InfoFile.parse(downloader.fetchQuiet(url));
        } catch (IOException | RuntimeException e) {
            return InfoFile.EMPTY;
        }
    }

    /**
     * 本地清单的 SHA-1：`server.json` 优先，其次 `server.json.old`。
     *
     * @return 40 位 SHA-1；都没有时为空串
     */
    private String localManifestSha1() {
        for (Path path : new Path[]{options.baseDir.resolve("server.json"),
                options.baseDir.resolve("server.json.old")}) {
            if (!Files.isRegularFile(path)) {
                continue;
            }
            String hash = Downloader.hash(path, "SHA-1");
            if (!hash.isEmpty()) {
                return hash;
            }
        }
        return "";
    }

    private byte[] localManifestBytes() {
        Path current = options.baseDir.resolve("server.json");
        if (!Files.isRegularFile(current)) {
            return null;
        }
        try {
            return Files.readAllBytes(current);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 合并下载源：手动输入的在最前，清单里的在后面。
     *
     * 手动写法支持 `基址`（由清单地址推出原基址）与 `原基址=新基址`。
     *
     * @param current 本轮清单
     * @return 去重后的下载源
     */
    private List<Manifest.DownloadSource> mergedMirrors(Manifest current) {
        List<Manifest.DownloadSource> out = new ArrayList<>();
        for (String value : options.mirrors) {
            Manifest.DownloadSource source = parseMirror(value);
            if (source != null && !out.contains(source)) {
                out.add(source);
            }
        }
        for (Manifest.DownloadSource source : current.sync.downloadSources) {
            if (!out.contains(source)) {
                out.add(source);
            }
        }
        return out;
    }

    /**
     * 解析一条手动下载源：`基址` 或 `原基址=新基址`。
     *
     * @param value 写法
     * @return 下载源；不合法时 null
     */
    private static Manifest.DownloadSource parseMirror(String value) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            return null;
        }
        int eq = text.indexOf('=');
        String from = eq < 0 ? "" : text.substring(0, eq).trim();
        String to = eq < 0 ? text : text.substring(eq + 1).trim();
        if (to.isEmpty()) {
            return null;
        }
        return new Manifest.DownloadSource(slash(from), slash(to));
    }

    /**
     * 补尾斜杠。
     *
     * @param value 基址
     * @return 带尾斜杠的基址
     */
    private static String slash(String value) {
        if (value.isEmpty() || value.endsWith("/")) {
            return value;
        }
        return value + "/";
    }

    /**
     * 一次清单获取的结果。
     *
     * 没有指纹文件；`unchanged` 为 true 表示与本地字节相同，调用方改用本地副本。
     */
    private static final class ManifestHit {
        final String url;
        final boolean unchanged;
        final byte[] data;
        final Manifest manifest;
        final InfoFile info;

        ManifestHit(String url, boolean unchanged, byte[] data, Manifest manifest, InfoFile info) {
            this.url = url;
            this.unchanged = unchanged;
            this.data = data;
            this.manifest = manifest;
            this.info = info;
        }
    }

    /** server_info.json：包名、版本、清单 SHA-1；取不到时全为空 */
    private static final class InfoFile {
        static final InfoFile EMPTY = new InfoFile("", "", "");

        final String name;
        final String packVersion;
        final String sha1;

        InfoFile(String name, String packVersion, String sha1) {
            this.name = name == null ? "" : name.trim();
            this.packVersion = packVersion == null ? "" : packVersion.trim();
            this.sha1 = sha1 == null ? "" : sha1.trim();
        }

        /**
         * 解析 server_info.json。
         *
         * @param data 文件内容
         * @return 解析结果；格式不对时 {@link #EMPTY}
         */
        static InfoFile parse(byte[] data) {
            try {
                Map<String, Object> root = Json.map(Json.parse(data));
                if (root == null) {
                    return EMPTY;
                }
                return new InfoFile(Json.string(root, "Name"),
                        Json.string(root, "PackVersion", "Version"),
                        Json.string(root, "Sha1", "sha1"));
            } catch (IOException | RuntimeException e) {
                return EMPTY;
            }
        }

        /**
         * 是否带合法的清单 SHA-1。
         *
         * @return 40 位十六进制时 true
         */
        boolean hasSha1() {
            return sha1.matches("[0-9a-fA-F]{40}");
        }
    }

    /**
     * 异常的简短描述。
     *
     * @param e 异常
     * @return 描述文字
     */
    private static String reasonOf(Throwable e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty() ? e.toString() : message.trim();
    }

    /**
     * 清单的包版本，空串按「未标注」显示。
     *
     * @param manifest 清单
     * @return 包版本；未标注时返回占位文字
     */
    /**
     * 展示用包名：server_info.json 优先，其次清单里的 Name。
     *
     * @param current 清单
     * @return 包名
     */
    private String displayName(Manifest current) {
        if (!serverInfo.name.isEmpty()) {
            return serverInfo.name;
        }
        return current.name.isEmpty() ? Text.of(Msg.SERVER_INSTANCE) : current.name;
    }

    /**
     * 展示用版本：server_info.json 的 PackVersion 优先，其次清单里的 PackVersion。
     *
     * @param current 清单
     * @return 版本文字
     */
    private String currentVersion(Manifest current) {
        if (!serverInfo.packVersion.isEmpty()) {
            return serverInfo.packVersion;
        }
        return packVersionOf(current);
    }

    private static String packVersionOf(Manifest manifest) {
        String version = manifest.packVersion == null ? "" : manifest.packVersion.trim();
        return version.isEmpty() ? Text.of(Msg.NOT_SPECIFIED) : version;
    }

    /**
     * 本地留存的清单：`server.json` 优先，升级中途失败只剩 `server.json.old` 时也能用。
     *
     * @return 解析出的旧清单；两份都读不出来时返回 null
     */
    private Manifest loadLocalManifest() {
        for (Path path : new Path[]{options.baseDir.resolve("server.json"),
                options.baseDir.resolve("server.json.old")}) {
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try {
                byte[] data = Files.readAllBytes(path);
                Manifest old = Manifest.parse(data);
                old.resolveUrls(toUrl(options.manifest));
                return old;
            } catch (IOException e) {
                info(Text.of(Msg.IGNORING_OLD_MANIFEST, path, e.getMessage()));
            }
        }
        return null;
    }

    /**
     * 读本地清单，读不出来时静默返回 null。
     *
     * @return 本地清单；没有时 null
     */
    private Manifest loadLocalManifestQuiet() {
        for (Path path : new Path[]{options.baseDir.resolve("server.json"),
                options.baseDir.resolve("server.json.old")}) {
            if (!Files.isRegularFile(path)) {
                continue;
            }
            try {
                return Manifest.parse(Files.readAllBytes(path));
            } catch (IOException ignored) {
                // 坏清单当作没有：候选只剩实例设置的 URL
            }
        }
        return null;
    }

    /**
     * 检查清单路径是否越界。
     *
     * @param manifest 清单
     * @throws IOException 路径越界时
     */
    private void validate(Manifest manifest) throws IOException {
        for (Manifest.FileEntry item : manifest.files) {
            Fs.resolveSafe(options.gameDir, item.path);
        }
        for (Manifest.ArchiveEntry item : manifest.archives) {
            // 删除条目没有压缩包，只校验要删的路径
            if (!item.action.isDelete()) {
                Fs.resolveSafe(tempDir, item.file);
            }
            Fs.resolveSafe(options.gameDir, item.dir);
        }
        if (manifest.base != null) {
            Fs.resolveSafe(tempDir, manifest.base.file);
        }
    }

    private void planRemovals(Manifest old, Manifest current, Set<String> files, List<String> dirs,
                              String selfJar) {
        // 归档目录内的文件由压缩包负责：条目已从清单移除、但归档未重解压时删了不会补回来
        List<String> archiveDirs = new ArrayList<>();
        for (Manifest.ArchiveEntry item : current.archives) {
            // 删除条目不是解压内容，不该保护它下面的旧文件
            if (item.action.isDelete()) {
                continue;
            }
            String dir = Fs.pathKey(item.dir);
            if (!dir.isEmpty()) {
                archiveDirs.add(dir);
            }
        }
        String selfKey = Fs.pathKey(selfJar);

        Set<String> queued = new HashSet<>();
        if (old == null) {
            return;
        }
        Map<String, Manifest.FileEntry> byIdentity = new HashMap<>();
        for (Manifest.FileEntry item : current.files) {
            byIdentity.put(item.identity(), item);
        }
        // 自选模组的旧路径留到弹窗确认后再清：自动弹窗是异步的，
        // 这里执行时玩家可能还没勾选/取消。
        Set<String> deferredOptional = new HashSet<>();
        for (Manifest.FileEntry item : current.files) {
            if (item.optional) {
                deferredOptional.add(item.identity());
            }
        }
        int protectedCount = 0;
        int archiveProtected = 0;
        int deferredCount = 0;
        for (Manifest.FileEntry item : old.files) {
            if (deferredOptional.contains(item.identity())) {
                deferredCount++;
                continue;
            }
            Manifest.FileEntry replacement = byIdentity.get(item.identity());
            if (replacement != null && replacement.path.equals(item.path)) {
                continue;
            }
            String key = Fs.pathKey(item.path);
            if (oncePaths.contains(key)) {
                protectedCount++;
                continue;
            }
            if (key.isEmpty() || key.equals(selfKey)) {
                continue;
            }
            if (insideArchive(key, archiveDirs)) {
                archiveProtected++;
                continue;
            }
            if (queued.add(key)) {
                files.add(item.path);
            }
        }
        if (deferredCount > 0) {
            info(Text.of(Msg.DEFERRED_OPTIONAL_REMOVAL, deferredCount));
        }
        if (protectedCount > 0) {
            info(Text.of(Msg.IGNORE_SKIPPED_REMOVAL, protectedCount));
        }
        if (archiveProtected > 0) {
            info(Text.of(Msg.ARCHIVE_SKIPPED_REMOVAL, archiveProtected));
        }
        // 从清单里移除压缩包条目**不再删除**已解压目录：条目消失无法表达「要删」的意图，
        // 而且会把玩家改过的 config 一起删掉。需要清理时保留/新增 Over=true 的包，
        // 覆盖解压时会先删旧目录；不再提供「删条目 = 删目录」。
        dirs.sort(Comparator.comparingInt((String dir) -> -depth(dir)));
    }

    /**
     * 路径是否落在任一归档解压目录内（含目录本身）
     *
     * @param key 规范化路径键
     * @param archiveDirs 归档解压目录
     * @return 落在任一目录内时返回 true
     */
    private static boolean insideArchive(String key, List<String> archiveDirs) {
        for (String dir : archiveDirs) {
            if (key.equals(dir) || Fs.under(key, dir)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 执行 `Archives` 里的删除条目。
     *
     * 与 MML 的 `ServerArchiveAction` 一致：`deletePath` 删整个目录，`deleteFile` 只删
     * `Path` 指向的那个文件（不连坐 `.disabled` 副本，MML 也不连坐）。
     *
     * @param item 清单里的删除条目
     * @param target 本地目标路径
     */
    private void applyArchiveDelete(Manifest.ArchiveEntry item, Path target) throws IOException {
        if (options.noDelete) {
            info(Text.of(Msg.NO_DELETE_SKIPPED, 1, 0));
            return;
        }
        if (item.action == Manifest.ArchiveAction.DELETE_PATH) {
            if (Files.isDirectory(target)) {
                Fs.deleteToTrash(target);
                info(Text.of(Msg.ARCHIVE_DELETE_REMOVED_DIR, item.dir));
            }
            return;
        }
        if (Files.isDirectory(target)) {
            info(Text.of(Msg.SYNC_RULES_BAD_PATH, item.dir));
            return;
        }
        if (Files.isRegularFile(target)) {
            Fs.deleteToTrash(target);
            info(Text.of(Msg.ARCHIVE_DELETE_REMOVED_FILE, item.dir));
        }
    }

    /**
     * `Over=true` 归档解压前清理旧目录。
     *
     * 与 MML 的 Over 覆盖一致：整目录先移入回收站，再解压。
     *
     * @param dir 清单里的目录
     * @param target 本地目录
     */
    private void clearArchiveDirectory(String dir, Path target) throws IOException {
        Fs.deleteToTrash(target);
    }

    /**
     * 删除列表只接受精确文件相对路径；目录、通配与越界写法一律拒绝
     *
     * @param path 清单相对路径
     * @return 本地路径；不安全时返回 null
     */
    private Path safeRemovalTarget(String path) {
        String value = path == null ? "" : path.trim();
        if (value.isEmpty() || value.endsWith("/") || value.endsWith("\\")
                || value.indexOf('*') >= 0 || value.indexOf('?') >= 0) {
            info(Text.of(Msg.SYNC_RULES_BAD_PATH, path));
            return null;
        }
        try {
            return Fs.resolveSafe(options.gameDir, value);
        } catch (IOException | RuntimeException e) {
            info(Text.of(Msg.SYNC_RULES_BAD_PATH, path));
            return null;
        }
    }

    /**
     * 执行一次更新的删除条目。
     *
     * 轮次由本地旧清单判断，这里只按计划动手；文件本来就不存在时跳过。
     */
    private void applyUpdateOnceDeletes() throws IOException {
        for (Manifest.UpdateOnceRule rule : pendingOnceDeletes) {
            Cancels.check();
            Path target;
            try {
                target = Fs.resolveSafe(options.gameDir, rule.file);
            } catch (IOException | RuntimeException e) {
                info(Text.of(Msg.SYNC_RULES_BAD_PATH, rule.file));
                continue;
            }
            // 规则只针对文件：目录或本来就没有时跳过，避免误删目录或整次同步失败
            Path existing = existingVariant(target);
            if (existing == null || Files.isDirectory(target)) {
                info(Text.of(Msg.UPDATE_ONCE_DELETE_MISSING, rule.file));
                continue;
            }
            // 发布端填了校验哈希时只删内容对得上的那一份，玩家改过的文件保持原样
            if (!rule.sha1.isEmpty() || !rule.sha256.isEmpty()) {
                if (!Downloader.matches(existing, rule.sha1, rule.sha256)) {
                    info(Text.of(Msg.UPDATE_ONCE_DELETE_HASH_MISMATCH, rule.file));
                    continue;
                }
            }
            deleteWithDisabled(target);
            info(Text.of(Msg.UPDATE_ONCE_DELETED, rule.file, rule.generation));
        }
    }

    /**
     * 执行删除计划。
     *
     * @param files 待删文件
     * @param dirs 待删目录
     * @throws IOException 删除失败时
     */
    private void applyRemovals(Set<String> files, List<String> dirs) throws IOException {
        for (String path : files) {
            Path target = Fs.resolveSafe(options.gameDir, path);
            if (Files.isDirectory(target)) {
                info(Text.of(Msg.SYNC_RULES_BAD_PATH, path));
                continue;
            }
            // 与 MML 的 delete_with_disabled 一致：原名和 .disabled / .disable 副本一起删
            deleteWithDisabled(target);
            info(Text.of(Msg.REMOVING_OLD_FILE_PATH, path));
        }
        for (String dir : dirs) {
            Path target = Fs.resolveSafe(options.gameDir, dir);
            if (Files.exists(target)) {
                Fs.deleteDirectory(target);
                info(Text.of(Msg.REMOVING_OLD_DIR, dir));
            }
        }
    }

    /**
     * 算出要下载的文件与各自落盘位置。
     *
     * @param current 远程清单
     * @param selfJar 运行中的原始更新器 jar 对游戏目录的相对路径；空串表示不跳过
     */
    private List<PlannedFile> changedFiles(Manifest current, String selfJar)
            throws IOException {
        List<PlannedFile> out = new ArrayList<>();
        for (Manifest.FileEntry item : current.files) {
            if (oncePaths.contains(Fs.pathKey(item.path))) {
                // 一次更新的条目由旁文件单独下发，不走普通比对
                continue;
            }
            // 更新器自身在运行中无法被覆盖（Windows 文件锁）：升级走自更新通道
            if (item.path.equals(selfJar)) {
                info(Text.of(Msg.SELF_JAR_SKIPPED, item.path));
                continue;
            }
            Path target = Fs.resolveSafe(options.gameDir, item.path);
            Path existing = existingVariant(target);
            if (item.optional) {
                // 勾选 = 这次下载/更新；没勾 = 不下载，本地旧文件（启用或禁用）原样留着
                if (!Boolean.TRUE.equals(selections.get(item.path))) {
                    continue;
                }
                if (existing != null && Downloader.matches(existing, item.sha1, item.sha256)) {
                    continue;
                }
                // 已有文件沿用原名：玩家手动停用的 .disabled 不因为一次更新被悄悄改回启用；
                // 本地没有文件时按 MML 的规则装成禁用，除非该条目上次是启用着的
                out.add(new PlannedFile(item,
                        optionalInstallPath(item, target, existing,
                                keptEnabled.contains(item.identity()))));
                continue;
            }
            if (existing != null && Downloader.matches(existing, item.sha1, item.sha256)) {
                continue;
            }
            out.add(new PlannedFile(item, target));
        }
        return out;
    }

    /**
     * 文件名是不是禁用状态（.disabled 或旧版 .disable）
     *
     * @param file 本地文件
     * @return 带 .disabled / .disable 后缀时返回 true
     */
    private static boolean isDisabled(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(DISABLED_SUFFIX) || name.endsWith(LEGACY_DISABLE_SUFFIX);
    }

    /**
     * 本地已有的文件：原始名，或追加了 .disabled / .disable 后缀的禁用版。
     *
     * @param target 清单目标路径
     * @return 本地实际文件（含禁用副本）；不存在时返回 null
     */
    private static Path existingVariant(Path target) {
        if (Files.isRegularFile(target)) {
            return target;
        }
        for (String suffix : new String[]{DISABLED_SUFFIX, LEGACY_DISABLE_SUFFIX}) {
            Path candidate = withSuffix(target, suffix);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 给文件名追加后缀，如 `mods/a.jar` → `mods/a.jar.disabled`
     *
     * @param target 目标文件
     * @param suffix 追加的后缀
     * @return 追加后的路径
     */
    private static Path withSuffix(Path target, String suffix) {
        return target.resolveSibling(target.getFileName().toString() + suffix);
    }

    /**
     * 删除文件及它的停用副本；与 MML 的 `delete_with_disabled` 一致。
     *
     * 旧清单移除某条目后，原名和 `.disabled` / `.disable` 都应该一起消失，否则同一个模组会留下一份玩家不会加载的旧版本。
     *
     * @param target 目标文件
     */
    private static void deleteWithDisabled(Path target) throws IOException {
        Fs.deleteFile(target);
        Files.deleteIfExists(withSuffix(target, DISABLED_SUFFIX));
        Files.deleteIfExists(withSuffix(target, LEGACY_DISABLE_SUFFIX));
    }

    /**
     * 条目的内容哈希：SHA1 优先，没有时用 SHA256
     *
     * @param item 清单条目
     * @return SHA1；没有时用 SHA256
     */
    private static String contentHash(Manifest.FileEntry item) {
        return item.sha1.isEmpty() ? item.sha256 : item.sha1;
    }

    /**
     * 运行中的原始更新器 jar 对游戏目录的相对路径
     *
     * jar 不在游戏目录内、跨盘或找不到时返回空串——相对化会带 .. 或抛异常，而清单路径不允许 ..，永远不会与这种值相等。
     */
    private String selfJarRelative() {
        Path jar = Updater.originalJarPath();
        if (jar == null) {
            return "";
        }
        try {
            return options.gameDir.toAbsolutePath().normalize().relativize(
                    jar.toAbsolutePath().normalize()).toString().replace('\\', '/');
        } catch (RuntimeException e) {
            return "";
        }
    }

/** 有界面、允许交互时才弹窗；不要求具体窗口类型（从 update/ 包运行时类加载器分裂，instanceof 不可用） */
    private boolean canAsk() {
        if (!options.ask || !options.gui || ProgressWindow.guiUnavailable()) {
            return false;
        }
        try {
            return !GraphicsEnvironment.isHeadless();
        } catch (Throwable e) {
            // 图形环境不可用（安卓启动器里 cacio 尚未接管等）：按无界面继续
            return false;
        }
    }

/** 进度窗上的「自选模组」按钮：跨类加载器不能按类型接线，按文字在窗口树里定位 */
    private JButton findOptionalButton() {
        javax.swing.JFrame frame = ownerFrame();
        if (frame == null) {
            return null;
        }
        return findButtonByText(frame.getContentPane(), Text.of(Msg.OPTIONAL_MODS_BUTTON));
    }

    /**
     * 按文字在窗口树里找按钮。
     *
     * @param root 根容器
     * @param text 按钮文字
     * @return 找到的按钮；没有时 null
     */
    private static JButton findButtonByText(Container root, String text) {
        for (Component child : root.getComponents()) {
            if (child instanceof JButton
                    && text.equals(((JButton) child).getText())) {
                return (JButton) child;
            }
            if (child instanceof Container) {
                JButton found = findButtonByText((Container) child, text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

/** 找正在显示的进度窗当弹窗父窗口；没有时返回 null，对话框居屏幕中 */
    private static javax.swing.JFrame ownerFrame() {
        for (Window window : Window.getWindows()) {
            if (window instanceof javax.swing.JFrame && window.isShowing()) {
                return (javax.swing.JFrame) window;
            }
        }
        return null;
    }

    /**
     * 找本地已有文件（含禁用副本），路径非法时返回 null。
     *
     * @param path 清单相对路径
     * @return 本地文件；不存在或路径非法时 null
     */
    private Path existingVariantQuiet(String path) {
        if (path == null || path.isEmpty()) {
            return null;
        }
        try {
            return existingVariant(Fs.resolveSafe(options.gameDir, path));
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * --dry-run 时把自选模组的更新 / 跳过计划打出来
     *
     * @param current 当前清单
     */
    private void printOptionalPlan(Manifest current) {
        int enabled = 0;
        int disabled = 0;
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional) {
                continue;
            }
            if (Boolean.TRUE.equals(selections.get(item.path))) {
                enabled++;
            } else {
                disabled++;
            }
        }
        info(Text.of(Msg.OPTIONAL_APPLY_COUNT, enabled, disabled));
        for (Manifest.FileEntry item : current.files) {
            if (!item.optional) {
                continue;
            }
            info("  - " + (Boolean.TRUE.equals(selections.get(item.path))
                    ? Text.of(Msg.MARK_ENABLE) : Text.of(Msg.MARK_DISABLE)) + item.path);
        }
    }

    /**
     * 算出每个归档的解压计划。
     *
     * @param old 旧清单
     * @param current 当前清单
     * @param removedDirs 已删除的目录
     * @return 归档计划
     */
    private List<ArchivePlan> archivePlans(Manifest old, Manifest current, List<String> removedDirs) {
        Map<String, Manifest.ArchiveEntry> oldArchives = new HashMap<>();
        if (old != null) {
            for (Manifest.ArchiveEntry item : old.archives) {
                oldArchives.put(item.file, item);
            }
        }
        Set<String> skipped = new HashSet<>();
        for (Manifest.ArchiveEntry item : current.archives) {
            // 删除条目没有压缩包可省：每轮都要确认目标已经不在了
            if (item.action.isDelete()) {
                continue;
            }
            if (archiveUnchanged(oldArchives.get(item.file), item)) {
                skipped.add(item.dir);
            }
        }
        Set<String> cleared = new HashSet<>(removedDirs);
        for (Manifest.ArchiveEntry item : current.archives) {
            if (!item.action.isDelete() && !skipped.contains(item.dir) && item.deleteOld) {
                cleared.add(item.dir);
            }
        }
        List<ArchivePlan> out = new ArrayList<>();
        for (Manifest.ArchiveEntry item : current.archives) {
            boolean skip = !item.action.isDelete() && skipped.contains(item.dir);
            if (skip) {
                for (String ancestor : cleared) {
                    if (Fs.under(item.dir, ancestor)) {
                        skip = false;
                        break;
                    }
                }
            }
            out.add(new ArchivePlan(item, null, skip));
        }
        return out;
    }

    /**
     * 归档是否可直接跳过。
     *
     * @param old 旧归档条目
     * @param current 当前归档条目
     * @return 哈希一致且目录已存在时 true
     */
    private boolean archiveUnchanged(Manifest.ArchiveEntry old, Manifest.ArchiveEntry current) {
        // 删除条目没有压缩包，不能按「内容没变」跳过
        if (current.action.isDelete()) {
            return false;
        }
        if (old == null || !old.dir.equals(current.dir) || old.deleteOld != current.deleteOld) {
            return false;
        }
        String a = old.sha1.isEmpty() ? old.sha256 : old.sha1;
        String b = current.sha1.isEmpty() ? current.sha256 : current.sha1;
        if (a.isEmpty() || !a.equalsIgnoreCase(b)) {
            return false;
        }
        try {
            Path target = Fs.resolveSafe(options.gameDir, current.dir);
            return Files.isDirectory(target);
        } catch (IOException e) {
            return false;
        }
    }

    private void printPlan(Manifest current, Manifest old, Set<String> removedFiles,
                           List<String> removedDirs) {
        info(Text.of(Msg.PLAN_MANIFEST,
                current.name.isEmpty() ? Text.of(Msg.UNNAMED) : current.name, current.packVersion));
        info(Text.of(Msg.PLAN_REMOVE_FILES, removedFiles.size()));
        for (String path : removedFiles) {
            info("  - " + path);
        }
        info(Text.of(Msg.PLAN_REMOVE_DIRS, removedDirs.size()));
        for (String dir : removedDirs) {
            info("  - " + dir);
        }
        int archiveDeletes = 0;
        for (Manifest.ArchiveEntry item : current.archives) {
            if (item.action.isDelete()) {
                archiveDeletes++;
            }
        }
        if (archiveDeletes > 0) {
            info(Text.of(Msg.PLAN_ARCHIVE_DELETE, archiveDeletes));
        }
        info(Text.of(Msg.PLAN_CHECK_FILES, current.files.size(), current.archives.size()));
        if (current.base != null && (old == null || old.base == null)) {
            info(Text.of(Msg.PLAN_BASE, current.base.file));
        }
        // 外链基础压缩包只有 M²L 的在线导入会处理，这里说明一句免得以为漏同步
        if (current.base == null && !current.baseArchive.isEmpty()) {
            info(Text.of(Msg.BASE_ARCHIVE_NOT_SUPPORTED));
        }
    }

    /**
     * 算出本轮要应用的一次更新文件。
     *
     * 一次更新的条目被发布端移出了主清单，改为写在旁文件的 UpdateOnce 里，
     * 因此普通下载计划看不到它们，必须在这里单独组装。两类情况直接放行：
     * 规则与本轮清单对不上（旁文件记的指纹不同，通常是镜像滞后）、
     * 记录文件读不出来（无法确认哪些轮次已经做过）。
     *
     * @param current 本轮清单，用来核对旁文件的清单指纹
     * @param data 本轮实际收到的清单原始字节
     */
    private void prepareUpdateOnce(Manifest current, Manifest old) {
        pendingOnce.clear();
        pendingOnceDeletes.clear();
        pendingOnceArchives.clear();
        oncePaths.clear();
        if (current.sync.updateOnce.isEmpty()) {
            return;
        }
        // 这些路径不在主清单里，先记下来：旧清单差异删除不能碰它们
        for (Manifest.UpdateOnceRule rule : current.sync.updateOnce) {
            String key = Fs.pathKey(rule.file);
            if (!key.isEmpty()) {
                oncePaths.add(key);
            }
        }
        int applied = 0;
        int deletes = 0;
        for (Manifest.UpdateOnceRule rule : current.sync.updateOnce) {
            String key = Fs.pathKey(rule.file);
            // 轮次没有提高（旧清单里已经记着同一路径的同一轮）就跳过；不依赖额外的状态文件
            if (key.isEmpty() || !rule.enabled || rule.generation <= appliedGeneration(old, rule.file)) {
                continue;
            }
            // 删除条目：轮次到了就把客户端上的文件删掉，不下载
            if (rule.action.isDelete()) {
                if (inMainList(current, rule.file)) {
                    info(Text.of(Msg.UPDATE_ONCE_DELETE_IN_MAIN_LIST, rule.file));
                    continue;
                }
                pendingOnceDeletes.add(rule);
                deletes++;
                continue;
            }
            if (rule.archive) {
                Path dir;
                try {
                    dir = Fs.resolveSafe(options.gameDir, rule.path);
                } catch (IOException | RuntimeException e) {
                    info(Text.of(Msg.SYNC_RULES_BAD_PATH, rule.path));
                    continue;
                }
                Path temp = tempDir.resolve("once-" + pendingOnceArchives.size() + "-" + safeName(rule.file));
                pendingOnceArchives.add(new PendingOnceArchive(rule, temp, dir));
                applied++;
                continue;
            }
            Path target;
            try {
                target = Fs.resolveSafe(options.gameDir, rule.file);
            } catch (IOException | RuntimeException e) {
                info(Text.of(Msg.SYNC_RULES_BAD_PATH, rule.file));
                continue;
            }
            Path existing = existingVariant(target);
            if (existing != null && Downloader.matches(existing, rule.sha1, rule.sha256)) {
                // 内容已经是这一轮的了：不重复下载，下一轮旧清单会变成本轮清单，轮次自然推进
                info(Text.of(Msg.UPDATE_ONCE_ALREADY, rule.file, rule.generation));
                continue;
            }
            Manifest.FileEntry item = new Manifest.FileEntry(rule.file, "", "", rule.url,
                    rule.sha1, rule.sha256, false, rule.optional, "");
            pendingOnce.add(new PendingOnce(rule, item, onceTarget(rule, target, existing), key));
            applied++;
        }
        if (applied > 0) {
            info(Text.of(Msg.UPDATE_ONCE_PENDING, applied));
        }
        if (deletes > 0) {
            info(Text.of(Msg.UPDATE_ONCE_DELETE_PENDING, deletes));
        }
    }

    /**
     * 该路径是否还在主清单里。
     *
     * 删除条目只用于不在主清单的文件，否则会和普通同步互相覆盖。
     *
     * @param manifest 清单
     * @param path 清单相对路径
     * @return 在主清单里时 true
     */
    private static boolean inMainList(Manifest manifest, String path) {
        String key = Fs.pathKey(path);
        for (Manifest.FileEntry item : manifest.files) {
            if (key.equals(Fs.pathKey(item.path))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 旧清单里该路径已完成的最高轮次；没有记录时返回 0。
     *
     * @param old 旧清单，没有时 null
     * @param path 清单相对路径
     * @return 已完成轮次
     */
    private static int appliedGeneration(Manifest old, String path) {
        if (old == null) {
            return 0;
        }
        String key = Fs.pathKey(path);
        int best = 0;
        for (Manifest.UpdateOnceRule row : old.sync.updateOnce) {
            if (key.equals(Fs.pathKey(row.file))) {
                best = Math.max(best, row.generation);
            }
        }
        return best;
    }

    /**
     * 一次更新条目该落到哪个文件名：启用名还是 `.disabled`。
     *
     * 自选的一次更新条目不在主清单里，弹窗不会列它，所以 {@code selections} 通常没有记录。
     * 剩下两种依据：玩家在本轮弹窗里改过选择就用它；本地已有停用副本说明玩家停用过，
     * 此时必须写进停用副本，否则会同时留下启用与停用两份同样的文件。
     *
     * @param rule 规则
     * @param target 清单里的目标路径
     * @param existing 本地已有文件（含禁用副本）
     * @return 实际落盘路径
     */
    private Path onceTarget(Manifest.UpdateOnceRule rule, Path target, Path existing) {
        if (!rule.optional) {
            return target;
        }
        Boolean chosen = selections.get(rule.file);
        boolean enabled = chosen != null ? chosen : existing == null || !isDisabled(existing);
        return enabled ? target : withSuffix(target, DISABLED_SUFFIX);
    }

    /**
     * 玩家确认勾选后重新定位一次更新条目的落盘名。
     *
     * 弹窗是异步的，{@link #prepareUpdateOnce} 执行时选择可能还是上次记录的值；
     * 这里按最终选择再算一遍，避免玩家刚取消勾选却仍然装成启用。
     */
    private void retargetPendingOnce() {
        for (PendingOnce once : pendingOnce) {
            try {
                Path target = Fs.resolveSafe(options.gameDir, once.rule.file);
                once.target = onceTarget(once.rule, target, existingVariant(target));
            } catch (IOException | RuntimeException e) {
                // 路径不合法时保留原计划：下载阶段同样会再校验一次
            }
        }
    }



    /**
     * 把清单写到实例根：新清单进 `server.json`，上一份留成 `server.json.old`。
     *
     * 只在同步成功、所有文件落盘之后才写：中途失败时两份都不动，等于自然回滚。
     * `.old` 是下一轮「有哪些文件被删、一次更新做到第几轮」的对比依据，必须保留。
     *
     * @param data 清单原文
     */
    private void saveInstanceManifest(byte[] data) {
        Path target = options.baseDir.resolve("server.json");
        Path previous = options.baseDir.resolve("server.json.old");
        Path temp = options.baseDir.resolve("server.json.tmp");
        try {
            Files.createDirectories(options.baseDir);
            if (Files.isRegularFile(target)) {
                Files.copy(target, previous, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.write(temp, data);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.deleteIfExists(temp);
            info(Text.of(Msg.INSTANCE_MANIFEST_SAVED, target));
        } catch (IOException e) {
            info(Text.of(Msg.INSTANCE_MANIFEST_UNWRITABLE, target, reasonOf(e)));
        }
    }

    /**
     * 更新下载进度。
     *
     * @param done 已完成数
     * @param total 总数
     * @param detail 当前文件
     */
    private void progress(int done, int total, String detail) {
        if (!options.quiet && total > 0) {
            Log.info("[progress] " + done + "/" + total);
        }
        // 阶段带整体计数，细节行留给出当前文件名
        ui.stage(Text.of(Msg.DOWNLOADING_FILES_PROGRESS, done, total));
        ui.step(done, detail);
    }

    /**
     * 字节数的 MB 显示，与日志里的进度格式一致
     *
     * @param bytes 字节数
     * @return MB 文本
     */
    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
    }

    /**
     * 非静默模式写日志。
     *
     * @param message 内容
     */
    private void info(String message) {
        if (!options.quiet) {
            Log.info(message);
        }
    }

    /**
     * 按选项里的线程数并发下载
     *
     * 任一条失败就取消其余任务并抛出第一个错误，避免半套文件继续被解压。
     *
     * @param tasks 待下载条目
     * @param total 条目总数，进度按它报
     * @return 实际完成的条目数
     */
    private int downloadAll(List<DownloadTask> tasks, int total) throws IOException {
        if (tasks.isEmpty()) {
            return 0;
        }
        int threads = Math.max(1, Math.min(options.threads, tasks.size()));
        ExecutorService pool = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "mml-server-sync-download");
            thread.setDaemon(true);
            return thread;
        });
        AtomicInteger finished = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>(tasks.size());
        try {
            for (DownloadTask task : tasks) {
                futures.add(pool.submit(() -> {
                    Cancels.check();
                    String url = task.entry == null
                            ? task.url
                            : downloader.resolveFile(task.entry);
                    if (task.chunk == null) {
                        downloader.download(url, task.target, task.sha1, task.sha256);
                    } else {
                        downloader.download(task.chunk, url, task.target, task.sha1, task.sha256);
                    }
                    progress(finished.incrementAndGet(), total,
                            task.target.getFileName().toString());
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof CancelledException || cause instanceof SyncAbortException) {
                        throw (RuntimeException) cause;
                    }
                    if (cause instanceof IOException) {
                        throw (IOException) cause;
                    }
                    throw new IOException(cause == null ? Text.of(Msg.DOWNLOAD_FAILED) : cause.toString(), cause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(Text.of(Msg.DOWNLOAD_INTERRUPTED), e);
                }
            }
        } finally {
            pool.shutdownNow();
            try {
                pool.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // 半截文件保留：下次启动按 Range 续传；校验不过的会在下载器里自己删掉
        }
        return finished.get();
    }

/** 需要下载的一个文件：清单条目与落盘位置 */
    private static final class PlannedFile {
        final Manifest.FileEntry item;
        final Path target;

        PlannedFile(Manifest.FileEntry item, Path target) {
            this.item = item;
            this.target = target;
        }
    }

/** 本轮要解压的一个一次更新压缩包 */
    private static final class PendingOnceArchive {
        final Manifest.UpdateOnceRule rule;
        final Path temp;
        final Path target;

        PendingOnceArchive(Manifest.UpdateOnceRule rule, Path temp, Path target) {
            this.rule = rule;
            this.temp = temp;
            this.target = target;
        }
    }

/** 本轮要应用的一个一次更新文件 */
    private static final class PendingOnce {
        final Manifest.UpdateOnceRule rule;
        final Manifest.FileEntry item;
        final String key;
        /** 落盘位置；玩家确认勾选后可能被重算 */
        Path target;

        PendingOnce(Manifest.UpdateOnceRule rule, Manifest.FileEntry item, Path target, String key) {
            this.rule = rule;
            this.item = item;
            this.target = target;
            this.key = key;
        }
    }

/** 一个待下载条目 */
    private static final class DownloadTask {
        /// 直接可用的地址；为空时用 `entry` 解析平台地址
        final String url;
        /// 落盘位置
        final Path target;
        /// SHA1，空串表示不校验
        final String sha1;
        /// SHA256，空串表示不校验
        final String sha256;
        /// 清单里的文件条目；基础包与配置包为 null
        final Manifest.FileEntry entry;
        /// 分片描述；没有索引或索引里没这一条时为 null，按整件下载
        final ChunkIndex.Entry chunk;

        DownloadTask(String url, Path target, String sha1, String sha256, Manifest.FileEntry entry,
                     ChunkIndex.Entry chunk) {
            this.url = url;
            this.target = target;
            this.sha1 = sha1;
            this.sha256 = sha256;
            this.entry = entry;
            this.chunk = chunk;
        }
    }

    private static int depth(String path) {
        int count = 0;
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '/') {
                count++;
            }
        }
        return count;
    }

    private static String safeName(String name) {
        String out = name.replace('\\', '/');
        int slash = out.lastIndexOf('/');
        if (slash >= 0) {
            out = out.substring(slash + 1);
        }
        return out.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * 把清单参数转成 URL：本地路径转 file URI。
     *
     * @param value 清单地址或本地路径
     * @return 可下载地址
     * @throws IOException 路径非法时
     */
    private static String toUrl(String value) throws IOException {
        String text = value.trim();
        // Windows 盘符路径（D:\x、D:/x）不是 URL：交给下面的 scheme 正则会被当成「D:」协议
        if (Fs.isWindowsPath(text)) {
            return fileUri(text);
        }
        if (Fs.hasScheme(text)) {
            return text;
        }
        return fileUri(text);
    }

    /**
     * 本地路径转 file URI，相对路径按当前目录解析
     *
     * @param path 本地路径
     * @return file URI
     */
    private static String fileUri(String path) throws IOException {
        return Paths.get(path).toAbsolutePath().normalize().toUri().toString();
    }

    private static final class ArchivePlan {
        final Manifest.ArchiveEntry item;
        final Path temp;
        final boolean skip;

        ArchivePlan(Manifest.ArchiveEntry item, Path temp, boolean skip) {
            this.item = item;
            this.temp = temp;
            this.skip = skip;
        }
    }
}
