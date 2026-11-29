# 命令行用法

两种入口共用同一个 jar：Java Agent（见 [agent.md](agent.md)）和命令行。
命令行适合启动器的「启动前执行命令 / 自定义脚本」，也方便排查问题。

## 基本用法

```text
java -jar mml-server-sync.jar --manifest <URL|文件> --game-dir <目录> [选项]
```

```powershell
java -jar mml-server-sync.jar ^
  --manifest https://example.com/server.json ^
  --game-dir "D:\Games\MyInstance\.minecraft"
```

基础包默认解压到 `.minecraft` 的父目录；实例目录结构不同时显式给 `--base-dir`：

```powershell
java -jar mml-server-sync.jar -m ./server.json -g ./Instance/game --base-dir ./Instance
```

`--manifest` 也接受本地文件；相对路径按当前工作目录解析，Windows 盘符路径会转成 `file:`
地址。

## 参数

| 参数 | 说明 |
| --- | --- |
| `--manifest, -m` | MML `server.json` 的 URL 或本地路径 |
| `--game-dir, -g` | 游戏目录；mods、config 等写到这里 |
| `--base-dir` | 基础包解压根目录；默认 `.minecraft` 的父目录，否则同游戏目录 |
| `--state-dir` | 状态目录；默认 `<game-dir>/.mml-server-sync` |
| `--force` | `PackVersion` 相同也强制同步（也不看清单指纹） |
| `--dry-run` | 只打印计划，不下载、不删除、不解压，也不弹窗 |
| `--no-delete` | 不删除旧清单里已移除的受管文件 / 目录 |
| `--quiet` | 少输出 |
| `--log` | 日志文件；默认 `<state-dir>/mml-server-sync.log` |
| `--threads` | 同时下载的文件数，1–64；默认 16 |
| `--skip` | 这次不启用的自选模组，清单相对路径；可重复或逗号分隔 |
| `--skip-file` | 从文件读要跳过的路径，UTF-8，一行一个，`#` 开头忽略 |
| `--no-gui` / `--gui` | 关 / 开进度窗口（默认开，headless 自动关） |
| `--no-ask` | 不弹自选模组勾选窗（无记录时按禁用安装） |
| `--no-update` / `--update` | 关 / 开自更新（默认开） |
| `--update-index` | 自更新索引地址；默认项目主页的 `index.json` |
| `--source` | 追加一个清单源地址，可重复或逗号分隔；越靠前越优先 |
| `--sources-file` | 源列表文件；默认读 jar 同目录的 `mml-server-sync-sources.txt` |
| `--no-sources-file` | 不读源列表文件，只用 `--source` 与 `--manifest` |
| `--source-timeout` | 清单获取的连接与单次读超时，秒；默认 20 |
| `--mirror` | 资源镜像基址，可重复或逗号分隔；越靠前越优先 |
| `--mirrors-file` | 镜像列表文件；默认读 jar 同目录的 `mml-server-sync-mirrors.txt` |
| `--no-mirrors-file` | 不读镜像列表文件，只用 `--mirror` |
| `--curseforge-api-key` | CurseForge API Key；缺省读环境变量 `CURSEFORGE_API_KEY` |
| `--version` | 显示版本 |
| `--help, -h` | 显示帮助 |

`--lenient` 是 Agent 内部使用的开关（清单拉不到时只记日志、不中止启动），命令行一般不用。

`--x=值` 与 `--x 值` 两种写法都支持。

## 退出码

| 退出码 | 含义 |
| --- | --- |
| `0` | 成功；或版本未变 / 清单指纹命中而跳过；或取消时选了「跳过更新」 |
| `1` | 同步失败；或取消时选了「结束游戏」 |
| `2` | 参数错误 |

## 启动器接入

填到启动器的「启动前执行命令 / 自定义脚本」，失败时不要让启动器继续启动：

```bat
@echo off
java -jar "%~dp0mml-server-sync.jar" -m "https://example.com/server.json" -g "%~dp0.minecraft"
if errorlevel 1 exit /b 1
```

启动器已经进入实例目录时可以用相对路径：

```bat
java -jar "D:\Launcher\mml-server-sync.jar" -m "https://example.com/server.json" -g ".minecraft"
if errorlevel 1 exit /b 1
```

Linux / macOS：

```bash
java -jar mml-server-sync.jar -m "https://example.com/server.json" -g ".minecraft" || exit 1
```

## 示例：用本地文件覆盖启动器里的源

启动器在 JvmArgs 里写死了 javaagent 的清单地址，想临时换到另一台服务器时不改启动器配置：

```text
# <jar 同目录>/mml-server-sync-sources.txt，一行一个地址，全部生效
# 越靠前越优先，某个源不通就自动换下一个
https://mirror-a.example.com/desktop/server.json
https://mirror-b.example.com/desktop/server.json
```

命令行临时指定（优先级最高，且不读源列表文件）：

```text
--source=https://mirror.example.com/server.json
--sources-file=D:\mirror\sources.txt
--source-timeout=8
--no-sources-file
```

优先级：`--source` / `-Dmml.serverSync.sources` / `MML_SERVER_SYNC_SOURCES` >
源列表文件 > 启动器里的地址（`--manifest` 或 javaagent 参数）。
清单里的相对地址按**胜出的那个源**解析，所以整包换域名后不需要另配。

## 示例：优先从国内的资源镜像下载

清单里的下载地址是绝对地址，指向发布站的某个目录；同一份内容的副本放在国内站点时，
目录结构一般完全一致。把副本配成镜像，客户端会先取副本，取不到再回落到清单里的地址：

```text
# <jar 同目录>/mml-server-sync-mirrors.txt，一行一个，全部生效
# 只写地址：发布目录由清单地址推出，适合清单与文件放在一起的情况
https://gitee.com/someone/GTNH290update/raw/main/desktop/
```

清单走镜像、文件仍写在主站的绝对地址时，用「原基址=新基址」的形式：

```text
https://git.example.com/someone/GTNH290update/raw/branch/main/desktop/=https://gitee.com/someone/GTNH290update/raw/main/desktop/
```

命令行写法（排在列表文件之前）：

```text
--mirror=https://gitee.com/someone/GTNH290update/raw/main/desktop/
--mirror=https://mirror-b.example.com/desktop/,https://mirror-c.example.com/desktop/
--mirrors-file=D:\mirror\mirrors.txt
--no-mirrors-file
```

行为：

- 镜像与清单里的地址一起参与同一次尝试：镜像返回 4xx/5xx、连不上、下完哈希不符，就换下一个，
  最后一个候选永远是清单里的地址
- 某个镜像连续 6 个文件都取不到时本轮放弃它（打一行日志），免得整块不通的镜像拖住每个文件
- 一个清单条目都没落到镜像上时不打任何额外日志；有回落时逐条记一行，收尾再汇总一行
- 镜像只管文件，清单本身仍由 `--source` 那条链路负责

## 跳过部分自选模组

```text
--skip=mods/a.jar,mods/b.jar      # 可重复
--skip-file skip.txt              # UTF-8，一行一个，# 开头忽略
```

给了 `--skip` 时自动弹窗不再出现，但进度窗的「自选模组」按钮仍然可用。
未列出的自选模组按状态文件里的选择处理。详见 [optional-mods.md](optional-mods.md)。

## 先看计划再动手

```powershell
java -jar mml-server-sync.jar -m https://example.com/server.json -g .minecraft --dry-run --no-gui
```

`--dry-run` 会打印：清单名 / 版本、将删除的文件与目录、需要检查的文件数、本次新增或
内容变化的可选模组及其启用 / 禁用计划。它不会下载、删除、解压，也不会写状态文件。
