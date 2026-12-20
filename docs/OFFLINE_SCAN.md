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

### BE-03 离线成像后端（PR #12）

**选型记录（2026-12-15）**。[PaddlePaddle/UVDoc 模型卡](https://huggingface.co/PaddlePaddle/UVDoc) 标 Apache-2.0。[PaddleOCR 官方表](https://www.paddleocr.ai/main/en/version3.x/pipeline_usage/OCR.html) 列出模型 30.3 MB、高性能模式 CPU 869.82 ms。该数值不能外推到 Android，目标机峰值内存、运行库体积、延迟和裁字率未知。暂不打包权重或推理库，也不运行远程服务。当前纯 Kotlin 实现新增模型 0 B。检测按像素线性扫描，预览亮度数组至多 384² 字节，另有缩放图和网格。校正主缓冲预算为 4 ×（源像素数 + 输出像素数 + 输出宽度）字节，4000×3000 同尺寸约 96 MB，另计已有 Bitmap、行对齐、网格与运行时开销。预算不代表可用堆或实测峰值。

- 预览用 `PaperAnalysis.inspect(luma, width, height)`，传正向紧密排列的单页 Y 字节，宽高各 32..512。跨页先用 `spine` 提议分割比例，null 或手动指定时保留既有设置。不要覆盖手动分割线。
- 后台对每张输出调用 `PageImaging.inspect(page)`，用 `PaperReport.outcome()`（processing 包扩展）取得 Ready 或带原因的 Review。存储失败、缺页等优先按 Failed。单页建议框为归一化像素中心坐标，左上起顺时针，弯曲量为上下缘中点相对直线的纵向偏移。无可用框时仅提示复核。
- 保留原图并由用户确认边界后，再对同方向、同裁区的高清软件 Bitmap 调用 `PageImaging.correct(page, confirmed, budgetBytes)`。输出为新的不透明 ARGB 图，由调用方回收。网格越界、折叠或主缓冲预算不足返回 null，保留输入并提示复核。异常仍按 BE-02 失败处理。单应变换叠加上下缘抛物线偏移，32×32 网格反向采样，不擦除或填补。
- 当前适用于深色桌面、亮纸、轻度弯曲。中央分块检测高光和暗块，利用相邻亮度差与二阶差分估计模糊。白底满幅、插图、边缘遮挡、阴影、复杂书脊和无纹理页可能误判或漏检。BE-03b 接入自动标记，仍不自动裁切。
- JVM 合成样张覆盖矩形、曲边、梯形、局部高光、暗块、软硬边缘、书脊歧义、像素插值与预算。尚无 Android 实测。真机用同一组模拟样张分别记录预览、校正的中位与 P95 耗时、峰值 PSS、误报和裁掉正文的页数占比。与 UVDoc 比较前需另核对移动端运行库授权与兼容性。

### C-07 原图保留（BE-03b 前置）

由 `PageStore` 管理，后端只读，不直接读写书目录。

- **留存时机**。普通拍摄处理成功提交后，占位原图（正向、未缩放、JPEG 质量 95）改名为 `o_<captureId>.jpg`；处理器抛错时页本身就是原图，另复制一份。处理器返回空列表（跳过）不留存。过期任务（撤销、删除、重拍后）结果丢弃，不登记原图。仍在排队或处理中的拍摄还没有原图记录。
- **记录**。`originals.txt` 一行一个版本：`captureId<TAB>revision<TAB>原图文件名<TAB>双页<TAB>右页优先<TAB>长边上限<TAB>分割比例<TAB>已分割`，由 `CaptureOriginals` 解析。一个 captureId 只有一份原图文件。
- **查询**。`PageStore.original(captureId, revision): PageStore.Original?`，`PageStore.originalOf(page: File): PageStore.Original?`（按 `groups.txt` 中该页当前的 captureId、revision）。`Original(file, captureId, revision, options: ProcessOptions, derived: Boolean)`。`file` 只读，不得改写、移动或删除；解码出的位图由调用方回收。
- **还原同一页**。`derived = true` 时，该版本的页是用 `options`（`splitSpread`、`rightFirst`、`splitAt`、`maxEdge`）从原图处理得到的，页在组内的逻辑页序号取 `groups()[page.name].slot`（1 起，按处理器输出顺序，右页优先时 1 是右页）。用 `SplitPlanner.plan(原图宽, 原图高, splitAt 或 null, rightFirst)[slot-1]` 即得该页在原图中的区域。`derived = false` 表示处理失败，页本身就是未分割原图，`options` 只是当时尝试的设置。
- **重新处理**。复核入口的重新处理沿用 captureId、版本加一，不改写原图。上一版本已分割时，新版本沿用原来的分割参数（重新处理只针对这一页，原图到该页的映射不变）；上一版本是失败页且这次处理成功时，新版本记录这次的参数并标为已分割；再次失败或被跳过时原样沿用上一版本。撤销重新处理后恢复的页仍可按其版本查到原图。注意：重新处理的输入仍是该页本身，不是原图。
- **重启**。中断的任务以更高版本重新排队，完成后按新版本登记；旧版本没有记录。
- **清理**。原图随引用它的页存在：同组页全部删除、重拍备份被清除、撤销重拍时新拍摄的页被删除后，不再被 `groups.txt` 引用的原图及记录一并删除；没有记录的 `o_` 文件（如断电残留）也会清除。撤销重拍前，被替换页的原图保留。
- **旧页**。C-07 之前拍摄的页、导入的旧版页、以及旧版失败页没有原图，查询返回 null。确认校正此时应退回使用当前页图像，或提示"此页没有原图，可重拍"，不得宣称能恢复裁切前内容。
- **空间**。每拍一张多占一份原图（约 4000×3000、质量 95，估约 5 MB）。存储空间提示（C-01）已计入。导出不包含原图。

### BE-03b 质量复核与确认校正（PR #17，基线 0c1e01e）

- BE-05 起默认处理器在增强前检测，ProcessingQueue 按输出顺序在暂存后归并结果，异常时保留成品并转待复核，CaptureFlow 优先处理缺页、处理失败。沿用原有复核和确认正常入口。检测不更改原图、手动分割或成品。边界缺失也会标记，满幅页可能误报。
- C-08 已接入确认界面。后台在显示预览前调用 processing 包的 `OriginalCorrection.open(store, page)` 绑定该页。无原图、任务进行中、页面已删除时返回 null。用 `preview()` 读取未裁边的原始逻辑页预览，`PageImaging.inspect` 的 frame 仅作建议，用户核对或调整后才调用该实例的 `render(confirmed, budgetBytes)`。坐标相对该页图像内容，排除预览留白。失败页使用整幅未分割图。
- 从原图仅解码该逻辑页，不套用缩略尺寸。主缓冲预留 12 × 宽 × 高 + 4 × 宽 字节，另留解码器、预览和系统开销。返回 null 时不替换页面。成功返回的新 Bitmap 由调用方回收。保存由 PageStore 负责，提交时在同一锁内复核 `isCurrent()`，并检查目标版本，过期丢弃。保留原图、组内序号及撤销能力。已校正成品不可再次直接作为原始坐标预览。
- JVM 覆盖逻辑页、手调分割、预算、异常优先级。未接真机，未验证区域解码、内存峰值或实际误报。用模拟材料按单页、双页、满幅及深色桌面分组，记录正常页被误标数/正常页数、裁字页数/校正页数、检测及校正各自耗时中位数和 P95、峰值 PSS，另测预览期间重拍或删除。

### C-08 复核页确认校正（界面与保存）

- **入口**。「更多 → 待复核」点选一页 →「校正边界（预览后确认）」，待复核页与失败页都有。排队或处理中的页、已校正的页不能进入。
- **预览**。后台先 `OriginalCorrection.open(store, page)` 绑定该页，再用 `correction.preview()` 从原图解码同一逻辑页（未自动裁边、未增强，长边不超过 1600）作预览，用 `PageImaging.inspect` 取建议边界；无建议框时初始为整页。预览控件 `ui/FrameEditView` 按比例居中显示该页，四角手柄调透视、上下边中点手柄调弯曲。坐标相对页面图像内容（`ui/FrameGeometry`，排除预览留白），与 `PaperFrame` 相同。边界无效（交叉、过窄、弯曲超出 ±0.12）时框变红，「确认校正」不可点。
- **确认**。只有点「确认校正」才调用 `render(confirmed, budgetBytes)`。预算为可用堆减 24 MB 余量（`PageCorrections.budget`）。返回 null（内存不足、边界无效或页面已变化）或抛错时不替换页面，提示原因，页面保持待复核。成功时按该次拍摄的长边上限缩小。
- **保存**。`PageStore.applyCorrection(page, expected, bitmap, stillValid)` 在同一锁内复核：页仍在页序中、未在处理、未被校正过，组记录仍是预览时的版本，且 `OriginalCorrection.isCurrent()`。任一不符时丢弃结果。通过后新页原位替换，沿用 captureId 与组内逻辑页序号，版本取该拍摄已用最大版本加一（含组记录、原图记录和队列，避免与同组另一页撞版本）。新页状态为正常，原页改为备份。
- **撤销**。校正后点「撤销」恢复原页、原页状态与页序；原图及其记录从不改写。下一次重拍或校正会清除备份，此后不能撤销。
- **已校正的页**。新版本不登记原图，并记入 `corrections.txt`（`文件名<TAB>captureId<TAB>校正前版本`）。已校正成品不能再作为原始坐标预览，也不能从复核入口重新处理；需要重新校正时先撤销。复核入口的重新处理版本也改为该拍摄已用最大版本加一。
- **未验证**。尚未真机测试：拖动手感、预览与成品的坐标一致性、大图解码耗时与峰值内存、预览期间重拍或删除的竞态，以及 BE-03b 所列误报率、裁字率和 PSS。

### BE-05 扫描效果与自动裁边（负责人 2026-12-16 决定）

**背景**。负责人反馈：成品"还是照片，不是扫描件"，桌面、手指等无关内容太多。BE-05 之前的 `DefaultPageProcessor` 只分页和缩放。负责人决定：**自动裁边默认开启**，并增加扫描效果（颜色增强）。

**接口（Claude 已在 `ProcessOptions` 增加，默认值即新拍摄的行为）**
- `scanMode: ScanMode = COLOR`：`ORIGINAL`（不增强）/ `COLOR`（彩色增强，保留红色印章）/ `GRAY` / `BW`（黑白二值）。
- `autoCrop: Boolean = true`。
- 两项随任务写入 `queue.txt`、随原图记录写入 `originals.txt`（`OptionFields`）。旧记录读出为 `ORIGINAL` + `autoCrop = false`，即当时成品的实际处理方式。
- PR #21 已接入两项默认行为。C-09 提供设置界面（PR #22）。

**BE-05 要求（Codex，`processing/` 与 `backend/`）**
1. 在 `DefaultPageProcessor` 分页之后、缩放之前，按每个逻辑页处理，输出顺序与页数不变（不得因裁边改变页数，空列表仍只表示跳过）。
2. `autoCrop`：用已有检测（`PaperAnalysis` / `PageImaging`）判断纸张边界，有把握时用已有校正（透视 + 展平）裁掉纸张外内容；**没把握时不裁，保留该逻辑页整幅**，并确保 `ProcessingQueue` 的质量检测把该页标为待复核（可沿用"边界缺失"原因）。宁可不裁，不可切掉正文、页码、页边批注、印章。
3. `scanMode`：去阴影与不均匀光照、纸张提白、文字加深；`COLOR` 保留彩色内容（红色印章须仍可辨认）；`BW` 需自适应阈值，细笔画与小字号不得断笔。只调颜色与亮度，不裁切、不擦除。
4. C-08 一致性：自动裁边后成品不再等于原图的分页区域。`OriginalCorrection` 从原图预览与渲染时须能还原或重新计算该页区域，手动校正的成品须套用同一 `scanMode`。如需在 `originals.txt` 增加字段（如裁边四角），在 PR 中说明，由 Claude 接存储。
5. 内存与耗时：沿用 BE-03 的预算方式，预算不足时退回不裁 / 不增强并标待复核，不得崩溃。
6. 测试：JVM 合成样张覆盖深色 / 浅色桌面、带手指遮挡、斜拍、弯曲、红色印章、小字号，以及"没把握不裁"的情况；记录每页耗时。真机指标并入 BE-03b 的验收。

**BE-05 实现与验证（PR #21）**

- `DefaultPageProcessor.scan` 在每个原始逻辑页上检测，先于提白及缩放，避免把增强生成的白色误判为反光。复核原因随位图按输出顺序传递，沿用 CaptureFlow 对失败和缺页的优先处理。公开的 process 接口不变。
- 在最长边 384 的亮度预览上，短边不足 96、质量异常、四边轮廓与预测不符、外扩越界或外框遗漏亮区时保留整页并提示复核。双页允许书脊侧接触分割线，保留该侧原边。其余各边向外留约 1.5% 且至少 4 个预览像素，成品可能保留少量桌面。只做几何裁切，不消除手指或补写内容。
- `ScanTone` 两遍按行处理，用 32×32 分块的亮度上五分位分界值估计纸白，插值补偿局部光照。彩色模式限制彩色区域增益，灰度模式仅输出亮度，黑白模式以局部纸白约 90% 为阈值。原色模式可独立裁边。JPEG 压缩和后续缩放仍会产生灰阶。
- 自动和手动路径共用 `renderScan`。手动预览和确认均从原图按原分割参数和逻辑序号解码，确认后只应用手调框和原记录的扫描模式，不叠加自动裁边。无存储格式变化。预算沿用 24 MiB 余量，校正另计源像素副本、输出与行缓冲，增强另计直方图、亮度网格及行缓存。自动路径预算不足保留整页待复核，手动路径不替换。
- 合成样张验证深浅桌面、遮挡、倾斜、弯曲、左右书脊、边角亮点、深浅红章及单像素笔画。[Actions #109](https://github.com/simonno1123/book-scanner-android/actions/runs/49975733661)（d967c24，增加框外亮点复核前）JVM 单次样张计时：240×320 合成预览检测与 1200×1600 输入展平约 118.7 ms，独立 1200×1600 数组彩色、灰度、黑白各 58.7、16.3、17.2 ms/页。含数组准备或复制，未计入手机位图、解码、缩放与存储，未预热，不能作为真机性能指标。
- 深色纸、浅色桌面、贴边、复杂阴影或手指与纸张亮度相近时仍可能漏检、误报。真机需按 BE-03b 测裁字率、误报、P95 与 PSS，另查缩放后小字、印章、双页顺序和撤销。只用模拟材料。

**C-09（Claude，PR #22）**：「扫描设置」增加「扫描效果：彩色 / 灰度 / 黑白 / 原色」单选和「自动裁边拉正」开关（默认彩色、开启），对之后新拍和复核重新处理的页生效；已有成品不自动重算，手动校正沿用该次拍摄原图记录里的模式。

### C-10 / BE-06 拍后切换成品风格（负责人 2026-12-17 决定）

**背景**。负责人要求参照 vFlat：拍完之后可以随时为成品选择风格（扫描件、黑白等），可只改一页，也可一键应用到整本书。v1.1.117 的扫描效果只在拍摄前设置；已拍的页无法换风格，复核入口的「重新处理」也只对处理失败的页提供，且以成品为输入。

**风格**（沿用 `ScanMode`，界面名称）：扫描件（彩色，保留印章）= COLOR、灰度 = GRAY、黑白 = BW、原图 = ORIGINAL。是否增加更多风格（如高对比文字、照片增强）待真机样张对比 vFlat 后再定。

**C-10（Claude）**
1. 预览页「风格」：显示该页四种风格的小样，点选后只改这一页（同拍摄组的另一页可选一起改）；「应用到全书」批量改所有可改的页。整本书记住当前风格，作为之后新拍页的默认值（与「扫描设置」同步）。
2. 换风格一律从 C-07 保留的原图重新生成，不在成品上叠加滤镜：把该拍摄组以 `scanMode` 改后的选项排队（新任务类型"换风格"，版本取已用最大版本加一），由 `ProcessingQueue` 对原图调用 `PageProcessor.process`，成品按逻辑页原位替换整组；自动裁边对同一原图的结果是确定的，裁边位置不变。
3. 批量换风格在后台逐组排队，缩略图显示处理中，可继续拍摄；处理中、无原图（旧数据）的页跳过并提示数量。
4. 原页改为备份，可一次撤销（单页或整次批量）。导出使用当前成品。
5. 已手动校正（C-08）的页：使用 BE-06 接口，缺少已确认边界或原图时跳过并提示。

**BE-06（Codex）**
1. `OriginalCorrection` 增加按已保存边界与指定 `ScanMode` 重新渲染的入口；Claude 在 `corrections.txt` 增加已确认边界四角与弯曲量（PR 中说明字段），供其读取。
2. 核对同一原图、同一选项重复处理时自动裁边结果确定（同一输入两次输出一致），写入单元测试。
3. 用真机样张与 vFlat 成品对比后，再评估是否需要新风格或调整 COLOR / BW 的参数（与 BE-03b 验收一起做）。

**C-10 实现（PR #25）**

- 换风格单位见 `Restyle.plan`：未校正页按拍摄组（同 captureId + revision）整组处理，组内两页保持同一新版本、仍可整组重拍；已校正页单独处理。
- 未校正页：`ProcessingQueue` 在处理线程上用该版本原图记录的参数、换成目标 `scanMode` 调用 `PageProcessor.process`，取对应逻辑页；已校正页：`OriginalCorrection.openSaved(...) { it.frame }` 后 `render(mode, budget)`，按 `saved.maxEdge` 缩小。
- `PageStore.commitRestyle` 在同一锁内复核页序、组记录、未排队及原图 / 校正记录未变，再原位替换；新页版本取 `nextRevision`，状态与校正记录（fromRevision、边界）带到新页；未校正页登记新版本原图记录（同一原图文件、新风格）。旧页改为备份，一次撤销恢复整批。
- `corrections.txt` 在原三列后追加十列边界（`SavedFrameFields`），确认校正时写入实际渲染用的边界；旧三列记录跳过换风格。
- 进行中的页只在内存中标记"处理中"；中途退出时未换的页保持原样，不写队列。

**BE-06 接口与 C-10 接线（PR #24）**

- 后端接口已提供。C-10 负责在用户确认校正时把实际传给 render 的 PaperFrame 一并写入校正记录。建议 PageCorrections.Record 增加 `frame: PaperFrame? = null`。在 corrections.txt 原三列后追加十列，顺序为 tl.x、tl.y、tr.x、tr.y、br.x、br.y、bl.x、bl.y、topBow、bottomBow（V-03b 起，边界带书脊一侧下沉时再追加 droopStart、topDroop、bottomDroop 三列，共十三列；旧版本只读前十列，得到不含下沉的有效边界）。相对未裁的原逻辑页归一化，使用 `SavedFrameFields.encode(frame)` 的十个字符串，按 TAB 分隔，读取用 `SavedFrameFields.decode(fields.drop(3))`。保留旧三列记录的已校正标识，缺失或无效边界仅跳过换风格，禁止猜框。
- C-10 用当前页组记录 expected（含 slot）绑定 `val saved = OriginalCorrection.openSaved(store, page, expected) { it.frame }`。回调只读取传入记录，不能从别页取框。后台调用 `saved?.render(mode, budgetBytes)`，预算沿用 PageCorrections.budget。该方法直接从 fromRevision 对应原图按原始 splitAt、rightFirst 和 slot 取区，应用已确认边界和所选颜色模式，原图模式也保留几何校正。不会再次自动裁边。返回 null 时保留现有页，不做成品回退。
- 输出为全分辨率，调用方按 C-08 使用 saved.maxEdge 缩小，负责回收。提交前在同一存储锁内核对 `saved.isCurrent()` 和换风格任务版本，过期丢弃。换风格任务与普通拍摄排队区分，store.isPending 为真时后端拒绝渲染。换风格成功后保留校正记录的原始 fromRevision、frame、captureId 和 slot，新成品版本独立递增，不能把 fromRevision 改成上一张成品的版本。旧页备份和撤销也要保留原记录。
- JVM 合成测试覆盖可裁、浅色桌面及遮挡回退、反向遍历四种模式重复运行后的边界与输出像素、十列往返、旧记录缺字段、越界弯曲、错页、版本过期和原图丢失。未验证 Android 解码、压缩、缩放、批量撤销及实机图像质量。待 C-10 联调和真机对照，未调整扫描参数。

### BE-04 可搜索 PDF（PR #14）

**选型记录（2026-12-15）**。对比 [PaddleOCR Android 示例](https://github.com/PaddlePaddle/PaddleOCR/blob/main/docs/version3.x/inference_deployment/cross_platform/android_deployment.en.md) 的运行库、检测和识别模型组合，与 [ML Kit Android 文档](https://developers.google.com/ml-kit/vision/text-recognition/v2/android) 的随包中文库。本次使用 `com.google.mlkit:text-recognition-chinese:16.0.1`，库要求 API 23，项目 minSdk 24。官方估算每种文字每种架构约增加 4 MB，实际 APK 增量另测。未引入 Play Services 下载版。PP-OCR 的具体移动权重授权、包体、最低系统和设备性能未逐项核实，保留为后续比较对象。

**离线边界**。ML Kit 受 [ML Kit 及 Google APIs 条款](https://developers.google.com/ml-kit/terms) 约束，图像及结果在设备端处理。官方说明 SDK 通常可请求更新、上报使用与性能指标。本应用通过清单合并移除 INTERNET 及网络状态权限，并在 assembleRelease 后用 aapt 检查实际 APK。无模型下载、无云端回退、不记录识别正文。系统文件选择器仍可能提供云盘，离线验收请选本机目录。

**调用**。普通 PDF 和 ZIP 无需 OCR。导出时单独选择「可搜索 PDF（离线中文识别）」并确认，每次默认关闭。在 IO 线程调用 `Exporter.writeSearchablePdf`，同次导出复用一个识别器，逐页解码最终正向 JPEG。每页读取尺寸、识别和嵌图共用同一打开的文件，按确认顺序导出，无跨任务 OCR 缓存。识别器返回文字行、左上原点像素框及可用置信度。空结果保留原页并报告数量，错误终止导出并尝试清理半成品，用户可重试或显式选普通 PDF。

**文字层**。行框按成品尺寸映射到 PDF 左下坐标。每页局部 Type 3 空字形、不可见模式 3、ToUnicode 映射 UTF-16BE，按 Unicode 码点分配，每 255 个不同字符切换字体。保留原 JPEG。位置按行框均分，竖排、倾斜、多栏和混合字宽可能影响选区及阅读顺序，校对仍以图像为准。搜索版包含可复制正文，分享前注意隐私。

**验证范围**。JVM 用模拟识别行及生成的 JPEG，通过 PDFBox 提取中文、扩展汉字、日期和金额，检查多页顺序、跨字体和渲染像素。测试不覆盖 Android 模型推理。真机需首次安装即飞行模式冷启动，选择本地目录，验证普通导出、中文识别、搜索复制、空白页、中断清理、连续页耗时和内存。仅用模拟材料，核对姓名、金额和编号。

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

BE-01、BE-01b、BE-02 已合入。C-04 已接入：拍照回调中用 CaptureResults 归并每页状态并写入 `status.txt`，处理器抛错时原图存为失败页；复核入口与导出检查读取该状态。C-05 已接入：每次拍摄的组键按逻辑页写入 `groups.txt`，同组页可整组重拍，按逻辑页 ID 原位替换并可一次撤销；重新处理复用 captureId、revision 加一。C-06 已接入：拍照后先把原图存为占位页（queued）并写入 `queue.txt`，后台单线程串行处理（processing），成品暂存后在提交时复核占位页和版本，过期结果丢弃；处理器抛错保留原图为失败页，空列表撤销占位页（重拍时恢复原页）；打开书时恢复未完成任务（版本加一），停在处理中却无任务的页标为失败；导出前提示仍在处理的页。C-07 已接入：处理完成或失败后留存正向原图（`o_<captureId>.jpg`、`originals.txt`），可用 `PageStore.original` / `originalOf` 按拍摄组和版本取回原图及当次分割参数，接口见上文「C-07 原图保留」。BE-03b 已接质量标记。C-08 已接确认校正：复核页预览建议边界，用户确认后从原图校正并原位替换，可撤销，详见上文「C-08 复核页确认校正」。待真机验收。
