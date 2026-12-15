# BookScanner Android 协作入口

与 Claude Code 的 PR #1 配套。先同步 main 并检查 AGENTS.md（如已合入）。开始工作前请阅读 [离线扫描方案和接口约定](docs/OFFLINE_SCAN.md)。该文档区分现有功能、拟实现接口和验收要求。

- Claude Code 负责 Android 前端、相机生命周期、预览层坐标转换和界面接线。Codex 负责端侧后端、图像处理、存储、OCR、导出及算法测试。
- 首项 UI-01：保留现有自动拍摄，增加双页分割线预览、拖动与复位，右页优先只影响页序。用偏心书脊和旋转样张验证。处理未完成的功能不显示为已启用。
- 联调前检查最新 main 和后端 PR。采用 PR #1 的 PageProcessor.process。Codex 在 processing/ 内接入 SplitPlanner。MainActivity 不再二次分割。新依赖或坐标约定改动先在 PR 中标明。
- 双方均使用各自分支经 PR 合入，先通过 Build APK。优先端侧离线工作。无 PC 传输、云 OCR、账户依赖或真实案件样本。提交时列出测试结果及未验证项。
