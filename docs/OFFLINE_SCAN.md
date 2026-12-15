# 翻页扫书 · Android 离线扫描与协作方案

2026-12-15 · 接口草案 v1 · 基线 `72d89c5` · 本文描述开发计划，未标明已实现的功能均待开发。

## 产品范围

手机固定在书籍上方。用户打开文档、连续翻页、只复核异常页，最后导出。扫描界面只放取景框、单页/双页、自动/手动、快门、缩略图和完成入口。正常页不弹窗。高级选项收起。借鉴 vFlat 的操作节奏，独立实现界面和算法。

- Android 7.0 起，沿用 Kotlin、CameraX。拍摄、分割、展平、识别和导出都在手机上运行。无账户、无远程推理、无 Send to PC。应用不上传样张、OCR 文本或日志。不接入商业应用的代码和权重。
- 保持 PDF、JPEG ZIP 两条导出路径。文字识别可选，默认关闭，缺少模型时仍可离线完成图片扫描和普通 PDF。系统文件选择器若指向云盘，应由用户自行选择，离线验收使用本机目录。
- 书籍模式允许增强、阴影修正。原彩模式保留印章、签字、批注，关闭擦除和内容填补。原始拍摄文件单独保留，重处理不覆盖。文档删除须明确确认。

## 当前能力与边界

| 基线已有 | 待解决 |
| --- | --- |
| PageTurnDetector 通过运动和稳定状态触发，已有防重复机制 | 把画面稳定与页面清晰分开判断，防止误拍和漏拍 |
| MainActivity.splitHalves 按宽度二等分，可反向排序 | 允许偏心书脊，保留手动分割，分别处理左右页 |
| PageStore 按文件名管理当前书的 JPEG 和缩略图 | 原始跨页、页序、版本、恢复和多文档隔离 |
| Exporter 直接嵌入 JPEG 或写 ZIP | 导出前完整性检查、可搜索中文 PDF |

本仓库与桌面 Python 版 book-scanner 独立。桌面 UVDoc、Tesseract、OCRmyPDF 的经验可用于对照测试，手机不依赖电脑、Python 服务或 Mac 的安装环境。

## 分工与改动范围

与 [PR #1](https://github.com/simonno1123/book-scanner-android/pull/1) 配套。PageProcessor 和书架已合入。后端 PR #2 提供独立坐标算法与测试，尚未接入拍照链路。

| 负责人 | 工作范围 | 首个交付 |
| --- | --- | --- |
| Codex · 端侧后端 | `processing/` 处理实现、`backend/` 纯算法、展平、质量检测、OCR 与测试 | BE-01 分页坐标计算与测试，BE-02 处理器接线及原图关联协议 |
| Claude Code · Android 前端 | MainActivity、CameraX、翻页检测、书架、存储、导出、构建发布 | UI-01 分割线与复核入口，使用临时样例状态 |
| 联调 | Claude Code 传入正向 Bitmap 和 ProcessOptions，Codex 在 PageProcessor 内调用算法。依赖、Manifest、构建配置变动在 PR 中说明 | 先保留当前中线逻辑作回退，再切换调用 |

双方从最新 main 分别创建 `codex/backend-*` 和 `claude/ui-*`，先同步 main，通过 Build APK 后再合并。接口变更随 PR 更新本页。开发记录包含提交、测试设备、已通过项和未验证项，禁止将真实案件材料提交到仓库。

## 第一轮接口约定（拟实现）

### BE-01 / UI-01

`app.bookscanner.backend.SplitPlanner.plan(width: Int, height: Int, splitAt: Float?, rightFirst: Boolean): List<PageRegion>`

- 输入为应用传感器方向和用户旋转后的正向原图。单页模式传 null。双页默认 0.5f，手调时传相对图像宽度的比例。镜头预览需去掉留白并反算裁切和旋转，不能直接用屏幕横坐标除以屏幕宽度。
- `PageRegion(left: Int, top: Int, right: Int, bottom: Int)` 使用左上包含、右下不包含的像素坐标。宽高必须为正，双页宽度至少 2；比例必须有限且在 (0,1) 内。无效值抛 IllegalArgumentException。分界点取 floor(width × splitAt)，限制在 1 到 width−1。右页优先只改变返回顺序。
- 样例：宽 1001、高 800，0.5f 时左右宽为 500、501。宽 1000，0.4f、右页优先，先返回 [400,1000)，再返回 [0,400)。单页不裁切。测试覆盖越界、NaN、极小尺寸和无重叠无缺列。
- 规划器只返回坐标，不解码或回收 Bitmap。由 Codex 在 processing/DefaultPageProcessor 中替换原有分割，保留缩放与调用方回收约定。Activity 不再裁切或反转。ProcessOptions 已有 splitAt，接入时使用该比例。自动估计书脊在后续提供，低置信度时提示复核，不静默切掉正文。

### BE-02 拍摄组和逐页结果（processing 包）

在后台使用独立的 `CaptureResults`，不改 PageProcessor / ProcessOptions。每个逻辑组持有一个实例，构造参数 `CaptureKey(captureId: String, revision: Long, firstPageId: String, secondPageId: String? = null)`。由存储层分配非空 ID，revision 从 0 或更大值开始。页 ID 按处理器输出顺序绑定（右页优先时第一项就是右页），不要根据之后的书架位置重新推断。重拍用新 captureId，重处理可复用原 ID。调用 `replace(key)` 保留有序逻辑页 ID，严格递增版本。新建、删页和拆组由存储层管理。

- `snapshot()` 返回 CaptureSnapshot（key、pages、needsReview、allReady）。`start(key)` 将整组 queued 转 processing。对每页调用 `finish(key, pageId, outcome)`，outcome 为 PageOutcome.Ready、Review(reason) 或 Failed(reason)。成功返回新快照，过期版本、重复回调、错页或非法状态返回 null，不发布。每页 PageResult 含 pageId、status、reason 和 actions，PageStatus 枚举名小写后为存储值。双页中一页失败，保留该页 failed，另一页成功也转 review，尚未结束的页继续处理。组内有异常即 needsReview，只有全部 ready 才 allReady。
- C-04 显示原因与 PageAction（CHECK、RETRY、RETAKE）。C-05 保存组键并按逻辑页 ID 原位替换。C-06 串行提交状态及文件，落盘前复核当前 key 和最新快照，过期临时文件丢弃。先暂存成品再报 Ready，处理器抛错时每个未完成页报 Failed，空列表仍按跳过撤销临时组。导出另核对成品完整性。结果通道只保存内存状态，不持有图片、不调度线程。重启时由存储层恢复清单，未完成任务用更高版本重新排队。

### 存储、导出与 OCR 联调目标

PR #1 的 process 只返回 List<Bitmap>，空列表表示跳过，异常表示失败。不能用空列表表示待复核。OCR、复核信息需要独立结果通道，按页及版本绑定。由 Claude Code 通过 BookStore/PageStore 管理文件，后端不直接写书架目录。

- captureId 关联原始拍摄，pageId 表示逻辑页，revision 标记重拍或重处理版本。页面列表显式排序。重拍替换原位置，旧任务不得覆盖新版本。双页拍摄的任一半失败时整组标记待复核。
- 先保存原图并原子提交清单，再在后台逐页处理。UI 观察状态 queued / processing / ready / review / failed，显示原因及可执行操作。OCR 单独记录 off / pending / done / failed，失败允许重试或明确改用普通 PDF。
- 导出以确认后的页序和版本快照为准。未完成或失败的页先提示，不静默漏页、不混入未分割原图。中断后清理半成品，原件保留。旧版 p_*.jpg 按文件名顺序导入，标注为历史成品，不宣称能恢复裁切前内容。

## 后续迭代与验收

1. **P0 连续扫描**。完成 BE-01、BE-02，增加重拍、撤销、插页和顺序调整。用 20 组模拟跨页验证左右顺序、误触、重启恢复、空间不足和半组失败。确认旧文档能打开及导出。
2. **P1 成像**。低分辨率预览检测边界、模糊、反光、遮挡和书脊。高清照片独立做透视校正及网格展平。先测试公开可用的端侧模型和传统方案，记录许可证、模型大小、延时、峰值内存和裁字率。置信度不足保留原图供调整。手指消除仅作为书籍模式可选项。
3. **P2 离线中文 OCR**。先比较 Android 可打包的中文识别引擎，如 PP-OCR 移动模型与随包中文 ML Kit。选型前核验授权、最低系统和完全断网可用性。输出文字、页内坐标及可用的置信度。将识别框映射到最终页，叠加不可见文字层，验证中文字体映射、搜索和复制。禁止静默联网回退。
4. **端到端验收**。飞行模式冷启动，测试平整书、厚书、偏心装订、表格和带模拟印章的样张。连续扫描 100 页，统计漏页、重页、误切、每页处理时间和内存；核对导出数量、顺序、中文姓名、日期、金额和编号。记录实测结果后再确定默认引擎与性能目标。

## 当前交接

BE-01、BE-01b、BE-02 已合入。C-04 已接入：拍照回调中用 CaptureResults 归并每页状态并写入 `status.txt`，处理器抛错时原图存为失败页；复核入口与导出检查读取该状态。C-05（双页成组重拍）、C-06（后台排队与重启恢复）待做。
