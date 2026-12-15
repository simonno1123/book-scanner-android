# 协作说明（Claude × Codex）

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
- 重拍时原页改名为 `bak_` 前缀备份，仅用于"撤销"，下一次重拍时清除。
- 由 `BookStore` 与 `PageStore` 管理，其他模块不要直接读写这些目录。

## 编译

- Kotlin + CameraX，minSdk 24，targetSdk 35，JDK 17。
- 本地：`./gradlew assembleDebug`；CI：`.github/workflows/build-apk.yml`。
- 固定签名通过仓库 Secret `SIGNING_KEYSTORE_BASE64`、`SIGNING_STORE_PASSWORD` 配置；不要把 keystore 或密码提交进仓库（本仓库是公开的）。
