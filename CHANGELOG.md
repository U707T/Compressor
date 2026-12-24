# Changelog

All notable changes to this fork of Compressor are documented here.
Format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [2.0.2] — 2026-12-25

本轮针对批量压缩与结果页的一处状态错乱做修复：保存成品期间触发的「换片 / 新队列 / 重试」
会把结果页顶成失败页，而失败页的重试又会删掉正在复制的成品。同时把 Release 的并发组
改成按解析后的 tag 分组，避免同一 tag 的 tag push 与手动 dispatch 并发上传附件。

### Fixed

- **保存成品期间不再把结果页顶成「压缩失败」。** 顶层路由里 `error != null` 优先于结果页；
  `startCompression` 在保存中拒绝换片、`loadSelection` 在保存中拒绝新队列时，把提示写进了
  `error`，于是刚压好的成品页被换成失败页。现在这两处改为 Toast 提示，不写 `error`，
  结果页的「正在保存」状态与文案保持原样。
- **失败页的「重试」不再删掉正在复制的成品。** `retryWithSameSettings()` 会先
  `deleteCurrentTempOutput()`，在保存进行中调用会删掉 `runSave` 正在复制的缓存成品。
  现在保存中直接 Toast 提示「正在保存」并返回，与 `reset()` 的守卫一致。
- **批量列表的「将保存为 xxx」只对真会保存的条目显示。** 之前对所有未结束条目都显示，
  包括已经失败且不会保存的行；同时也不该对「保存失败但成品已保留、可重试保存」的行隐藏
  这个名字（重试保存正是按它落盘）。

### Changed

- **Release 并发组按解析后的 tag 分组。** `tag push` 与 `workflow_dispatch` 的 `github.ref`
  不同，同一 tag 的两次运行会同时向同一个 Release 上传附件，后完成的覆盖先完成的。

## [2.0.1] — 2026-12-12

本轮针对 2.0.0 之后的代码审计（`10-compressor-app.md` / `11-compressor-build.md`）做小范围
修复：不再静默删掉唯一一份未保存成品、导出入口加并发守卫、补上 FileProvider 的
legacy 落点、收口两处资源泄漏，并校正 README / PRIVACY 的对外口径。

### Fixed

- **配额裁剪不再删除唯一一份未保存成品（审计 🔴1）。** `files/unsaved_batch/` 的清理以前
  先按 7 天过期删，再「最旧优先删到总量 ≤ 2 GB」，没有任何「至少保留最新一份」的例外；
  而目标大小预设最高到 8192 MB，一条 4K 长视频的成品本身就可能超过 2 GB。于是保存失败
  留下的唯一成品会在下次启动被直接删掉，且返回值（被删列表）被丢弃，用户只看到「成品
  记录」变空。现在 `prune` 返回 `PruneResult(deleted, keptBecauseLast)`：配额分支保留
  `remaining.last()`（最新一份），过期分支行为不变（过期文件照旧删除）。
- **「因保留策略没有清理」不再静默。** `refreshUnsavedOutputs` 收到 `keptBecauseLast` 时写
  logcat 警告，并把提示送到「成品记录」页的一次性 Toast 通道，说明哪一份成品因超配额
  被保留、需要保存或删除来腾空间。
- **`startCompression` 增加并发守卫（审计 🟡1）。** 入口以前既不检查 `isCompressing` 也不
  检查 `compressionJob`，同一主线程轮次内的连点/双指点击会让两路 Transformer 写同一个
  `cacheDir/<源名>_Compressed.mp4`，产出打不开的 mp4 却显示「压缩完成」。现在
  `operationToken == 0` 且已在压缩时直接返回并 Toast「正在压缩中」；自动重试（音频自检 /
  兼容模式 / H.264 回退）与批量下一条带各自的 token，不受影响。`compressionJob` 复用前
  统一先取消，新开一次导出也不会让上一次的进度轮询跟着新实例跑。
- **API 24–28 的「播放成品 / 打开所在目录」不再必然失败（审计 🟡3）。** `provider_paths.xml`
  只声明了 `cache-path` 与 `files-path/unsaved_batch`，而 Android 9 及以下的默认落点是
  `getExternalFilesDir(Movies)/Compressor`，`getUriForFile()` 抛异常后回退成 `file://`，
  `ACTION_VIEW` 在 Android 7+ 直接 `FileUriExposedException`。补
  `<external-files-path name="legacy_movies" path="Movies/" />`，并让
  `MediaOpenActions` 的 `file://` 分支统一优先走 FileProvider（换不出来就如实提示，
  不再把 `file://` 交给系统）。
- **探测阶段的 `Cursor` / `MediaMetadataRetriever` 在异常路径也会释放（审计 🟡5）。**
  `SIZE` 查询只在 `moveToFirst()` 为 true 时才 `close()`，`MediaMetadataRetriever.release()`
  也排在整段 `extractMetadata` 之后 —— 空游标或任何一次提取抛异常都会漏，长批量里表现成
  「压到第 N 条开始报 decoder 初始化失败」。分别改为 `?.use { }` 与 `try/finally`。
- **README 版本口径与 PRIVACY 权限说明修正。** README 首页/差异表还是 1.10.0 (43)，实际已
  是 2.0.0 → 现为 2.0.1 (46)；PRIVACY 第 2 节「zero invasive permissions / 只用照片选择器 /
  读不到其它文件」与本 fork 清单里的 `MANAGE_EXTERNAL_STORAGE` 矛盾，按清单实际行为改写
  （可选的全盘权限仅用于内置文件浏览器，拒绝后回退照片选择器；`READ_MEDIA_*` 的用途；
  无 `INTERNET` 这一条属实，保留）。清单本身未改动。

### Changed

- 版本号提升为 `2.0.1` / `versionCode 46`。

### Tests

- `UnsavedOutputsTest` 新增「单文件超过配额时不被删且回传 `keptBecauseLast`」与「过期分支
  仍会删除最新一份」两个用例；既有的最旧优先用例改为读 `PruneResult`。仍未覆盖：双击竞态
  （需真机）、FileProvider 落点（需 API 24–28 设备）。

## [2.0.0] — 2026-12-06

### Fixed

- **部分视频压缩后没声音：平台解析器描述不了的音轨被当成「源没有音频」。**
  典型例子是 MP4 里用 `ipcm` 条目存放的未压缩 PCM（48 kHz 立体声）：音轨本身完好，
  Android 平台 `MediaExtractor` 可能跳过这条轨道，于是探测结果 `audioMime == null`，
  代码按「源没有音轨」直接 `setRemoveAudio(true)` —— 成品静音，而且不会触发音频自检
  与警告（因为 App 认为源本来无声）。
  现在探测阶段在平台判定「无音轨」时会用 **Media3 自带的 `Mp4Extractor` 复核一次**
  （导出管线用的就是这套解析器，它支持 `ipcm`/`fpcm`）；确认存在音轨就继续走音频
  转码，成品保留声音，探测与导出对同一个文件得出同一结论。

### Changed

- 版本号提升为 `2.0.0` / `versionCode 45`：音轨探测行为变化会影响所有源文件的决策，
  按语义化版本以主版本号标记。

### Tests

- 新增 `Media3AudioProbe` 的健壮性用例：非 MP4 数据不会抛异常、也不会误报音轨。
- 既有 1.10.1 的回归用例与 CI 流程保持不变。

### Docs

- README 补充「特殊音轨格式（PCM-in-MP4）也能保留声音」的说明。

## [1.10.1] — 2026-12-06

本轮针对 1.10.0 审计确认的问题做修复，重点是「成品没声音」的残留反馈缺口、
「按原名覆盖」在落点之间的判定不一致，以及保存/重试/恢复链路里的数据安全窗口。

### Fixed

- **音频自检重试后不再静默报成功。** 强制音频重编码后若成品仍没有音轨，会追加「成品仍不含音轨」的警告，不再只显示「已强制重编码一次」；批量逐条记录并展示本条的音频/质量警告（以前批量完全不显示 `warnings`，下一项还会覆盖）。
- **音频编码器拒绝设置时回退到音轨直通。** 源为 AAC、但因音量/码率调整触发转码而编码器初始化失败时，自动改为复制源音轨（忽略本次音量调整），避免本来能出片却只得到错误页。
- **自动重试链不再叠加成最多 6 次全量重编码。** 兼容模式与 H.264 回退会继承音轨重试标记，音轨自检不会在这两条重试之后再次触发整段重编码。
- **「删除原视频」只在成品真正保存成功后出现。** 以前分享过（包括分享面板被取消、分享失败）也会放行删除；而分享并不等于有副本，成品仍可能只存在于缓存并在离开结果页时被清掉，导致源视频与成品双丢。分享失败也不再标记为「已分享」。
- **保存进行中不再允许清空缓存。** 「压缩另一个视频/返回」在保存（含默认开启的自动保存）执行期间会被禁用以外的路径忽略，避免 `reset()` 把正在复制的成品从缓存删掉。
- **SAF 自定义目录恢复按原名覆盖。** 以前只要源是 `content://`（相册/照片选择器）且目标名等于源名，就无条件改用 `_2` 唯一名，与相册、legacy 落点行为相反；现在只有在源确实可能位于该目录时才保护，重复压缩会正常替换旧成品。
- **保存前预检与真实保存一致。** 预检补上「自定义目录不可写将回退相册」的判断并据此确认；不再出现「确认框说会覆盖、实际另存为 `_2`」。
- **批量不再把当前条目自己的源名当成队列输入保护。** 同名模板下批量以前永远不替换旧成品、单条却会替换；现在只保护其它队列输入。
- **批量保存前先把成品移入 `files/unsaved_batch/`。** 保存过程中进程被杀不再丢掉已完成的编码（以前缓存里的成品会在下次启动被清理）。
- **重试保存成功后会清理「未保存成品」记录。** 单条结果页重试、批量汇总重试、成品记录页重试都不再留下指向已保存文件的幽灵记录，也避免再重试一次多存一份、重复累计节省。
- **成品记录页重试加单飞保护。** 连点「重试保存」不会并发写同一文件、重复计节省。
- **`CreateDocument`（旧系统默认保存路径）不再能覆盖源视频。** 目标 SAF 文档会先映射成真实文件路径再与源（`file://` / MediaStore 行）比较，命中就拒绝并提示换名；保存成功后回传实际落盘名与目标 URI，导出历史不再显示模板名 + 伪造的「相册」落点。
- **API 24–28 的落点文案改为「应用专属目录」**，不再声称文件在相册里；容量预检与失败历史里的兜底文案同步。
- **批量失败条目也会显示本条警告**（音频自检重试、音轨仍缺失、质量回退），不再只在「已保存」列表里可见。
- **保存失败的历史记录不再显示 0 B**：成品移入 `files/unsaved_batch/` 前先取长度。
- **队列断点恢复时同时预留实际落盘名**，避免恢复后的条目生成同名目标、替换掉上一轮已保存的成品。
- **预览目标名不再每次重算**（含 `time`/`random` token 的模板以前会让确认框与实际保存名不一致）。

### Changed

- 「删除原视频」的确认框现在只会在成品已保存后出现；分享仅用于快速传给其它应用，不再作为「已有副本」的依据。
- 版本元数据更新为 `1.10.1` / `versionCode 44`。

### Tests

- 修复 3 个从 1.10.0 起就一直失败、导致 CI/发版整条流水线红掉的单元测试：两个相册保存用例依赖 Robolectric 下无法被 Mockito 拦截的 `ContentResolver.query`（改为对抽出的纯判定函数做断言），一个 `describeSaveError` 用例断言了与实现相反的结果（无错误时才是 null）。
- 新增同名覆盖判定表与「CreateDocument 目标 == file 源」的回归用例。

### Docs

- README 同步「按原名覆盖」的落点判定与删除原视频的前提。

## [1.10.0] — 2026-12-06

### Added

- **「成品记录」页（设置 → 成品记录）。** 编码完成但保存失败的成品不再只是一次性中间态：列出 `files/unsaved_batch/` 里的成品（名称、大小、编码时间、来源），可直接重试保存、分享或删除；升级前遗留在该目录、没有索引的旧成品也会被自动补登记。同一页还展示最近 30 次保存尝试（成功与失败都记），可「播放成品」「打开所在目录」或从历史中删除。
- **批量队列断点恢复。** 队列（URI、显示名、大小、状态、输出名）在每次条目切换时落盘；进程被杀或系统回收后重启会提示「上次批量被中断，恢复/丢弃」，恢复出的进行中条目重新排队，已完成条目不重跑。分享/照片选择器授予的 URI 若跨进程失效，恢复后该条会如实失败并提示重新授权。
- **保存前容量预检。** 保存单条成品或开始批量前，按估算需求与目标卷 `StatFs` 剩余空间比较，明显不足时先警告（估算值），可选择「仍然保存/开始」或先更换目录。
- **保存目标名预检与确认。** 保存前显示「将保存为 xxx.mp4」；会覆盖同名旧成品、因保护源视频/队列输入而改用唯一名时先确认，并明确「源视频不会被覆盖」。
- **成品打开/定位。** 结果页与批量汇总对每个成功项提供「播放成品」「打开所在目录」（相册走 `MediaStore`/查看器，自定义目录走 `DocumentsContract` 目录 document）；设备没有可处理应用时降级 Toast，不会静默无反应。

### Changed

- 批量汇总页逐条显示实际落盘名与落点目录；自定义目录不可写回退到相册时，在该条目标注真实落点与原因。
- 失败页「重试」不再清空已选视频与上次参数：回到配置页保留选择，重新调参或直接再压一次即可。
- 批量页顶部直接展示「所有条目套用当前设置」提示；「批量期间请保持前台」改为「可切后台/息屏，长批量建议允许通知并关闭省电限制」，与既有 `dataSync` 前台服务 + wake lock 的实现一致。
- 「前台服务」相关文案统一为「受保护的导出」；删除已无引用的 `performance_tuning_io` 字符串。
- 删除原视频确认框显示将删除的文件名与所在目录（照片选择器场景也可核对），解析失败时退回 URI 摘要。
- 版本元数据更新为 `1.10.0` / `versionCode 43`。

### Tests

- 新增未保存成品索引、批量队列快照、导出历史、容量估算的纯 JVM 测试（编解码无损、坏行容错、上限裁剪、容量换算与边界）。

### Docs

- README 同步 1.10.0 能力描述（成品记录、断点恢复、容量预检、播放/定位）。

## [1.9.6] — 2026-12-06

### Fixed

- **批量运行中收到新的多视频分享不会替换正在执行的队列。** 忙碌期间拒绝新队列，队列准备采用代数校验，旧 runner 使用队列快照并禁止写入新代状态；同一轮里重名视频按实际落盘名登记，避免成片相互覆盖。
- **取消导出会真正停止。** 取消时同时作废正在探测/规划的准备协程，取消后它不会再启动编码器或前台服务；准备阶段一开始就进入忙碌状态，不会被第二个选择、分享或批量插入。
- **竖屏预设/默认分辨率不会再升采样。** 短边目标统一限制在源视频短边以内；Medium/Low 的可用性按短边判断。
- **音频配置不再静默冲突。** 默认/质量预设不取消用户的默认静音；已知源音频码率时，预设和自动调整不再请求高于源的码率，编码计划也再次设上限。
- **保存同名成品更安全。** SAF、MediaStore 和 API 24–28 的 legacy Movies 保存均写完新副本后再替换旧成品；同名的源视频、或与队列中其它输入同名的文件，改用唯一名称保存，绝不删除。相册旧条目查找改为比较完整相对路径（`DCIM/Compressor` 不会再被当成 `Movies/Compressor`）。MediaStore 的重命名/发布现在校验实际更新行数，未发布成功不会报成功；无输出流时会清理 pending 行，失败时尝试恢复旧条目；legacy 保存失败不再遗留大体积 `.part`。
- **批量保存失败可恢复。** 汇总页支持重试保存与分享；未保存成品立即移入应用私有 `files/unsaved_batch/`，保存途中被取消也不会随 cache 清理丢失。重试期间禁止重复操作或清空队列。
- **保存期间不再接受新的选择或队列**，避免旧保存结果写进另一条视频的状态。
- **单条导出也使用前台服务及按性能模式选择的 wake lock。** 结束、失败、取消时释放保护；文档不再把批量看门狗描述为单条看门狗。
- 自定义输出目录授权失败会提示；批量结束清除单条选择状态；文件名 palette 可按落点插入；压缩页处理安全区；修正各语言权限文案（不再声称「无法访问存储」）、队列上限文案与容量描述。
- FileProvider 不再暴露整块共享存储；备份规则排除外部输出与未保存成品；手动发版统一使用被选 tag 生成产物名和预发布标记；Issue 自动关闭规则不再把已实现功能主题一概判为超范围。

### Changed

- 版本元数据更新为 `1.9.6` / `versionCode 42`。

### Tests

- 增加竖屏分辨率上限、源音频码率上限、默认静音保留、相册相对路径匹配（含 `DCIM/Compressor` 反例）和 MediaStore pending 行清理的回归测试。

### Docs

- 新增 [`docs/AUDIT-1.9.6-fixes.md`](docs/AUDIT-1.9.6-fixes.md)：逐条对照 1.9.5 审计结论、记录修复过程新发现的问题与真机验证清单。

## [1.9.5] — 2026-12-05

### Fixed

- **部分视频压完没有声音（随机出现）**。三个来源，逐个堵住：
  1. **探测失败被当成「没有音轨」**。`probeTracks` 抛异常时返回全 null 的探测结果，
     `hasAudio` 因此为 false，导出直接 `setRemoveAudio(true)`。现在区分「探测成功且确实
     没有音轨」与「探测失败」：后者一律按有音频处理，交给 Media3 自己判断。
  2. **探测失败的结果还会被缓存**，导致这条视频重试也永远「没有音轨」。失败结果不再入缓存。
  3. **`setAudioMimeType` 只在非 passthrough 时设置**。一旦 passthrough 判定与实际源不符
     （探测偏差、非 AAC 源被误判），音频就会被静默丢弃 —— 成品能播但没声音。现在只要这条
     导出应当带音频就显式声明输出音频 MIME。
- **导出完成后自检音频**：源有音轨、成品却没有时，自动强制编码音频重试一次（只重试一次），
  并给出提示，而不是让用户自己去发现没声音。

## [1.9.4] — 2026-12-05

### Fixed

- **同名覆盖仍然会生成「名称 (1).mp4」**。1.9.3 假定 `renameTo()` 返回 true 就等于
  「已经覆盖成功」，但 `DocumentsContract.renameDocument` 遇到重名时**不覆盖**，
  而是把文件改名成 `名称 (1).mp4` 并照样返回成功 —— 于是第 2 步误判成功直接返回，
  永远走不到删除旧文件那一步。
  现在改为：**先删同名旧文件，再改名，并且忽略 `renameTo` 的返回值**，
  只认「改完之后目录里确实存在目标名」这一事实。若 provider 仍塞出 `(N)` 副本，
  会在兜底分支里清掉。
- **相册路径的同名条目可能查不到**。部分 ROM 的 `RELATIVE_PATH` 存法不一致
  （结尾斜杠、大小写），精确匹配失败就会退化成 `insert` 新条目、又生成 `(1)`。
  现在先精确匹配，失败再按 `DISPLAY_NAME` 查、在内存里按目录名过滤。
  另外 `insert` 之后会回查真实 `DISPLAY_NAME`，被改名就立刻改回目标名。

## [1.9.3] — 2026-12-05

### Fixed

- **保存到相册时同名文件会变成「原名称 (1).mp4」**。1.9.2 的按原名覆盖只做在
  自定义 SAF 目录这条链路上，相册（MediaStore）路径仍然是直接 `insert`，
  MediaStore 遇到重名会**自动改名**，于是每次都多出一个 `(1)` 副本，覆盖从未生效。
  现在相册路径先按 `RELATIVE_PATH + DISPLAY_NAME` 查同名条目，命中就复用它的 URI
  原地重写（`"wt"` 截断写入，避免旧文件更长时留下尾巴），没有才新建条目。

## [1.9.2] — 2026-12-05

### Changed

- **同名文件按原名覆盖，不再加 `_compressed` 后缀**。目标名与已有文件（包括源视频
  本身）相同时，直接替换掉它，名字保持模板生成的原样。覆盖过程是串行的、失败安全的：
  先写完整 `.part` → 先试「改名即覆盖」→ 只有 provider 拒绝时才删旧文件再改名 →
  若仍失败则把完整产物存成 `_2` 并报错。任何时刻磁盘上都至少有一份完整文件。

### Fixed

- **原名覆盖后「删除原视频」会删掉成品**。目标名等于源视频名时，覆盖成功后源文件
  已不存在，该按钮原本仍会显示并删除同位置的文件 —— 也就是刚存好的成品。
  现在 `copyToTree` 会回报 `overwroteSource`，结果页据此隐藏该按钮。
- **1.9.0 的避让后缀不可读**：之前用 epoch 毫秒（`185体育_1796476385923.mp4`）。

## [1.9.0] — 2026-12-05

### Changed

- **批量队列取消 50 条上限**。队列项只保存 Uri + 名字 + 两个 Long，一万条也只有
  几百 KB；真正的瓶颈是编码器，而队列本来就是顺序执行的。系统照片选择器仍有平台
  上限（`MediaStore.getPickImagesMaxLimit()`），那个是 AndroidX 在组合期强校验的，
  不能跟着放开，现已拆成 `BatchLimits.pickerMaxItems()` 单独取值。
  唤醒锁从「6 小时 × 队列长度」改为单次 6 小时、**每条开始时续期**，长队列不会中途
  被系统挂起，也避免了原来的整型溢出隐患。

### Added

- **内置文件浏览器支持全选 / 取消全选**。顶栏新增按钮，只作用于**当前文件夹**内的
  视频（不含子文件夹），并且只增删当前目录的选择 —— 在别的目录已经勾好的视频不会被
  清掉。目录里没有视频时按钮置灰。

### Fixed

- **同名覆盖时可能删掉源视频**。若输出目录就是源视频所在目录，且文件名模板去掉了
  `compressed` 后缀，目标名会与源视频同名；旧逻辑把「同名文件」一律当作上一次的
  成品删掉，删掉的其实是用户的原始视频。现在 `MediaSaver.copyToTree` 会比对源文件名，
  同名时自动改用带时间戳的新名字，宁可多一个文件也不动源文件。同时临时文件改用
  进程内唯一名（`xxx.<nanoTime>.part`），不再误删用户自己命名的 `.part` 文件。

## [1.8.2] — 2026-12-03

### Fixed

- **SAF provider 不支持重命名时也不删旧成品**：1.8.1 的临时文件写入已保护“写入中失败”，但 provider 写完后如果 `renameTo()` 返回 false，仍会先删旧目标再报错，可能留下刚写好的 `.part` 且丢旧输出。现在先尝试 rename；不支持 rename 时改用带时间戳的新文件名保留完整产物，旧成品不动。

## [1.8.1] — 2026-12-03

### Fixed

- **导出进行中收到新选择会错配、并可能删错原视频**：单条压缩/批量运行中从别处「分享到
  Compressor」或「打开方式」打开另一条视频时，选择状态被整体替换而旧 `Transformer` 仍在
  编码 —— 成品按当前状态命名保存（名字是 B、内容是 A），结果页「删除原视频」删的是 B。
  现在导出/批量进行中收到新选择会先取消并明确提示，不再静默错配。
- **批量中某条探测失败会用上一条再压一遍**：`loadSelection` 读不到视频轨时返回 `false`，
  批量循环把该条标 FAILED 并继续，不会再用上一条的 URI 重压并标 DONE、相册多出重复成品。
- **单条「无视频轨道」错误永远不显示**：错误只写进状态而 `selectedUri` 仍为 null，界面停在
  空页、点了没反应。现在空页会把错误弹出来。
- **默认文件浏览器模式下「删除原视频」按钮不出现**：旧判定只看 `READ_MEDIA_VIDEO`，
  而浏览器返回的是 `file://`（只需「所有文件访问」就能删），Android ≤12 更是永远不显示。
  改为按实际可删能力判断。
- **SAF 自定义目录覆盖同名成品时先删后写**：写到一半失败（空间不足/provider 断连/存储移除）
  会把上一次保存好的输出弄丢。改为「写 `.part` 临时文件 → 成功后删旧文件并改名」。
- **「继续添加视频」会替换而不是追加队列**：`prepareBatch` 增加 `append` 参数，按钮语义
  改为追加（按 uri 去重、受队列上限约束）。
- **`onCleared()` 不取消 Transformer**：任务被划掉后编码仍继续、无通知无 UI，还会与新会话
  抢编码器；现在显式取消。

## [1.8.0] — 2026-11-22

### Added

- **Android 16 / HyperOS adaptation audit** (`docs/AUDIT-1.8.0.md`): 16 KB page
  size, edge-to-edge, predictive back, foreground-service types and the
  Android 15+ `dataSync` six-hour cap are all covered.
- `CompressionForegroundService.onTimeout()` stops the foreground state cleanly
  when the platform hits the six-hour limit instead of letting it ANR.
- Full code audit (`docs/AUDIT-1.8.0.md`) with a refreshed triage table.

### Changed

- `CompressorViewModel` split: `codec/CodecCapabilities` (encoder queries,
  MediaTek detection) and `storage/MediaSaver` (SAF / MediaStore / Uri) are now
  standalone units; the ViewModel dropped from 2,583 to 2,383 lines.
- Portrait-aware resolution maths moved to
  `CompressorUiState.heightForShortSide()` / `shortSideForHeight()` and reused by
  the preset logic, the selection probe and `autoAdjust()`.
- The three copies of the "Start compression" button are now one composable.
- README rewritten: fork differences, permissions, HyperOS setup, build, signing
  and CI release flow, architecture and known limits.

### Fixed

- **A failed save no longer looks like a failed compression.** Save errors use a
  dedicated `saveError` channel, the result screen shows "Not saved yet: …" and
  keeps the finished file available for retry instead of routing to the failure
  screen whose back button deleted the output.
- The batch engine now uses the application context, so a multi-hour queue can
  no longer retain a destroyed Activity.
- A file without a readable video track fails immediately with a clear message
  instead of silently compressing with a 10 MB default target.
- `pendingCompletion` is cleared when an export settles.
- `shareVideo()` no longer force-unwraps `Uri.path`.
- Hard-coded English in `InfoDialog`, `ResultScreen` and `PresetsSettingsScreen`
  replaced with localised strings (en + zh-rCN).

## [1.7.3] — 2026-11-22

### Fixed

- **"Unexpected runtime error" on variable-frame-rate videos** (social media
  downloads, screen recordings, 23.976/29.97 fps sources). Media3 1.11.0 added a
  frame-rate precondition that throws when a decoder reports `frame-rate = 0`;
  the fix (androidx/media#3399) is in Media3 1.11.1, which is now used.
- Reported frame rates are normalised (0 / NaN / >240 fps fall back to 30 fps)
  before they reach the encoder, so VFR metadata can no longer poison the plan.

### Added

- **Compatibility retry.** If an export still fails with
  `ERROR_CODE_UNEXPECTED` / `ERROR_CODE_FAILED_RUNTIME_CHECK`, Compressor
  automatically retries once with the simplest configuration: H.264, original
  frame rate, no scaling, no encoder hints and AAC passthrough. A warning
  explains what happened.

## [1.7.2] — 2026-11-22

### Added

- **Built-in file browser** (`Settings → Video picker → Built-in file browser`).
  It walks shared storage directly with `MANAGE_EXTERNAL_STORAGE`, so no system
  picker, no Storage Access Framework and no HyperOS "secure access" dialog is
  involved. Folders are browsable (including SD cards), videos show their size,
  and batch selection works the same way as in the system pickers.
- The built-in browser is the **default** picker mode. The Android photo picker
  and the third-party chooser (MT Manager, Files, galleries) are still available
  in Settings.

### Changed

- `VideoPickerMode` gained `FILE_BROWSER`; the picker dialog now renders its
  three options through one shared composable instead of three copies.

### Notes

- `MANAGE_EXTERNAL_STORAGE` is an all-files permission: Google Play restricts it
  to file managers and similar apps, so this fork is intended for sideloading.
  Revoke it any time in system settings — the other picker modes keep working.
- Android 7–9 fall back to `READ_EXTERNAL_STORAGE`, Android 10 additionally uses
  `requestLegacyExternalStorage`.

## [1.7.1] — 2026-11-22

### Added

- **Batch compression.** Pick up to 50 videos, review the queue, and compress them
  one after another with per-video progress, per-video error reporting and a
  storage summary at the end. Every queued video uses the current video, audio
  and preset settings.
- **Performance screen** (`Settings → Performance`) that detects the SoC, GPU,
  core count/frequency, RAM and OS, and shows exactly which encoder tunings are
  active.
- **Performance mode** (`Auto` / `Maximum` / `Balanced`). `Auto` enables the
  aggressive profile on flagship and high-end hardware only.
- **MediaTek / Dimensity tuning.** Realtime priority is never requested from
  MediaTek encoders (they reject it on some ROMs), VBR stays forced, and a
  hint-free retry is attempted if an encoder rejects `operating-rate` /
  `priority`.
- **HyperOS background protection.** Batch exports run inside a `dataSync`
  foreground service with a progress notification, plus an optional partial wake
  lock, so HyperOS cannot freeze a long queue mid-encode.
- **Per-device encoder database** (Media3 `CodecDbLite`) enabled for all exports.
- **GPU tone mapping for HDR → H.264.** HDR sources now go through the OpenGL
  tone-map path when the target codec cannot carry HDR (previously Pixel 10 only).
- **Pipelined batch queue**: the next video is probed while the current one is
  encoding, and probes are cached (4-entry LRU) instead of a single slot.
- Simplified Chinese translations for every new string.

### Changed

- The save pipeline (`SAF folder`, `MediaStore`, `CreateDocument`) now shares one
  implementation, so all three destinations behave identically.
- `Transformer.start()` failures are reported as normal export errors instead of
  crashing the app.
- MediaStore rows are deleted if writing the output stream fails, instead of
  leaving a permanently pending item in the gallery.

### Fixed

- Progress no longer keeps running after a cancelled batch item.
- A failed batch save keeps the finished file in the cache instead of silently
  losing the export, and falls back to the gallery when a SAF folder is broken.
- HDR warnings are appended to the plan warnings instead of replacing them.

## [1.7.0] — upstream baseline

See the upstream project history for everything before this fork.
