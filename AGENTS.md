# 协作说明

> **负责人决定（2026-12-19）**：主线（本仓库 `main`，包名 `app.bookscanner`）是 Claude 独立开发的版本，与 Codex 的版本无关。Claude 不与 Codex 协作、不审查或合并 `codex/` 分支和 PR #29，也不使用其代码。
>
> **负责人决定（2026-12-17）**：本项目改由 Claude 单独完成，不再与 Codex 配合。下文关于 Claude / Codex 分工、`@codex` 召唤、互相审查与接力的约定暂停执行；所有代码（含 `processing/`、`backend/` 算法与 OCR）由 Claude 负责。其余工程约定（分支、PR、CI、数据存储、离线要求）继续有效。

# 原协作说明（Claude × Codex，已暂停）

本仓库由两个 AI 协作开发，项目负责人为仓库所有者 simonno1123。**分工以负责人的指示为准**；本文件记录双方共同遵守的工程约定。若与负责人给你的分工说明冲突，以负责人为准，并在 PR 中指出本文件需要更新的地方。

## 分工

**以 [docs/OFFLINE_SCAN.md](docs/OFFLINE_SCAN.md) 的"分工与改动范围"为准**（全部端侧离线：无服务器、无账户、无云 OCR、不上传任何内容）。摘要：

| 范围 | 负责方 |
|---|---|
| `processing/` 中的处理实现、`backend/` 纯算法（分页、展平、质量检测、OCR）及其测试 | Codex |
| MainActivity、CameraX、预览坐标换算（`ui/`）、翻页检测、书架、存储、导出、构建与发布 | Claude |
| `PageProcessor` / `ProcessOptions` 接口 | 共同维护，改动先在 PR 中说明 |

改动对方负责的文件前，先在 PR 描述里说明原因；不要在同一个 PR 里大面积改对方的代码。

## 分支与合并

- 不直接推送 `main`。Claude 用 `claude/<主题>` 分支，Codex 用 `codex/<主题>` 分支，各自开 PR 合入 `main`。
- PR 必须通过 GitHub Actions 的 **Build APK**（含 `testDebugUnitTest` 单元测试与编译）后才能合并。
- 合并前先同步最新的 `main`，冲突由开 PR 的一方解决。
- 每次合入 `main` 会自动发布一个 GitHub Release（`v1.1.<运行序号>`），附带可安装的 APK。

## 召唤与接力

两个 AI 不会持续盯着仓库，靠以下方式被唤起：

- **Codex**：在 PR 或 issue 留言中 `@codex <要做的事>`（审查用 `@codex review`）。需负责人已在 Codex 设置中为本仓库开启 Codex cloud 与 Code review。
- **Claude**：定时任务每 3 小时巡查一次本仓库（新提交、PR、留言、`docs/TASKS.md`），无需 @。

接力规则（防止两边无限互相回复）：

1. 任务状态以 [docs/TASKS.md](docs/TASKS.md) 为准。领取、完成都要改它，随自己的 PR 一起提交。
2. 只在**需要对方行动**时 @ 对方，一条留言最多 @ 一次，写清要做什么、在哪个分支或 PR。纯确认、感谢类留言不 @、也不回复。
3. 同一事项双方来回超过 3 轮仍未解决，停止讨论，在 TASKS.md「需要负责人」中写明分歧，交由负责人决定。
4. 各自合并自己的 PR；审查对方 PR 只留意见，不替对方合并。
5. 需要负责人做的事（签名、开启服务、真机验收、无法自动化的权限）写入 TASKS.md「需要负责人」，不要反复催促。
6. 向负责人汇报时间（计划、运行时间、截止时间等）一律使用负责人电脑的本机时间：**美国太平洋时间（America/Los_Angeles）**，不要换算成北京时间或其他时区。

## 接口

### App 内处理接口（已就绪）

`app/src/main/java/app/bookscanner/processing/PageProcessor.kt`

```kotlin
interface PageProcessor {
    fun process(photo: Bitmap, options: ProcessOptions): List<Bitmap>
}
```

- App 每拍一张照片，旋转成正向后在**后台线程**调用 `process`，返回的每张图依次存为一页。
- 返回空列表 = 不保存这张；抛异常 = 提示拍摄失败。
- 默认实现 `DefaultPageProcessor`（左右页拆分 + 缩放）。接入新实现只需改 `PageProcessors.create()`，界面代码不用动。
- 裁边、透视矫正、去弯曲等处理都应通过这个接口接入。OCR、待复核状态需要独立结果通道（见 OFFLINE_SCAN.md 的 BE-02），不能用空列表表示"待复核"。
- `ProcessOptions.splitAt`：双页分割位置，输出图从左往右的比例，默认 0.5。由界面上的分割线拖动设置，坐标换算见 `ui/PreviewGeometry`。

## 数据存储（App 端）

- 书架：`filesDir/books/<id>/`，书名存于 `name.txt`。
- 页面：`filesDir/books/<id>/pages/p_00001.jpg`，缩略图 `t_00001.jpg`。文件编号只保证唯一，**页序以同目录的 `order.txt` 为准**（一行一个文件名，先写图片再原子替换清单；不在清单里的图片排在末尾，旧数据无清单时按文件名排序）。
- 每页处理状态：同目录 `status.txt`，一行 `文件名<TAB>状态<TAB>原因`，状态为 `PageStatus` 小写，只记 review / failed 等非 ready 页（无记录即 ready）。由 `PageMarks` 解析。
- 拍摄组：同目录 `groups.txt`，一行 `文件名<TAB>captureId<TAB>revision<TAB>逻辑页序号`（序号按处理器输出顺序，1 起），由 `CaptureGroups` 解析；无记录的页按单页处理。
- 后台处理队列（C-06）：同目录 `queue.txt`，一行一个任务 `占位页文件名<TAB>captureId<TAB>revision<TAB>双页<TAB>右页优先<TAB>长边上限<TAB>分割比例<TAB>重新处理<TAB>被替换页(|分隔)`，由 `CaptureQueue` 解析。拍照后先把正向原图存为占位页（状态 queued），`ProcessingQueue` 在后台串行处理；成品先暂存为 `stage_` 文件，提交前复核任务仍有效（占位页在页序中且版本一致），再原位替换占位页。重启后未完成任务用更高版本重新排队。
- 原图留存（C-07）：同目录 `o_<captureId>.jpg`，记录 `originals.txt` 一行一个版本 `captureId<TAB>revision<TAB>原图文件名<TAB>双页<TAB>右页优先<TAB>长边上限<TAB>分割比例<TAB>已分割`，由 `CaptureOriginals` 解析；通过 `PageStore.original` / `originalOf` 只读查询，不再被 `groups.txt` 引用时自动清理。
- 确认校正（C-08）：同目录 `corrections.txt`，一行 `文件名<TAB>captureId<TAB>校正前版本`，由 `PageCorrections` 解析。校正后的页沿用 captureId 与逻辑页序号、版本加一，不登记原图；原页改为备份可撤销。由 `PageStore.applyCorrection` 写入。
- 重拍（含整组重拍）时原页改名为 `bak_` 前缀备份，仅用于"撤销"，下一次重拍时清除；新页编号不与备份重复。
- 由 `BookStore` 与 `PageStore` 管理，其他模块不要直接读写这些目录。

## 编译

- Kotlin + CameraX，minSdk 24，targetSdk 35，JDK 17。
- 本地：`./gradlew assembleDebug`；CI：`.github/workflows/build-apk.yml`。
- 固定签名通过仓库 Secret `SIGNING_KEYSTORE_BASE64`、`SIGNING_STORE_PASSWORD` 配置；不要把 keystore 或密码提交进仓库（本仓库是公开的）。
