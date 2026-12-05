# mml-server-sync 仓库约定

## 版本号

- 版本号只在**发新版本**时由维护者确定；平时的修复、改进、新功能一律写进当前未发布的版本。
- 不要自行推进版本号：不改 `build.gradle` 的 `version`、`Main.VERSION`，也不改 `README.md`
  里的「当前版本」。确实需要换版本时先与用户确认。
- 三处版本号必须一致：`build.gradle` 的 `version` 与 `Main.VERSION` 由 `releaseIndex` 校验，
  不一致会直接失败；`README.md` 与 `docs/build.md` 的示例也要跟着当前版本。
- 更新记录写进 `CHANGELOG.md` 当前版本的小节（按「新增 / 改进 / 修复」归类），
  不新增版本标题、不改已有版本标题的日期；版本发布时才动版本号。
