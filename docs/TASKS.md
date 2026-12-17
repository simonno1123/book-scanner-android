# 任务清单

Claude 与 Codex 共用的任务看板，**状态以本文件为准**。开始一项时把状态改为"进行中"并写上分支名；合入 `main` 后改为"完成"并写上 PR 号。方案与接口见 [OFFLINE_SCAN.md](OFFLINE_SCAN.md)，协作规则见 [AGENTS.md](../AGENTS.md)。

状态：待办 · 进行中 · 等待（写明在等什么）· 完成

## Codex · 端侧后端

| 编号 | 任务 | 状态 | 备注 |
|---|---|---|---|
| BE-01 | SplitPlanner 分页坐标计算与测试 | 完成 | PR #2 · codex/backend-split-planner，单页、偏心分割、逆序及边界测试 |
| BE-01b | 在 `processing/DefaultPageProcessor` 中改用 SplitPlanner（使用 `options.splitAt`） | 完成 | PR #8 · codex/backend-processor-split · 按当前分割位置和页序裁切，异常比例回退到中线 |
| BE-02 | 拍摄分组 captureId / revision、每页处理状态与结果通道（queued/processing/ready/review/failed） | 完成 | PR #10 · codex/backend-capture-results · 接口见 OFFLINE_SCAN.md |
| BE-03 | P1 成像：边界、模糊、反光、遮挡检测；透视校正与展平 | 完成 | PR #12 · 离线检测、透视与曲边网格后端，未默认启用；模型评估与真机待测项见 OFFLINE_SCAN.md |
| BE-03b | 原图保留后联调质量标记与确认校正，实测误报、裁字率、延迟及内存 | 等待（确认界面与保存已由 C-08 接入，待真机验收） | PR #17 · 逐页质量标记、OriginalCorrection，保留手动分割，不自动裁切 |
| BE-04 | P2 离线中文 OCR 与可搜索 PDF 文字层 | 完成 | PR #14 · 单次选择随包中文识别，默认关闭，禁止联网回退。飞行模式与识别精度待真机验收 |
| BE-05 | 扫描效果与自动裁边：成品去阴影提白（彩色 / 灰度 / 黑白），有把握时自动裁掉纸张外内容并拉正，没把握不裁并标待复核 | 完成 | PR #21 · codex/backend-scan-look · 默认彩色增强、保守自动裁边，边界或预算不足保留整页待复核，手动预览与确认同源。真机指标待测 |
| BE-06 | 拍后换风格的后端：已手动校正页按保存的边界与指定风格重新渲染；自动裁边结果确定性测试；对照 vFlat 样张评估风格参数 | 等待（第 3 项随 BE-03b 真机验收） | PR #24 · codex/backend-saved-style · 已提供按原图和保存边界重渲染的入口及 JVM 确定性测试。C-10 负责持久化、接线、撤销与跳过提示 |

## Claude · Android 前端、存储、导出、发布

| 编号 | 任务 | 状态 | 备注 |
|---|---|---|---|
| C-00 | 书架、处理接口、UI-01 分割线、P0 重拍/插页/调序/撤销、CI 与自动发布 | 完成 | PR #1 #3 #4 #5 |
| C-01 | 存储空间不足时提前提示，避免拍了存不下 | 完成 | PR #7 |
| C-02 | 导出前完整性检查（页面缺失、无法读取时提示，不静默漏页；中断清理半成品） | 完成 | PR #7 |
| C-03 | 扫描界面精简：常用按钮外的选项收起 | 完成 | PR #7 |
| C-04 | 复核入口：显示待复核 / 失败页及原因、可执行操作 | 完成 | PR #11 · claude/review-entry · 每页状态存 `status.txt`；处理器抛错时保留原图标为失败页；缩略图标记、「更多 → 待复核」（仅有异常页时出现）、重新处理 / 重拍 / 确认 / 删除；导出前提示失败页 |
| C-05 | 双页成组重拍 | 完成 | PR #13 · claude/group-retake · 组键存 `groups.txt`（文件名、captureId、revision、逻辑页序号）；重拍同组页可选「整组重拍」，新照片两页按逻辑页 ID 原位替换，组外页序不变；输出页数不同时多插少移；一次撤销恢复整组；重新处理沿用 captureId、版本加一 |
| C-06 | 接入 BE-02 的处理状态到缩略图与导出 | 完成 | PR #15 · claude/background-queue · 先存原图为占位页（queued）再后台串行处理（processing），落盘前核对 key 与版本、过期丢弃；重启恢复未完成任务；缩略图显示「处理中」，导出前提示未完成页 |
| C-07 | 原图保留（BE-03b 前置）：处理后独立留存正向原图，按拍摄组与版本取回原图及当次分割参数 | 完成 | PR #16 · claude/keep-originals · 原图存 `o_<captureId>.jpg`、记录存 `originals.txt`；`PageStore.original(captureId, revision)` / `originalOf(page)` 只读查询；重新处理不改写原图；页删除、备份清除、撤销重拍后不再引用的原图自动清理；旧页返回 null。应 #15 中 Codex 的请求 |
| C-08 | 复核页校正预览、明确确认及可撤销保存 | 完成 | PR #19 · claude/review-correction · 「待复核 → 校正边界」预览建议框、拖四角与上下边中点、确认后才调用 `OriginalCorrection.render`；`PageStore.applyCorrection` 锁内复核版本后原位替换（同 captureId 与逻辑页序号、新版本），原页备份可撤销，原图不改写；已校正页记入 `corrections.txt`，需撤销后才能再校正。真机待测 |
| C-09 | 扫描设置：扫描效果（彩色 / 灰度 / 黑白 / 原色）与自动裁边开关，默认彩色、开启 | 完成 | PR #22 · claude/scan-settings · 「扫描设置」新增扫描效果单选与自动裁边开关，存于 ScanSettings；拍摄与复核重新处理都用 `settings.processOptions()`；手动校正沿用原图记录的模式。真机待测 |
| C-10 | 拍后切换成品风格（扫描件 / 灰度 / 黑白 / 原图）：单页、同组、整本书；从原图重新生成，可撤销 | 完成 | PR #25 · claude/restyle · 页面操作「换风格」显示四种风格小样（从缩小原图生成），点选后整组（双页两页）从原图重新处理；「更多 → 全书换风格」批量逐组后台处理并设为新拍默认；已校正页按 `corrections.txt` 保存的确认边界调用 `openSaved` 重新渲染；排队中、无原图、旧校正缺边界、已是该风格的页跳过并提示；一次撤销恢复整批。真机待测 |

## 需要负责人（simonno1123）

| 事项 | 说明 |
|---|---|
| 开启 Codex 召唤 | 在 Codex 设置里为本仓库接入 Codex cloud 并打开 Code review，PR 留言 `@codex` 才会生效 |
| 真机验收 | OFFLINE_SCAN.md「端到端验收」需在真机上完成（飞行模式、连续 100 页等）。C-08、BE-05 接入后按 BE-03b 分组记录误报率、裁字率、检测与校正耗时及峰值 PSS |

已完成的负责人事项：固定签名（2026-12-16 配置，v1.1.93 起使用固定签名，此后升级可直接覆盖安装）。
