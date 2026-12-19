# BookScanner 工程约定

本文件仅描述 codex/whole-book-scan 独立对照分支，不改变主线维护安排。按负责人最新安排，Codex 在此分支独立维护相机、端侧算法、存储、导出与测试。历史文档中的双人分工和接力规则不再适用。不发起跨助手协作。仅在设备本地处理，无账户、无服务器、无云 OCR、不上传任何拍摄内容。

- 从最新 main 建 codex/ 分支，走 PR。合并前同步主干，Build APK 的测试和编译必须通过。
- 成像改动还须通过 Android 模拟器测试。只用可公开的测试素材。真机样张、诊断日志不进入仓库和 CI。
- 主干会自动发布，IMG-01 实拍效果未验收前保留在分支；不将模拟器结果等同于真机合格。
- 任务状态见 docs/TASKS.md。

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
