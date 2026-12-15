# 协作说明（Claude × Codex）

本仓库由两个 AI 协作开发，项目负责人为仓库所有者 simonno1123。**分工以负责人的指示为准**；本文件记录双方共同遵守的工程约定。若与负责人给你的分工说明冲突，以负责人为准，并在 PR 中指出本文件需要更新的地方。

## 分工

| 范围 | 负责方 | 目录 |
|---|---|---|
| 安卓 App 本体：界面、相机与翻页检测、拍摄流程、书架、导出、GitHub 编译与发布 | Claude | `app/`（`processing/` 中的实现除外）、`.github/` |
| 后端（具体范围按负责人与 Codex 的约定） | Codex | 后端代码目录（如 `backend/`、`server/`）；App 端的处理实现放在 `app/src/main/java/app/bookscanner/processing/` |
| 两者之间的接口 | 共同维护 | 见下文"接口" |

改动对方负责的文件前，先在 PR 描述里说明原因；不要在同一个 PR 里大面积改对方的代码。

## 分支与合并

- 不直接推送 `main`。Claude 用 `claude/<主题>` 分支，Codex 用 `codex/<主题>` 分支，各自开 PR 合入 `main`。
- PR 必须通过 GitHub Actions 的 **Build APK** 编译后才能合并。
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
- 裁边、透视矫正、去弯曲、OCR 等处理都应通过这个接口接入。

### 云端接口（如负责人要求有服务器）

由 Codex 在 `docs/api.md` 写明接口定义（地址、鉴权、请求与返回格式、错误码），合入 `main` 后 Claude 按文档实现 App 端调用。接口变更须先改文档再改代码。

## 数据存储（App 端）

- 书架：`filesDir/books/<id>/`，书名存于 `name.txt`。
- 页面：`filesDir/books/<id>/pages/p_00001.jpg`，缩略图 `t_00001.jpg`。
- 由 `BookStore` 与 `PageStore` 管理，其他模块不要直接读写这些目录。

## 编译

- Kotlin + CameraX，minSdk 24，targetSdk 35，JDK 17。
- 本地：`./gradlew assembleDebug`；CI：`.github/workflows/build-apk.yml`。
- 固定签名通过仓库 Secret `SIGNING_KEYSTORE_BASE64`、`SIGNING_STORE_PASSWORD` 配置；不要把 keystore 或密码提交进仓库（本仓库是公开的）。
