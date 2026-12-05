# Compressor 1.9.6 修复审计（对照 1.9.5）

> 范围：只读审计报告中标记为 🔴/🟡 的条目，以及修复过程中代码复审发现的同一根因变体。
> 基线：`b7c3f89`（1.9.5 / versionCode 41）。本次目标版本：1.9.6 / versionCode 42。
> 验证边界：本机没有 Android SDK、AGP 缓存与真机，**没有执行 Gradle 编译、单测或真机验证**。
> 本地实际执行：改动 Kotlin 文件的 PSI 语法解析、`git diff --check`、全部 `values*/strings.xml` 等 XML 解析、
> `actionlint` 检查两个改动过的 workflow。类型检查与运行期行为由 CI/真机负责，见文末清单。

## 1. 审计复核结论

| 审计条目 | 现状 | 处理 |
|---|---|---|
| 🔴1 批量中分享多条视频替换队列 / 双 runner | 确认存在 | 拒绝替换 + generation + 队列快照 |
| 🟡1 竖屏预设升采样 | 确认存在 | `heightForShortSide` 加短边上限；PresetsTab 可用性按短边判断 |
| 🟡2 音频码率可高于源 | 确认存在 | 载入/预设/自动调整/编码计划四处取 `min(配置, 源)` |
| 🟡3 默认静音被质量预设清除 | 确认存在 | `applyPreset` 不再改 `removeAudio` |
| 🟡4 同名覆盖无路径维度 | 确认存在，且比原报告更严重 | 见 §2.3：同时修复「误删源视频」与「误删队列中的另一个输入」 |
| 🟡5 相册同名覆盖非失败安全 | 确认存在 | 先写 pending 行，成功后再替换旧条目；失败回滚 |
| 🟡6 批量保存失败成品救不回 | 确认存在 | 汇总页重试/分享 + `files/unsaved_batch/` 持久化 |
| 🟡7 单条无 FGS/wakelock，文档夸大 | 确认存在 | 单条导出启用 FGS/wakelock 并在结束/失败/取消释放；文档改正 |
| 🟡8 批量结束后回车落到最后一条配置页 | 确认存在 | `finishBatch`/`clearBatch` 清空单条状态 |
| 🟡9 文档/文案/版本地漂移 | 确认存在 | 版本、README、PERFORMANCE、fastlane 34–42、权限与队列文案 |
| 🟡10 `workflow_dispatch` 产物名/tag 漂移 | 确认存在 | 统一 `RELEASE_TAG` |
| 🔵1–4 | 确认存在 | 压缩页安全区、MediaSaver/批量回归测试、FileProvider/备份收敛、设置细节 |
| 🔵5 Issue 自动关闭规则 | 确认存在 | 移除已实现功能主题 |

## 2. 修复过程中新发现并修掉的问题

这些是修复审计问题时代码复审暴露出的**同根因变体**，都在 1.9.5 已存在或由半成品补丁引入，已一并修复。

### 2.1 批量取消后，正在探测/规划的准备协程仍会启动编码器

`startCompression` 的准备工作（探测、`buildCompressionPlan`、HDR 判断）运行在独立的 `viewModelScope` 协程里，
`cancelCompression` 只取消 `Transformer` 和进度轮询，未取消准备协程；取消后它仍可能继续 `transformer.start()`、
启动前台服务并写回共享状态。此外准备阶段 `isCompressing` 仍为 false，期间新的选择/分享/批量会被接受。

修复：引入导出 token（`exportToken`）与 `exportSetupJob`。取消时令牌自增并取消准备协程；准备阶段在首个挂起点前
即置 `isCompressing = true`；探测后、启动前、以及 `onCompleted` 回调校验令牌；自动重试沿用同一令牌。
（`onError` 的同类守卫在 2026-12-06 复审后补齐，见 §7；`Transformer.cancel()` 仍可能回调 `onError`。）

### 2.2 批量保存中取消会丢掉已编码成品

保存是最后一个可取消点：`cancelBatch()` 会取消 runner 并清空 `compressedUri`，若取消发生在 IO 保存返回前，
已完成编码的缓存文件失去引用，下次启动 `clearCache()` 会删除。修复：进入 `SAVING` 时即把临时文件登记到
`BatchItem.pendingOutputPath`，成功再清空；取消后由 `clearBatch()` 移入 `files/unsaved_batch/`。

### 2.3 同名保护只看「当前源」，会删掉队列里的另一个输入

- 相册查找第二轮只比较 `RELATIVE_PATH` 的最后一段目录名，`DCIM/Compressor` 会被当成 `Movies/Compressor`，
  可能选中并删除用户源视频。
- 输出目录里可能放着队列中**后续**要压缩的视频；按原名覆盖会把它删掉，后续条目再去压一个已经不存在的文件。

修复：`relativePathsMatch()` 对完整相对路径做规范化比较（大小写、斜杠、重复/尾部斜杠）；保存时把整批输入文件名
作为受保护集合传入，命中即改用唯一名字，绝不覆盖。`SaveResult` 新增 `savedName`，批量按**实际落盘名**登记，
避免 SAF/相册静默改名后两个成品同名互删。

### 2.4 MediaStore 未校验「发布成功」

新建条目分支忽略了 `IS_PENDING = 0` 的更新行数，provider 返回 0 时仍报成功，批量随后删除唯一成品。
现在重命名与发布都要求返回值 > 0，否则抛错进入清理分支（替换分支原本已校验）。

### 2.5 API 24–28 legacy 保存的临时文件泄漏

唯一命名的 `.part` 在写盘异常（如 ENOSPC）时不删除，重试会不断堆积大文件。现在未提交成功即在 `finally` 删除。

### 2.6 保存期间接受新的选择/队列

单条保存（含自动存相册）是独立协程，期间接受新选择会让旧保存结果写进新视频的状态。现在 `updateSelectedUri` /
`prepareBatch` 在 `isSaving` 时拒绝并提示。

## 3. 行为变化（需要知道）

- **不再「按原名覆盖源视频」**：目标名与源视频同名时改用唯一后缀。这与 1.9.2 的行为相反，回到 1.9.0 的保源原则。
  1.9.2–1.9.5 的「按原名覆盖」只在确认目标是旧成品、且不与任何源/队列输入冲突时生效。
- 保存到相册改为「先写 pending 新条目，成功后再删除旧条目」；旧条目删除失败时新条目仍保留。
- 批量里同名成品自动加 `_2`、`_3`，并按实际落盘名登记。
- 单条导出也会显示常驻通知（FGS），结束/失败/取消后停止。

## 4. 覆盖与验证

**已逐行复核**：`MediaSaver.kt`、`CompressorViewModel.kt`（批量引擎、导出管线、保存链路）、`CompressorUiState.kt`、
`BatchModels.kt`、`BatchScreen.kt`、`CompressorApp.kt`、`PresetsTab.kt`、`PerformanceTuning.kt`/`PerformanceScreen`、
`provider_paths.xml`、`backup_rules.xml`、`data_extraction_rules.xml`、`strings.xml` 及全部 `values-*` 翻译、
`release.yml`、`auto-close-issues.yml`、README/CHANGELOG/PERFORMANCE。

**已执行**：PSI 语法解析（16 个改动/新增 Kotlin 文件，0 错误）、XML 解析、`actionlint`、`git diff --check`。

**未执行**：Gradle 编译与单测（缺 Android SDK/AGP 缓存）、任何真机或模拟器验证。
因此以下结论仍属**静态推断**，需 CI 与真机确认。

## 5. 真机验证清单

1. 批量运行中从相册分享多条视频 → 应提示「批量正在运行」，队列与进度不变。
2. 720×1280 竖屏 + Medium 预设/默认 1080p → 输出高度应为 1280，不变大。
3. 源音频 96k + High 预设（320k）→ 成品音频不超过 96k，界面有选中项。
4. 开启默认静音 + 默认预设 → 成品仍无音轨，文件名含 `NoAudio`。
5. 输出目录 = 源目录且模板去掉 `Compressed` → 源视频仍在，成品为唯一后缀名。
6. 自定义目录/相册中已存在同名旧成品 → 新成品替换旧成品；中途断网/只读 → 旧成品仍在。
7. 批量保存失败（只读目录/存储满）→ 汇总页可「重试保存」「分享」；点完成后文件在 `files/unsaved_batch/`。
   单条导出保存失败时，结果页应出现「成品已保留」提示，重试保存/分享仍可用；杀进程重启后文件仍在
   `files/unsaved_batch/`（受 7 天 / 2GB 清理策略影响）。
8. 单条长视频导出时切后台/息屏 → 通知存在，完成后通知消失。
9. 批量结束后点完成/返回 → 回到空页而不是最后一条的配置页。
10. API 28 设备：保存仍走 app 专属 Movies，且同名源不被删除。
11. 自定义目录授权被撤销后保存：单条结果页/批量汇总应显示「自定义目录不可写，已保存到 Movies/Compressor」
    及 SAF 错误原因，不能再显示「已保存到 <自定义目录>」。
12. 照片选择器选源 + 文件名模板只保留原名：重复压缩同名视频应替换旧成品，而不是不断新增 `_2`/`_3`；
    若确实因源视频同名保护而改名，结果页/汇总页应提示实际落盘名。
13. 保存失败后重试成功：累计节省只增加一次；覆盖同名旧成品再压缩时只计旧成品与新成品的差值。

## 6. 未决风险

- SAF/MediaStore provider 的具体 rename/update 行为差异无法在本机验证，只能在真机观察是否出现 `_2` 副本或回滚提示。
- `relativePathsMatch` 覆盖了常见 ROM 的斜杠/大小写差异，但若某 ROM 使用完全不同的路径表示（如外部存储卷前缀），
  仍可能匹配不到旧条目——此时会新建唯一名字，不会删除数据。
- 批量队列长时间运行时的 FGS 6 小时上限、HyperOS 冻结策略仍属平台行为，未在本机复现。

## 7. 复审后补丁（2026-12-06，未改版本号）

增量审计（`compressor.md`，基线 `ccf561c`）在 1.9.6 上仍确认的问题已在本轮修复；版本号与 CHANGELOG 留给下一次发版：

- **N1 取消后的迟到回调**：`onError` 与 `onCompleted` 共用 `isCurrentExport(token, done)` 守卫，取消/完成后
  Media3 晚到的回调不再把 `error` / `isCompressing` 写回 UI；补 JVM 回归测试。
- **L1 重试期间旧进度轮询**：音频自检/兼容模式/H.264 回退复用 token 启动新 Transformer 前先取消旧
  `compressionJob`，避免旧实例的 100% 进度覆盖 UI。
- **Y1 自定义目录回退反馈**：`persistOutput` 回退相册时保留 SAF 失败原因（`SaveResult.fallbackReason`）；
  单条结果页与批量汇总显示实际落点，汇总页区分「自定义目录 / 回退相册 / 混合」并逐项列出原因。
- **Y2 单条保存失败可恢复**：保存失败时成品移入 `files/unsaved_batch/`，结果页可继续重试保存/分享；
  恢复目录在启动时清理 7 天前或超过 2GB 的文件（`UnsavedOutputs`）。
- **N2 照片选择器源目录**：保存优先使用 `loadSelection` 解析出的真实 MediaStore 行（`originalMediaUri`），
  同名目标可正常替换旧成品；实际落盘名与模板不同时在结果页/汇总页提示「已另存为」。
- **L2 汇总文案**：仅在 `succeeded > 0` 时显示落点；重试保存后 `BatchSummary` 按条目现状重算（含 `cancelled` 标记）。
- **L3 节省统计**：只有保存成功后累计；覆盖同名旧成品时只计「旧成品 → 新成品」差值
  （`SaveResult.replacedBytes`）。

验证边界与 1.9.6 相同：本机无 Android SDK / 真机，本轮只做 Kotlin PSI 语法解析、XML 解析、`git diff --check`
与 JVM 单测代码编写；类型检查与真机行为由 CI / 设备完成。
