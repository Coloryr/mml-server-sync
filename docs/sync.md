# 同步规则

只读取 MML 生成的 `server.json`（`Files` / `Archives` / `Base` /
`Sync`），同步游戏目录；不兼容 HMCL `server-manifest.json` 或其他清单格式。

## 清单获取

协议里没有单独的指纹文件；先取同目录的 `server_info.json`（几 KB）：

- `server_info.json` 的 `Sha1` 与本地 `server.json` 一致 → 不下载清单，按「未变」处理；
- 取不到、没有 `Sha1` 或与本地不一致 → 下载整份清单（gzip），字节相同也按「未变」处理；
- `--force` 跳过上述判断，强制下载并比对。

清单源依次尝试，第一个取得到的胜出。

## 清单源与下载源

候选清单源 = 本地 `server.json`（或 `.old`）里的 `Sources` + 实例设置的 URL。
清单里自带的源会随清单保存在本地，主源挂掉时照样能用。

```json
"Sources": ["https://主站/server.json", "https://备用/server.json"],
"DownloadSources": [{ "From": "https://主站/desktop/", "To": "https://镜像/desktop/" }]
```

- `Sources`：顺序即优先级；404、返回网页、解析失败、超时都换下一个；
- `DownloadSources`：文件候选 = 各源映射后的地址 + 清单原地址（永远最后）；
  某个源连续 6 个文件失败 → 本轮放弃它；
- 两者都可以用命令行 / JVM 属性 / 环境变量手动追加（`--source`、`--mirror`），
  手动输入排在清单里的前面，优先级更高。

## 版本

清单里不再有 `Name` / `PackVersion`：包名与版本取自同目录的 `server_info.json`。
同步触发只看清单是否变化，不看版本号。

## 文件比对

`Files` 里的相对路径按 SHA-1 比对（条目没有 SHA-1 时用 SHA-256）：

- 本地缺失或哈希不同 → 下载；
- 本地一致 → 跳过。

禁用后缀也算「已安装」：`.disabled`（以及旧版 `.disable`）会被当作同一份文件按内容比对，
不会因为文件名变了就重新下载。

## 自选文件

带 `Optional` 的条目按本次选择决定是否下载：勾选 → 下载/更新；不勾选 → 本次跳过，
本地旧文件原样保留。落盘名见 [optional-mods.md](optional-mods.md)。

## 删除

旧清单有、当前清单没有的受管文件会删除：

- 删除原名及 `.disabled` / `.disable` 副本；
- 同一项目编号换了路径时删除旧路径；这次没勾选的自选文件除外；
- 配置压缩包条目从清单移除时**不会**删除已解压目录；
- 清单之外的用户文件不动；`--no-delete` 可只跳过删除。

整目录删除（空包墓碑、`Over=true` 覆盖、旧目录差异删除）走系统回收站。

## 配置压缩包

- 支持 zip / jar、tar、tar.gz / tgz；按目标目录深度从浅到深解压；
- `Archives` 的 `Action`：`extract`（缺省）下载解压；
  `deletePath` 删整个目录、`deleteFile` 删单个文件，都不下载、每轮都执行；
- `Over=true` 先清理旧目录再解压；
- 空压缩包 + `Over=true` = 显式删除该目录（墓碑包）；
- 同名、同目录、同哈希且目标目录还在时可以跳过。

## 基础包

只在第一次同步（旧清单没有 `Base`）时下载并解压到 `baseDir`；
MML 的 `server.json` / `game.json` / `icon.png` 等元数据不会被基础包覆盖。

清单带 `BaseArchive`（外链基础压缩包）时本同步器不处理，只记一条日志：
那份压缩包只有 M²L 的在线导入会下载并建实例，MMC / HMCL 玩家需要发布方改用 `base.zip`。

## 大文件分片

分片索引写在清单顶层的 `Chunks` 里（不再有 `server.json.chunks.json`）：

```json
"Chunks": {
  "Version": 1,
  "WholeFileSources": ["bulk.example.com"],
  "Files": { "mods/big.jar": { "Size": 10346326, "Sha256": "…", "ChunkSize": 8388608, "Parts": [ … ] } }
}
```

- 片地址 = 候选发布根 + `chunks/<整件 SHA-256>/<片大小>/000001.part`；
- 逐片校验长度与 SHA-256，拼完校验整件才原子替换；
- `Version` 不认识 → 整段忽略；单条不合法 → 只让该文件整件下载；
- 候选分片全失败 → 清单原地址整件下载。

## 一次更新

规则写在清单顶层的 `UpdateOnce` 里（不再有 `server.json.sync.json`）：

```json
"UpdateOnce": [
  { "File": "config/once.cfg", "Generation": 2, "Enabled": true,
    "Url": "https://…/files/config/once.cfg", "Sha1": "…" },
  { "File": "config/old.cfg", "Generation": 1, "Enabled": true, "Action": "delete" }
]
```

- 轮次判定不需要状态文件：旧清单（本地 `server.json`）里同一路径的
  `Generation` ≥ 当前轮次就跳过；
- 成功同步后本地清单换成本轮清单，轮次自然推进，不会重复下发；
- 玩家删除文件但轮次没提高 → 不补；提高轮次 → 重新下发；
- `Action` 缺省是 `add`（下载并写入）；`delete` 只带 `File` / `Generation`，
  轮次到了把客户端上的文件（含 `.disabled` / `.disable` 副本）删掉，不下载，
  也不需要 `Url`；
- `delete` 可以再带 `Sha1` / `Sha256`：填了就只删内容匹配的那一份，对不上保留本地文件
  并记一条日志；两个都留空时按路径直接删；
- `Archive: true` 的添加条目不落成文件：下载到临时文件后按 `Path` 解压到游戏目录；
  `Over: true` 时先移走目标目录再解压，压缩包本身不会留在实例里；
- 删除条目的路径如果还在 `Files` 里就跳过，交给普通同步处理；
- 这些路径不在 `Files` 里，不参与普通比对、自选改名与删除。

## 状态文件

默认状态目录 `<game-dir>/.mml-server-sync`：

```text
optional-state.txt    自选文件选择记录
optional-prompt.txt   「以后不再显示」标记
mml-server-sync.log   同步日志
tmp/                  配置包 / 基础包下载中转
```

实例根只保留两份清单：

```text
server.json       当前清单
server.json.old   上一份清单（差异对比、一次更新轮次、手动回滚）
```

`server.json.old` 在每次写新清单前由旧的 `server.json` 复制而来；同步失败时两份都不动。
不再有 `last-manifest.json`、`last-manifest-source.txt`、`failed-sources.txt`、
`update-once-state.json`。

## 下载与落盘

- 单文件先写 `<目标>.part`，边下边算 SHA-1 / SHA-256，校验通过后原子替换；
- 支持断点续传：失败或取消保留 `.part`，下次带 `Range` 续下；
  服务端不支持 Range（回 200）时整份重下，回 416 时作废重来；
- 清单类请求默认请求 gzip；文件下载不请求压缩；
- 配置压缩包与基础包先下到 `tmp/` 再解压；解压不是原子操作。

## 已知边界

- 不会安装 Java、加载器或游戏本体；
- 不回写实例版本 / 加载器，也不维护在线信息与 `mml-link`；
- 压缩包支持 zip / tar / tar.gz，不支持 tar.xz / 7z；
- 没有 `server.json.sha1`：每次启动都会下载清单。
