# 内置实时漫画翻译与嵌字引擎技术架构（`mihon.feature.translation`）

本文档面向参与本仓库开发、算法调优与问题排查的工程师，所有类名、函数签名、配置键、阈值常量、模型文件与缓存版本号均直接对应当前代码库实现。

---

## 目录

1. [总体架构与模块地图](#1-总体架构与模块地图)
2. [调度、会话隔离与并发预取机制](#2-调度会话隔离与并发预取机制)
3. [端侧视觉检测、OCR 与文本分类过滤](#3-端侧视觉检测ocr-与文本分类过滤)
4. [云端翻译协议、混合防风控路由与本地大模型](#4-云端翻译协议混合防风控路由与本地大模型)
5. [像素级图像修补、直排排版与可变字体引擎](#5-像素级图像修补直排排版与可变字体引擎)
6. [双层缓存治理、可观测性、发布兼容与桌面测试台](#6-双层缓存治理可观测性发布兼容与桌面测试台)
7. [后续开放优化方向](#7-后续开放优化方向)

---

## 1. 总体架构与模块地图

### 1.1 端到端数据流与并发重叠流水线

```mermaid
flowchart TD
    subgraph UI["阅读器与章节界面 (Pager / Webtoon / WebGPU)"]
        RP["ReaderPage (effectiveStream & translationRevisionFlow)"]
        Pill["ReaderTranslationStatusPill (72..156dp 状态胶囊)"]
        QuickBar["TranslationQuickActionsBar & ReaderPageActionsDialog"]
        ChapBadge["ChapterPretranslateIndicator (章节列表环形进度)"]
    end

    subgraph Orchestration["会话与并发编排层"]
        Coord["TranslationCoordinator (activeSessionToken / PageKey)"]
        SpecCache["preparedOcrCache (4 页轻量 TextBlock 预取缓存)"]
        PreWorker["ChapterPretranslateManager & ChapterPretranslateWorker"]
        Cache["TranslationCache (meta 30d + rendered WebP88 14d + cache_manifest.json)"]
    end

    subgraph Vision["端侧视觉与文本过滤层 (ONNX Runtime 1.32.0)"]
        Models["TranslationModelManager (HTTP/1.1 Range 续传 & SHA-256)"]
        Det["OnnxTextDetector + DetectorPostProcessor (RT-DETR 640x640)"]
        Ocr["OnnxMangaOcrEngine + MangaOcrPostProcessor (224x224 + 极性反相)"]
        Split["MangaOcrColumnSplitter (横/竖投影分段 & 窄列补白)"]
        Filter["SfxTextClassifier + ChineseContentDetector"]
    end

    subgraph NLP["翻译路由层"]
        Router["FallbackTranslator (CLOUD / LOCAL / SMART_SPLIT_HYBRID)"]
        Cloud["OpenAiCompatibleTranslator + CloudTranslationProtocol"]
        Local["LocalLlamaTranslator + SakuraPromptBuilder (llamacpp-kotlin 0.5.3)"]
    end

    subgraph Typeset["像素修补与排版渲染层"]
        Inpaint["TypesetterInpainter (Mode A 气泡泛洪 / Mode B 笔画调和扩散)"]
        Layout["TypesetterLayout (二分字号 / 90° 标点 / 纵中横)"]
        Canvas["CanvasTypesetter + TranslationFontManager (SFNT fvar wght=500)"]
    end

    RP --> Coord
    PreWorker --> Coord
    Coord <--> Cache
    Coord <--> SpecCache
    Models --> Det
    Models --> Ocr
    Models --> Local
    Coord --> Det --> Ocr
    Ocr <--> Split
    Ocr --> Filter --> Router
    Router --> Cloud
    Router --> Local
    Router --> Inpaint --> Layout --> Canvas
    Canvas --> Cache --> RP
    Coord --> Pill
    QuickBar --> Coord
    ChapBadge --> PreWorker
```

### 1.2 核心包结构（`app/src/main/java/mihon/feature/translation/`）

| 子包 / 模块 | 核心源码文件 | 职责说明 |
| :--- | :--- | :--- |
| `domain/model/` | [`TextBlock.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TextBlock.kt)、[`PageTranslationMeta.kt`](../app/src/main/java/mihon/feature/translation/domain/model/PageTranslationMeta.kt)、[`TranslationStatus.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationStatus.kt)、[`TranslationContext.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationContext.kt)、[`TranslationBatchResult.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationBatchResult.kt)、[`TranslationFailure.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationFailure.kt)、[`SfxTranslationMode.kt`](../app/src/main/java/mihon/feature/translation/domain/model/SfxTranslationMode.kt)、[`TranslationEngineMode.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationEngineMode.kt)、[`ContentFilterFallbackStrategy.kt`](../app/src/main/java/mihon/feature/translation/domain/model/ContentFilterFallbackStrategy.kt)、[`TranslationCacheAutoCleanPolicy.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationCacheAutoCleanPolicy.kt)、[`TranslationStyle.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationStyle.kt)、[`TranslationStats.kt`](../app/src/main/java/mihon/feature/translation/domain/model/TranslationStats.kt) | 领域模型、归一化文本框 `NormalizedBox`、序列化元数据 DTO、页面状态机与错误分类 |
| `domain/engine/` | [`TextDetector.kt`](../app/src/main/java/mihon/feature/translation/domain/engine/TextDetector.kt)、[`OcrEngine.kt`](../app/src/main/java/mihon/feature/translation/domain/engine/OcrEngine.kt)、[`TextTranslator.kt`](../app/src/main/java/mihon/feature/translation/domain/engine/TextTranslator.kt)、[`ImageTypesetter.kt`](../app/src/main/java/mihon/feature/translation/domain/engine/ImageTypesetter.kt) | 四大核心处理阶段抽象接口（含 `warmUp()` / `closeSessions()` 生命周期钩子） |
| `data/` | [`TranslationCoordinator.kt`](../app/src/main/java/mihon/feature/translation/data/TranslationCoordinator.kt)、[`TranslationCache.kt`](../app/src/main/java/mihon/feature/translation/data/TranslationCache.kt)、[`TranslationPreferences.kt`](../app/src/main/java/mihon/feature/translation/data/TranslationPreferences.kt) | 会话级流水线调度器、双层 TTL 磁盘缓存 + 清单治理、配置项与缓存指纹计算 |
| `data/model/` | [`TranslationModelId.kt`](../app/src/main/java/mihon/feature/translation/data/model/TranslationModelId.kt)、[`TranslationModelManager.kt`](../app/src/main/java/mihon/feature/translation/data/model/TranslationModelManager.kt)、[`ModelInstallState.kt`](../app/src/main/java/mihon/feature/translation/data/model/ModelInstallState.kt) | 视觉 ONNX 与本地 GGUF 模型的镜像解析、断点续传、SHA-256 校验与 SAF 导入 |
| `data/vision/` | [`OnnxTextDetector.kt`](../app/src/main/java/mihon/feature/translation/data/vision/OnnxTextDetector.kt)、[`DetectorPostProcessor.kt`](../app/src/main/java/mihon/feature/translation/data/vision/DetectorPostProcessor.kt)、[`MangaReadingOrderSorter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/MangaReadingOrderSorter.kt)、[`OnnxMangaOcrEngine.kt`](../app/src/main/java/mihon/feature/translation/data/vision/OnnxMangaOcrEngine.kt)、[`MangaOcrPostProcessor.kt`](../app/src/main/java/mihon/feature/translation/data/vision/MangaOcrPostProcessor.kt)、[`MangaOcrColumnSplitter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/MangaOcrColumnSplitter.kt)、[`SfxTextClassifier.kt`](../app/src/main/java/mihon/feature/translation/data/vision/SfxTextClassifier.kt)、[`ChineseContentDetector.kt`](../app/src/main/java/mihon/feature/translation/data/vision/ChineseContentDetector.kt)、[`TypesetterInpainter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/TypesetterInpainter.kt)、[`TypesetterLayout.kt`](../app/src/main/java/mihon/feature/translation/data/vision/TypesetterLayout.kt)、[`CanvasTypesetter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/CanvasTypesetter.kt) | ONNX 视觉推理封装与全部纯 JVM 检测/OCR/分列/分类/抹字/直排布局算法 |
| `data/translator/` | [`CloudTranslationProtocol.kt`](../app/src/main/java/mihon/feature/translation/data/translator/CloudTranslationProtocol.kt)、[`OpenAiCompatibleTranslator.kt`](../app/src/main/java/mihon/feature/translation/data/translator/OpenAiCompatibleTranslator.kt)、[`FallbackTranslator.kt`](../app/src/main/java/mihon/feature/translation/data/translator/FallbackTranslator.kt)、[`LocalLlamaTranslator.kt`](../app/src/main/java/mihon/feature/translation/data/translator/LocalLlamaTranslator.kt)、[`SakuraPromptBuilder.kt`](../app/src/main/java/mihon/feature/translation/data/translator/SakuraPromptBuilder.kt) | OpenAI/DeepSeek 协议与 JSON 自愈解析、二分拆泡混合路由、端侧 `llama.cpp` 推理封装 |
| `data/font/` | [`TranslationFontManager.kt`](../app/src/main/java/mihon/feature/translation/data/font/TranslationFontManager.kt) | 本地 `.ttf`/`.otf`/`.ttc` 字体导入、魔数校验与可变字体 SFNT `fvar` `wght` 轴钳制 |
| `data/pretranslate/` | [`ChapterPretranslateManager.kt`](../app/src/main/java/mihon/feature/translation/data/pretranslate/ChapterPretranslateManager.kt)、[`ChapterPretranslateWorker.kt`](../app/src/main/java/mihon/feature/translation/data/pretranslate/ChapterPretranslateWorker.kt)、[`ChapterPretranslateState.kt`](../app/src/main/java/mihon/feature/translation/data/pretranslate/ChapterPretranslateState.kt)、[`PretranslateProgress.kt`](../app/src/main/java/mihon/feature/translation/data/pretranslate/PretranslateProgress.kt) | 后台整章顺序预汉化队列管理、WorkManager 前台服务通知与章节完成徽章持久化 |
| `data/debug/` | [`TranslationDebugLogger.kt`](../app/src/main/java/mihon/feature/translation/data/debug/TranslationDebugLogger.kt)、[`TranslationLogEntry.kt`](../app/src/main/java/mihon/feature/translation/data/debug/TranslationLogEntry.kt) | 按需启用的 400 条内存环形缓冲区、协程上下文页码染色、密钥脱敏与按日落盘日志 |
| `di/` & `ui/` | [`TranslationBindings.kt`](../app/src/main/java/mihon/feature/translation/di/TranslationBindings.kt)、[`SettingsTranslationScreen.kt`](../app/src/main/java/mihon/feature/translation/ui/SettingsTranslationScreen.kt)、[`TranslationErrorFormatter.kt`](../app/src/main/java/mihon/feature/translation/ui/TranslationErrorFormatter.kt) | Metro DI 依赖图绑定容器、翻译全局设置界面与本地化错误格式化 |

### 1.3 阅读器与宿主接入点（零破坏性图像流挂载）

翻译模块**不篡改 `ChapterCache` 中的原始漫画图片字节**，而是通过 `ReaderPage` 上的响应式派生流实现原图与译图的瞬时无损切换：

- **[`ReaderPage.kt`](../app/src/main/java/eu/kanade/tachiyomi/ui/reader/model/ReaderPage.kt)**：持有 `translatedStream: (() -> InputStream)?`、`showOriginalOverride: Boolean`、`translationStateFlow: MutableStateFlow<TranslationStatus>` 与 `translationRevisionFlow: StateFlow<Int>`。对于双页分割产生的 `InsertPage`，通过 `translationTarget` 统一转发至 `parent` 页；`effectiveStream(translationEnabled)` 在未开启翻译、单页临时看原图或译图流读取异常时自动回退至原始 `stream`。
- **三大阅读引擎同步刷新**：
  - 翻页模式 [`PagerPageHolder.kt`](../app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/pager/PagerPageHolder.kt) 与条漫模式 [`WebtoonPageHolder.kt`](../app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/webtoon/WebtoonPageHolder.kt) 联合监听 `(translationEnabled, page.translationRevisionFlow)`，变化时重新读取 `page.effectiveStream(translationEnabled)` 刷新图层。
  - WebGPU 模式 [`WebGpuViewer.kt`](../app/src/main/java/eu/kanade/tachiyomi/ui/reader/viewer/webgpu/WebGpuViewer.kt) 在 `translationWatchJob` 中订阅 `page.translationRevisionFlow.drop(1)`，译图就绪后自动重新解码上传 GPU 纹理。
- **阅读器交互与保存分享**：
  - [`ReaderViewModel.kt`](../app/src/main/java/eu/kanade/tachiyomi/ui/reader/ReaderViewModel.kt) 在 `init` / `onCleared()` 中配对调用 `beginMangaSession(mangaId)` / `endMangaSession(sessionToken, mangaId)`，并在保存/分享单页图片时支持导出当前译图流或原图流。
  - [`ReaderActivity.kt`](../app/src/main/java/eu/kanade/tachiyomi/ui/reader/ReaderActivity.kt) 渲染右上角/边角 `ReaderTranslationStatusPill`（宽度约束在 `72dp..156dp`，避免 Material 3 默认 `240dp` 进度条撑宽竖屏胶囊；`Ready`/`NoText` 后约 2.5 秒自动淡出；缺模型或鉴权/配置错误时支持点击直达 `SettingsTranslationScreen`）以及可选的 `ReaderTranslationDebugOverlay`。
  - [`TranslationQuickActionsBar.kt`](../app/src/main/java/eu/kanade/presentation/reader/components/TranslationQuickActionsBar.kt)（单击屏幕呼出菜单栏时浮现）与 [`ReaderPageActionsDialog.kt`](../app/src/main/java/eu/kanade/presentation/reader/ReaderPageActionsDialog.kt)（长按页面呼出）提供**原图/译图切换**、**本书术语表（含 AI 提炼）**、**重译本页**、**缓存白名单开关**及（开启调试日志时的）**复制本页日志**一键入口。
  - [`ChapterPretranslateIndicator.kt`](../app/src/main/java/eu/kanade/presentation/manga/components/ChapterPretranslateIndicator.kt) 嵌入 [`MangaChapterListItem.kt`](../app/src/main/java/eu/kanade/presentation/manga/components/MangaChapterListItem.kt) 下载按钮左侧，仅在该作品启用翻译或存在预汉化状态时显示，保持中文熟肉书架整洁。
- **Metro DI 组装**：[`AppGraph.kt`](../app/src/main/java/mihon/app/di/AppGraph.kt) 挂载 `@BindingContainer object TranslationBindings`；[`OnnxTextDetector`](../app/src/main/java/mihon/feature/translation/data/vision/OnnxTextDetector.kt)、[`OnnxMangaOcrEngine`](../app/src/main/java/mihon/feature/translation/data/vision/OnnxMangaOcrEngine.kt) 与 [`CanvasTypesetter`](../app/src/main/java/mihon/feature/translation/data/vision/CanvasTypesetter.kt) 通过 `@ContributesBinding(AppScope::class)` 注入单例图，[`TranslationFontManager`](../app/src/main/java/mihon/feature/translation/data/font/TranslationFontManager.kt) 与 [`TranslationPreferences`](../app/src/main/java/mihon/feature/translation/data/TranslationPreferences.kt) 通过 `@Inject @SingleIn(AppScope::class)` 构造注入。

---

## 2. 调度、会话隔离与并发预取机制

[`TranslationCoordinator.kt`](../app/src/main/java/mihon/feature/translation/data/TranslationCoordinator.kt) 是整个实时翻译系统的核心状态机，解决了快速翻页、跨书切换、无字插画连页与云端网络等待四大并发痛点：

### 2.1 会话令牌隔离（防止跨漫画串台与旧协程污染）

- 每个队列键定义为 `PageKey(mangaId, chapterId, pageIndex)`。
- `beginMangaSession(mangaId)` 在 `sessionLock` 下原子递增 `activeSessionToken`、更新 `activeMangaId`、清空跨页对话历史 `chapterDialogueHistory` 与 `preparedOcrCache`，并取消所有非当前 `sessionToken` 的排队/执行中任务。
- 对话历史写入 `recordDialogueHistory` 与译图挂载均校验 `sessionToken == activeSessionToken`，确保退出书籍 A 后立刻打开书籍 B 时，A 的迟到协程绝不会污染 B 的上下文或页面流；旧 `ReaderViewModel.onCleared()` 调用 `endMangaSession(oldToken, oldMangaId)` 时也仅在令牌仍匹配时才会清理当前会话。

### 2.2 动态跨 `NoText` 顺延预取窗口与抖动宽限窗

- 基础窗口调度当前页 `currentIndex`（`priority = 0`）及前方 `currentIndex + 1 .. min(lastIndex, currentIndex + preloadPages)`（`DEFAULT_PRELOAD_PAGES = 2`，可调范围 `0..5`）。
- **跨 `NoText` 动态顺延**：当 `preloadPages > 0` 且窗口内已确认的 `TranslationStatus.NoText` 无字插画页使有效待译页不足 `preloadPages` 时，向后延伸扫描最多 `+4` 页（`MAX_NOTEXT_PRELOAD_EXTENSION = 4`）。对于超出基础窗口的延伸页，**仅在原图已下载就绪（`targetPage.status == Page.State.Ready && targetPage.stream != null`）时才入队**，绝不与慢速网络抢占原图下载带宽；一旦某页在运行中判定为 `NoText`，立即触发 `markPageNoTextAndExtendPreload` 动态补齐下一张已就绪页面。
- **单页回翻宽限窗**：`currentIndex - 1` 保留在 `windowKeys` 内并降级为 `GRACE_WINDOW_PRIORITY = 100`，防止读者在相邻两页间来回微调滑动时反复取消并重发正在执行的请求。
- **取消临界区云端结果落盘保护**：当 `textTranslator.translatePage(...)` 恰好在用户翻页取消协程的瞬间成功返回时，使用 `withContext(NonCancellable)` 将内容寻址的 `PageTranslationMeta` 写入 `cache.putMeta(...)`，确保已消耗的 API Token 成果永不丢失，回翻该页时可直接从 `meta` 零 Token 秒级渲染。

### 2.3 视觉/云端流水线并发重叠（Speculative OCR Prefetch）

- 当主工作协程正在等待当前页 `textTranslator.translatePage(...)` 的云端网络 I/O 时，`TranslationCoordinator` 会在后台并发启动 **1 个**推测式视觉预取任务（`InFlightSpeculativeOcr`），针对队列中下一张未命中缓存的就绪页提前执行：`解码 Bitmap -> OnnxTextDetector -> OnnxMangaOcrEngine -> SfxTextClassifier / ChineseContentDetector -> 立即 recycle() 释放 Bitmap`。
- 预取结果仅将轻量的 `List<TextBlock>` 存入容量上限为 **4 页**的内存 LRU `preparedOcrCache`（`MAX_PREPARED_OCR_ENTRIES = 4`，以 `(imageHash, configFingerprint)` 为键，**绝不驻留任何 `Bitmap`**）。
- **低内存与超大图保护**：当设备剩余 JVM 堆内存 `< 32 MB`（`MIN_FREE_HEAP_FOR_SPECULATION_BYTES`）或 `ActivityManager.isLowRamDevice == true`，或 `inJustDecodeBounds` 探测原图像素 `> 12_000_000`（12MP，`MAX_SPECULATIVE_IMAGE_PIXELS`）时自动跳过推测预取。
- **严格顺序上下文**：下一页轮到主协程执行时直接命中 `preparedOcrCache`（日志记录 `Speculative OCR prefetch hit`），并在此时才读取刚更新完的 `chapterDialogueHistory`（取 `pageIndex - 2` 与 `pageIndex - 1` 每页最多 `MAX_CONTEXT_LINES_PER_PAGE = 6` 条非拟声词双语对照）发起云端翻译，既隐藏了下一页约 `0.8s–2.2s` 的端侧视觉耗时，又严格保持了跨页人称代词与语气上下文的顺序一致性。

### 2.4 ONNX 异步预热、闲置卸载与后台整章预汉化

- **异步预热与 120 秒闲置回收**：`beginMangaSession` 在漫画启用翻译且视觉模型已安装时异步调用 `textDetector.warmUp()` 与 `ocrEngine.warmUp()` 消除首翻冷启动卡顿；`endMangaSession` 在无活跃阅读器会话且 `activeDirectTranslations == 0` 时启动 `DEFAULT_IDLE_VISION_UNLOAD_MS = 120_000L`（120 秒）定时器，到期自动调用 `closeSessions()` 释放 ONNX Native 内存（中途重新进入阅读器或启动预汉化则立即取消定时器）。
- **后台整章预汉化**：[`ChapterPretranslateManager`](../app/src/main/java/mihon/feature/translation/data/pretranslate/ChapterPretranslateManager.kt) 暴露 `progress: StateFlow<PretranslateProgress?>` 与 `chapterStates: StateFlow<Map<Long, ChapterPretranslateState>>`（`Idle` / `Queued` / `Running(completedPages, totalPages)` / `Completed`），通过 [`ChapterPretranslateWorker`](../app/src/main/java/mihon/feature/translation/data/pretranslate/ChapterPretranslateWorker.kt)（前台通知 ID `Notifications.ID_TRANSLATION_PROGRESS`，`FOREGROUND_SERVICE_TYPE_DATA_SYNC`）顺序调用 `TranslationCoordinator.translatePageDirect`（与阅读器完全共享双层缓存，已缓存页自动跳过，单页失败记日志跳过不中断整章），入队时自动将该 `mangaId` 加入缓存白名单 `cacheProtectedMangaIds`，完成后以 `"mangaId:chapterId"` 持久化至 `pretranslatedChapterEntries`。

---

## 3. 端侧视觉检测、OCR 与文本分类过滤

### 3.1 模型清单与下载管理（`TranslationModelManager`）

所有模型存储在应用私有目录 `filesDir/translation_models/`（桌面测试台存储在仓库外 `~/.mihon-dev-harness/models/`），下载地址模板为 `$mirrorBaseUrl/$repo/resolve/main/$remoteFileName`（默认镜像 `https://hf-mirror.com`，内置官方源预设 `https://huggingface.co`）：

| `TranslationModelId` | 上游仓库 (`repo`) | 本地文件名 (`localFileName`) | 期望大小 (`expectedBytes`) | 官方 SHA-256 | 角色 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `DETECTOR` | `ogkalu/comic-text-and-bubble-detector` | `detector_int8.onnx` | `43,838,857` B | `b5022ad46416b6fe4f88b0cc082cfd2ff5b1cfc624088c2f19879485493f5913` | RT-DETR INT8 气泡与自由文本检测（M2 必选） |
| `OCR_ENCODER` | `l0wgear/manga-ocr-2025-onnx` | `encoder_model.onnx` | `22,356,885` B | `f87668ae0f62d6f032dac6b213e8c0fea84cd15895ac8cab624cc9a2f49d4a27` | Manga-OCR ViT 视觉编码器（M2 必选） |
| `OCR_DECODER` | `l0wgear/manga-ocr-2025-onnx` | `decoder_model.onnx` | `118,053,454` B | `6b1fb216d542c4b2a4fa5b9d7ae3522081eb85fb959d2cecd28055af956a8a5e` | Manga-OCR 自回归文本解码器（M2 必选） |
| `OCR_VOCAB` | `l0wgear/manga-ocr-2025-onnx` | `vocab.txt` | `24,072` B | `null`（校验 `>= 16` B） | Manga-OCR WordPiece 词表（M2 必选） |
| `LOCAL_LLM_SAKURA_1_5B` | `shing3232/Sakura-1.5B-Qwen2.5-v1.0-GGUF-IMX` | `sakura-1.5b-qwen2.5-v1.0-Q5KS.gguf` | `1,259,173,504` B | `6722487146c594984e4d222cae0b926c9715ffff712afb5f348b603417c01680` | 端侧离线日译中大模型（M3 可选） |

- **大文件防断流续传**：`TranslationBindings.providesTranslationModelManager` 构建独立 `OkHttpClient`，移除 `CloudflareInterceptor`，强制锁定 `Protocol.HTTP_1_1`（规避镜像 CDN 在 1.17 GiB GGUF 下载时的 HTTP/2 流重置），启用 `.part` 临时文件 HTTP `206 Partial Content` `Range` 续传与最多 `MAX_DOWNLOAD_RETRIES = 5` 次指数退避自动重试（`1500ms * attempt`）。
- **校验与热重载**：镜像下载强制比对 SHA-256 后通过 `ATOMIC_MOVE` 原子落盘；SAF 本地手动导入（`OpenDocument`）写入 `.imported` 标记文件（校验魔数与最小体积，允许用户导入自定义量化版本）；模型变更或删除时通过 `registerOnModelChanged` 立即通知视觉引擎与本地 LLM 关闭旧会话，无需重启应用。

### 3.2 文本检测与日漫阅读顺序排序（`OnnxTextDetector` + `DetectorPostProcessor`）

- **XNNPACK 与长条漫纵向分块**：会话初始化优先尝试 `opts.addXnnpack(...)`（失败自动回退 CPU EP 并记录 `ep=xnnpack`/`ep=cpu`）。输入缩放到 `INPUT_SIZE = 640`（`[1, 3, 640, 640]`，`[0, 1]` 浮点 RGB）。当图像 `height > 2000`（`MAX_SINGLE_TILE_HEIGHT`）或 `height > width * 2.2f`（`LONG_STRIP_ASPECT_LIMIT`）时，按 `TILE_OVERLAP_RATIO = 0.20f`（20% 纵向重叠）切分多个分块分别推理。
- **双 Schema 自适应张量解析**：动态探测 `inputNames` / `outputNames`，同时兼容 HuggingFace RT-DETR（`pixel_values -> logits[1,300,3] + pred_boxes[1,300,4]` `cx,cy,w,h` + Sigmoid）与官方导出格式（`images + orig_target_sizes -> labels, boxes, scores`）。
- **类别阈值与包含抑制 NMS**：
  - 忽略类别 `0`（`CLASS_BUBBLE` 外框）；类别 `1`（`CLASS_TEXT_BUBBLE` 气泡内台词）置信度阈值 `DEFAULT_SCORE_THRESHOLD = 0.38f`（`isFreeText = false, isSfx = false`）；类别 `2`（`CLASS_TEXT_FREE` 无框自由文本）采用更严格的 `DEFAULT_FREE_TEXT_SCORE_THRESHOLD = 0.42f`（过滤窗帘竖纹与网点噪点，标记 `isFreeText = true` 及初始候选 `isSfx = true`）。
  - 跨分块合并执行 IoU NMS（`DEFAULT_NMS_IOU_THRESHOLD = 0.45f`）叠加**包含率抑制**（`intersectionArea / candidate.area >= 0.75f`，消除套叠碎片框），剔除宽高 `< 12f` px（`MIN_BOX_SIZE_PX`）的微框，按 `height > width * 1.15f` 设定初始 `isVertical`，最后由 [`MangaReadingOrderSorter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/MangaReadingOrderSorter.kt) 按日漫分镜从上到下聚类行带、行带内从右向左赋予递增 `block.id`。

### 3.3 Manga-OCR、极性反相、二维幻觉门控与投影分段重识别

1. **空白/纯黑边框前置拦截（`MangaOcrPostProcessor.analyzeInkContrast`）**：
   - 文本框外扩 `6%` 边距裁剪并转为 `224x224` 灰度后，在送入 ViT 编码器**之前**仅采样内部 **80% 核心区**（`INNER_CORE_BORDER_RATIO = 0.10f`，避开边缘 10% 邻格白边渗入）：当 `stdDev < 14f`（`MIN_INK_STD_DEV`）、或与均值差 `>= 28f` 的墨迹像素占比 `contrastRatio < 0.015f`、或暗底（`mean < 45f`，`DARK_BG_MEAN_THRESHOLD`）下亮笔画像素（`> 120f`）占比 `brightInkRatio < 0.015f` 时，直接跳过 Encoder/Decoder 返回空串，彻底阻断纯黑分镜边框触发 Manga-OCR 训练集记忆句幻觉。
2. **前置极性自动反相与对比度拉伸（`MangaOcrPostProcessor.normalizeGrayscaleForOcr`）**：
   - 统计全图 256 阶直方图 `p2`、`p98` 及边框加权背景中位数 `bgLum`：
   - **暗底白字**（`bgLum < 110f && p98 - bgLum >= 35f`，如 `#3A3A3A` 深灰底白字人物介绍）：自动反相并线性拉伸 `bgLum..p98 -> 248f..8f`，转换为 Manga-OCR 最擅长的白纸黑字；
   - **低对比度浅底暗字**（`bgLum >= 110f && (p98 - p2) in 20f..175f`）：线性拉伸 `p2..p98 -> 0f..255f`；
   - **常规高对比度白底黑字**：直接原引用返回，零额外内存分配。
3. **自回归解码与复读死循环截断**：
   - 灰度归一化至 `(v / 255f - 0.5f) / 0.5f` 三通道平面张量 `[1, 3, 224, 224]`；解码器从 `BOS_TOKEN_ID = 2` 贪心解码至 `EOS_TOKEN_ID = 3`（上限 `MAX_DECODE_TOKENS = 128`），每步通过数值稳定 Softmax（`argmaxWithSoftmaxProb`）累计生成词平均概率 `avgTokenProb`（写入 `TextBlock.ocrConfidence`），并由 `shouldStopOnRepetition` 实时拦截 `> 6` 个连续相同 Token、连续 4 次 2-gram 或连续 3 次 3-gram 死循环。
4. **二维 `(detScore, avgTokenProb)` 幻觉门控（`MangaOcrPostProcessor.isLikelyHallucination`）**：
   - 气泡内文本（`!isFreeText`）：最低 `avgTokenProb = 0.45f`（`MIN_BUBBLE_TEXT_OCR_PROB`）。
   - 无框自由文本（`isFreeText`）采用三档检测联动门槛：
     - `detScore >= 0.80f`：`avgTokenProb >= 0.65f`（挽救带振假名的真实旁白）；
     - `detScore in 0.65f..<0.80f`：`avgTokenProb >= 0.80f`；
     - `detScore < 0.65f`：`avgTokenProb >= 0.85f`（彻底封死低置信度背景纹理幻觉）。
   - 超长自由文本（`coreLen > 45`）面积与检测分联动门槛：`detScore >= 0.85f && boxArea >= 25_000f` 放宽至 `0.70f`；`detScore >= 0.80f` 为 `0.78f`；`detScore >= 0.75f && boxArea >= 25_000f` 为 `0.80f`；其余维持严格 `0.88f`；同时拦截含 `.com`/`.jp`/`http`/`www` 或 `>= 10` 个混合大小写/斜杠拉丁字母的伪 URL 幻觉。
5. **投影引导横/竖多行分段重识别（[`MangaOcrColumnSplitter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/MangaOcrColumnSplitter.kt)）**：
   - **零开销守门**：普通 1–3 行对话气泡不触发二阶段切分；仅在大尺寸拥挤框（`>= 160x160` 且面积 `>= 36_000`）或多行/多列框（`>= 120x95`、面积 `>= 14_000`、检出 `>= 4` 条行/列带、`rawLen >= 26` 且首轮 `prob < 0.96f`，或首轮被判幻觉但 `detScore >= 0.75f`）时触发。
   - **投影引导轴向判定**：先经 `normalizeGrayscaleForOcr` 统一极性，再同时计算纵向墨迹投影 `colInk[x]` 与横向墨迹投影 `rowInk[y]`（通过 `mergeRubyAndSubBands` 将细窄振假名并入主列防止切碎注音）。若横向检出 `>= 4` 行清晰行缝而纵向 `<= 1` 条列缝（如 `162x150` 近似正方形 6 行横排人物简介），强制按横排自上而下切为 2–3 段并同步修正 `isVertical = false`；反之按竖排从右向左切分。
   - **超高多列竖排二维分段与窄列补白**：当竖排多列框满足 `bands >= 3 && cropH >= 480 && cropH >= cropW * 2.0f`（如 22 字/列的 5 列长旁白）时，先由右至左独立拆出每一单列，再在单列内部字间水平空白处切为上下两段（`inkSpan >= 320`），并在 `extractSliceGrayscale224` 中对高宽比 `> 2.4f`（`MAX_SLICE_ASPECT_RATIO`）的高瘦竖条用该列背景色做左右居中补白，彻底消除 `224x224` 强行拉伸导致的 9 倍扁平形变。

### 3.4 三层拟声词分类、气音原画保留与中文熟肉零消耗跳过

- **三层拟声词与台词重分类（[`SfxTextClassifier.kt`](../app/src/main/java/mihon/feature/translation/data/vision/SfxTextClassifier.kt)）**：
  - **重要原则**：绝不在 OCR 前粗暴丢弃 `text_free`，必须在 OCR 后基于文本语义、几何尺度与置信度重分类：
  - **L1（无框独白/台词晋升）**：`text_free` 若包含任意汉字、或非标点核心字数 `>= 6`、或含句读括号标点（`。`、`、`、`「」` 等，**刻意排除 `!/！/?/？`** 以防 `ゴッ!!` 被误晋升）、或满足「片假名名词 + 平假名语法助词/词尾」（如 `ブラが…`、`スマホは`），或紧邻已确认无框台词（间距 `<= 1.8 * max(w, h)`），自动晋升为台词（`isSfx = false`）。
  - **L2（巨型手绘艺术特效字拦截）**：当 `coreLen <= 5`、`kanjiCount <= 1` 且单字等效尺度 `>= 0.11f * pageWidth`（`text_free`）或 `>= 0.16f * pageWidth`（`text_bubble`）时，强制锁定为 `isSfx = true`。
  - **L3（爆炸锯齿框扭曲特效字拦截）**：即便检测为 `text_bubble`，当 `ocrConfidence < 0.78f`、0 汉字且 `coreLen <= 5` 时，同样判定为手绘拟声词 `isSfx = true`。
  - **纯符号跳过与单字/叠字气音保留**：纯标点符号框（`isPurePunctuationOrSymbol`，如独立 `…`、`！？`、`♡`）直接跳过不送翻不擦除；开启 `preserveShortVocals`（默认 `true`）时，`isShortVocalizationOrRepeatedSound` 对单假名气音（`んっ`、`あっ`）、连续叠音（`うううう`）、短促喘息（`はぁ`、`ふぅ`）及二字叠词（`はぁはぁ`、`どきどき`）直接保留原画笔触，同时通过 `REAL_WORD_EXCLUSIONS`（`いい`、`はい`、`なに`、`うそ`、`いや`、`だめ`、`すき` 等）严格保护真实短台词。
- **中文熟肉页与汉化尾页自动跳过（[`ChineseContentDetector.kt`](../app/src/main/java/mihon/feature/translation/data/vision/ChineseContentDetector.kt)）**：
  - 统计汉字、平假名、片假名（排除长音符 `ー` 以防中文「一」误判为假名）、严选纯中文特征字 `CHINESE_MARKER_CHARS`（剔除「的了会真太都看去要能想」等中日共用汉字）及高频双字词/汉化组术语 `CHINESE_PHRASES`（如 `什么`、`没有`、`汉化`、`嵌字`、`图源`、`禁止转载`）。
  - 整页满足 `analyzePage(blocks).isChinese` 三条准则之一时直接标记为 `NoText` 并缓存 `engineUsed = "skip-zh"`（0 API 调用、原画零改动；短日文汉字标题如「生徒会長」绝不误跳）；非熟肉页中混入的单块汉化水印/招募框则由 `isChineseBlock` 单独剔除。用户手动点击「重译本页」（`bypassCache = true`）可强制绕过此跳过逻辑。

---

## 4. 云端翻译协议、混合防风控路由与本地大模型

### 4.1 共享纯 JVM 云端协议（`CloudTranslationProtocol` + `OpenAiCompatibleTranslator`）

[`CloudTranslationProtocol.kt`](../app/src/main/java/mihon/feature/translation/data/translator/CloudTranslationProtocol.kt) 被 Android 端 [`OpenAiCompatibleTranslator.kt`](../app/src/main/java/mihon/feature/translation/data/translator/OpenAiCompatibleTranslator.kt) 与桌面测试台 `DesktopCloudClient.kt` **100% 共享**：

- **DeepSeek 思考链智能关闭**：`resolveThinkingConfig` 检测当请求域名为 `api.deepseek.com`（或 `*.deepseek.com`）且模型名不含 `"reasoner"` 时，在请求根 JSON 注入 `"thinking": {"type": "disabled"}`（避免 `deepseek-flash` / `deepseek-v4` 默认开启隐藏思维链导致输出 Token 暴增 10 倍以上）；其余网关字段为 `null` 并通过 `encodeDefaults = false` 完全省略，兼容严格校验未知字段的 OpenAI 代理。
- **OCR 容错提示词与中文空串直通**：系统提示词明确告知输入源自漫画自动 OCR，要求结合全页所有文本块、前页对话 `previous_pages_context` 与术语表 `glossary` 推断形近字误识（如 `タ/夕`、`味/妹`、`例/姉`）、统一全页角色姓氏人名、省略汉字后的日文假名注音括号，且禁止在原文无省略号时输出占位 `'……'`；若某输入块本身已是简繁中文则返回 `""`（协调器保持原图不重绘）。
- **JSON 自愈解析器**：`extractTranslationMap` 先用感知字符串状态的括号平衡扫描跳过模型偶发包裹的前后说明文字提取最外层 `{...}` / `[...]`，若严格反序列化失败则调用 `repairUnescapedInnerQuotes` 自动转义译文字符串内部未转义的 ASCII 双引号 `"`；彻底失败时在 `ParseError` 中附带短原始输出片段便于即时定位。
- **瞬时故障单次自动重试与友好错误分类**：`translatePage` 对 `IOException` 及 HTTP `502`/`503`/`504` 自动延迟 `600ms` 重试 1 次，对 HTTP `429` 延迟 `1200ms` 重试 1 次；对 `400`/`401`/`402`/`403`/`404` 及内容过滤绝不盲目重试，并由 `classifyHttpError` 映射为精准提示（`401/403` 密钥无效、`402` 余额不足、`404` 模型或地址错误、`429` 触发限流）。
- **辅助能力**：`fetchAvailableModels`（`GET {baseUrl}/models` 自动归一化 `/v1`、`/chat/completions` 或裸域名）驱动设置页模型选择器；`extractMangaGlossary` 结合漫画标题、简介（截断至 `1200` 字）与缓存中最多 `30` 条已译样本句，一键提炼最多 `20` 组角色名与专有名词供用户审阅保存。

### 4.2 二分拆泡防风控混合路由与熔断器（`FallbackTranslator`）

当 `engineMode == CLOUD_WITH_LOCAL_FALLBACK` 且整页批量云端请求返回 `TranslationFailure.ContentFiltered` 时，[`FallbackTranslator.kt`](../app/src/main/java/mihon/feature/translation/data/translator/FallbackTranslator.kt) 根据 `ContentFilterFallbackStrategy` 执行路由：

- **`WHOLE_PAGE_LOCAL`**（或单页仅 `<= 1` 个文本块）：直接将整页交由本地 `Sakura-1.5B` 翻译。
- **`SMART_SPLIT_HYBRID`（默认）**：将文本块集合对半拆分为 `left` / `right` 两半分别重试云端：
  - **防浪费双侧熔断器（Circuit Breaker）**：若**左右两半同时**返回 `ContentFiltered`（说明该页密集分布受限词或上游网关按整会话风控），**立即停止继续递归二分**，将该子集整体转交本地模型，杜绝无效 API 重试浪费。
  - **单侧精准隔离**：若一半通过、另一半被过滤，则保留通过侧的高质量云端译文，仅对受限侧继续递归二分（最大深度 `MAX_SPLIT_DEPTH = 3`，叶子块数下限 `MIN_LEAF_SUBSET_SIZE = 2`），最终仅将定位出的 1–2 个敏感气泡交由本地 `Sakura-1.5B` 补齐，合并标记为 `"<cloudModel> + Sakura-1.5B"`（若本地模型未安装，亦优雅保留已成功的云端正常气泡译文而非整页报错）。

### 4.3 零闲置内存端侧大模型（`LocalLlamaTranslator` + `SakuraPromptBuilder`）

- [`LocalLlamaTranslator.kt`](../app/src/main/java/mihon/feature/translation/data/translator/LocalLlamaTranslator.kt) 封装 `io.github.ljcamargo:llamacpp-kotlin:0.5.3`（`org.nehuatl.llamacpp.LlamaContext`），平时驻留内存严格为 **0 MB**。
- 首次触发本地翻译或兜底时，校验 GGUF 文件魔数并通过 `ParcelFileDescriptor.detachFd()` 以 `use_mmap = true`、`n_ctx = 2048`、`threads = min(4, availableProcessors)` 懒加载模型（捕获 `UnsatisfiedLinkError` 安全降级为 `LocalModelUnavailable`）；支持流式 Token 回调中响应协程取消立即调用 `stopCompletion()`。
- 每次调用结束后重置 `DEFAULT_IDLE_UNLOAD_TIMEOUT = 60.seconds` 空闲计时器，60 秒无新请求自动 `release()` 卸载释放百兆/GB 级物理内存；模型重新导入或删除时立即同步卸载。
- [`SakuraPromptBuilder.kt`](../app/src/main/java/mihon/feature/translation/data/translator/SakuraPromptBuilder.kt) 构造 Sakura-1.5B 原生 ChatML 模板（注入命中的术语表条目，单块逐句翻译，停止词 `<|im_end|>`，`temperature = 0.1, top_p = 0.3`）。

---

## 5. 像素级图像修补、直排排版与可变字体引擎

### 5.1 双模式自适应像素修补（`TypesetterInpainter`）

纯 JVM 像素引擎 [`TypesetterInpainter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/TypesetterInpainter.kt) 直接在局部 `ROI`（文本框外扩约 `10%`）的 `IntArray` 上工作，按框类型与底层图像统计自动分流三种渲染模式：

1. **Mode A — 封闭气泡边缘感知填充（`BUBBLE_INTERIOR_FILL`）**：
   - 仅在 `!block.isFreeText` 时尝试：严格从文本框**中心 60% 核心区**统计主导背景色 `bgColor`（含小气泡粗黑字防误判保护），从核心区最大连通种子发起 4-邻域泛洪得到 `interiorBgMask`（色差容差 `38`，遇黑色气泡边框线立即停住）。
   - 再从 `ROI` 四条外边界对 `!interiorBgMask` 发起 8-邻域外部泛洪得到 `exteriorMask`（覆盖气泡外背景画稿与闭合黑线边框，但永远无法穿透闭合黑线进入内部日文字形空洞）。
   - 取 `safeInterior = !exteriorMask`，对紧邻深色外部像素的边界向内腐蚀 `1px` 并裁剪至 `rect`（最多外扩 `<= 2%`），**仅用 `bgColor` 填平 `safeInterior`**（气泡弧形黑线边框保留率 **100%**），同时将中文排版框自动向内收紧至 `safeInterior` 安全包络（下限 `>= 68%` 原框宽高）使译文自然居中于椭圆气泡内。
   - **安全回退**：若检验发现背景覆盖率不足、方差偏高、存在明显半色调网点颗粒（`looksLikeHalftoneScreentone`）或未闭合灰底渐变，自动无损回退至 **Mode B**。
2. **Mode B — 浮字 / 网点 / 衣纹笔画级扩散修补（`STROKE_MASK_INPAINT`）**：
   - 适用于所有 `block.isFreeText` 无框文本以及 Mode A 回退的网点/插画背景，**绝不绘制突兀的大块纯色或半透明矩形遮罩**。
   - 利用亮度积分图 `buildLuminanceIntegral` 快速计算局部背景均值，先由 `detectStructuralPanelBorders` 锁定贯穿 `ROI` 边缘的直线分镜框加以保护，再分割暗笔画或暗景亮笔画连通域，吸收外围反色描边光晕（`absorbAdjacentHalo`）以及双向抗锯齿边缘灰阶（暗景 `absorbBrightStrokeFringesOnDarkBg` / 亮白纸底 `absorbDarkStrokeFringesOnBrightBg`），膨胀 `2..4px` 后通过波前初始化 + Dirichlet 调和边界扩散（`diffuseMaskedPixels`）从掩膜外围真实像素平滑修补笔画空洞，使网点与衣服纹理自然延续。
   - 根据修补后局部平均亮度自适应选取深墨色 `#181818` 或亮白墨色 `#F5F5F5` 及高对比细描边，仅在极高方差杂乱背景（如深色头发/眼睛交界）紧贴实际文字包络叠加柔和羽化辉光。
3. **Mode C — 仅描边浮字不擦除（`NO_ERASE_OUTLINE_ONLY`）**：
   - 当 `sfxMode == FLOATING_OUTLINE_NO_ERASE` 且 `block.isSfx` 时，完全保留底层手绘原画笔触，直接叠绘带描边的译文。

### 5.2 直排中文排版、90° 标点旋转与纵中横（`TypesetterLayout` + `CanvasTypesetter`）

- **二分法自适应字号与禁则处理**：[`TypesetterLayout.kt`](../app/src/main/java/mihon/feature/translation/data/vision/TypesetterLayout.kt) 在 `[10f, 160f]` px 区间二分搜索能完整容纳于排版框内的最大舒适字号，乘以用户 `fontScale`（`0.7f..1.5f`），并执行行首/列首禁则（`CLOSING_PUNCTUATION` 禁止出现在新行/新列首位）。
- **跨字体可靠的直排标点 90° 旋转**：鉴于大量 Android 系统字体与模拟器缺失或未对齐 Unicode 竖排标点字形，[`CanvasTypesetter.kt`](../app/src/main/java/mihon/feature/translation/data/vision/CanvasTypesetter.kt) 对 `ROTATABLE_VERTICAL_PUNCTUATION`（`…`、`⋯`、`—`、`–`、`―`、`~`、`～`、`〜`、`ー` 及各类圆/方/书名/引号括号）统一通过 `canvas.translate(cx, cy) + canvas.rotate(90f)` 按真实墨迹包围盒居中绘制；连续 `……` 与 `——` 自动收紧步进（`0.78f` / `0.72f`）使其连贯不断裂，直排句读号 `，`/`。`/`、` 向字格右上方偏移并收紧步进（`0.85f`）。
- **竖排纵中横（Tate-Chu-Yoko）**：直排文本流自动识别双字符感叹疑问组合（`！？`、`？！`、`！！`、`？？` 等，缩放 `0.84x`）以及独立的两位半角数字或大写缩写（如 `18`、`35`、`OK`、`NG`，缩放 `0.82x`），在单个竖排字格内水平并排居中渲染。

### 5.3 自定义字体导入与可变字体 SFNT `fvar` 字重钳制（`TranslationFontManager`）

- [`TranslationFontManager.kt`](../app/src/main/java/mihon/feature/translation/data/font/TranslationFontManager.kt) 支持通过 SAF 导入最高 **160 MB**（`MAX_FONT_FILE_BYTES`，兼容大型泛中日韩可变字体与 `.ttc` 合集）的 `.ttf` / `.otf` / `.ttc` 文件至 `filesDir/translation_fonts/`，严格校验 SFNT 魔数（`0x00010000`、`OTTO`、`true`、`typ1`、`ttcf`）。
- **可变字体防极细问题**：许多开源 CJK 可变字体（如 `ResourceHanRoundedCN-VF.otf`）的 `fvar` 默认字重落在 `Light/ExtraLight (200..300)`，在缩小后的漫画气泡中笔画过细发虚。`TranslationFontManager` 内置纯二进制 SFNT / TTC `fvar` 表解析器，精准读取 `wght` 轴 `[minValue, defaultValue, maxValue]`，通过 `Typeface.Builder(file).setFontVariationSettings("'wght' $clampedWeight")` 自动将可变字体锁定在 **`DEFAULT_VARIABLE_FONT_WEIGHT = 500f`**（清晰饱满的 Medium 中黑漫画嵌字字重），非可变字体则无缝回退至常规加载。
- 字体文件名哈希参与 `renderFingerprint`，更换或重置字体无需重跑 OCR 或消耗任何云端 Token，翻页即从 `meta` 缓存秒级重新嵌字。

---

## 6. 双层缓存治理、可观测性、发布兼容与桌面测试台

### 6.1 双层 TTL 磁盘缓存与写入快速预检（`TranslationCache`）

[`TranslationCache.kt`](../app/src/main/java/mihon/feature/translation/data/TranslationCache.kt) 与原图缓存 `ChapterCache` 及离线下载 `DownloadManager` **物理隔离**：

- **Layer 1 — `meta` 层**（`cacheDir/translation_cache/meta`，默认 TTL **30 天**）：以 `"$imageHash|$configFingerprint"` 为键存储 JSON 序列化的 `PageTranslationMeta`（含框坐标、OCR 原文、分类标记与译文）。
- **Layer 2 — `rendered` 层**（`cacheDir/translation_cache/rendered`，默认 TTL **14 天**）：以 `"$imageHash|$configFingerprint|$renderFingerprint"` 为键存储 **WebP 有损质量 `88`**（`RENDERED_WEBP_QUALITY = 88`，相比无损单页体积缩减约 80%）的嵌字成图。
- **缓存版本号契约**：
  - `CONFIG_CACHE_VERSION = "v12"`：当检测、OCR、分类过滤或翻译提示词/解析完整性逻辑变更影响 `PageTranslationMeta` 内容时递增；
  - `RENDER_CACHE_VERSION = "v7"`：仅当抹字修补、排版布局或字体绘制变更时递增（旧 `v12` `meta` 缓存直接免费重绘成 `v7` 译图，**0 API Token 开销**）。
- **清单追踪、写入免扫盘快速预检与白名单治理**：
  - `noBackupFilesDir/translation_cache/cache_manifest.json` 在 `manifestMutex` 保护下记录每个缓存键的 `{mangaId, sizeBytes, lastAccessMs, layer}`（延迟 2 秒合并落盘）。
  - **写后免扫盘预检（PR #1 优化）**：每次译图落盘调用 `enforceSizeLimit(maxBytes, afterWrite = true)` 时，先在内存中检查 `manifestFitsWithinLimitLocked(maxBytes)` —— 因为磁盘上缺失或过期文件只会令真实占用更小，只要账面总字节数未超限即直接 O(1) 返回，跳过全目录磁盘对账扫描；仅在账面超限或显式整理时才执行对账，并按 `lastAccessMs` 从旧到新（同时间戳优先淘汰体积更大的 `RENDERED` 层）LRU 驱逐非白名单条目至上限的 **80%**（`LRU_TARGET_RATIO = 0.80`）。
  - 支持容量上限（`0` 不限 / `100` / `250` / `500` 默认 / `1024` / `2048` MB）、退出阅读器自动清理当前书 / 切书自动清理其他书策略、`cacheProtectedMangaIds` 作品白名单，以及设置页「仅删除翻译结果」与「同时删除翻译结果和在线章节原图缓存（绝不触碰离线下载章节）」解耦清理弹窗；缓存被驱逐时同步重置对应作品的 `pretranslatedChapterEntries` 完成徽章。

### 6.2 生产级可观测性与单页日志一键复制（`TranslationDebugLogger`）

- [`TranslationDebugLogger.kt`](../app/src/main/java/mihon/feature/translation/data/debug/TranslationDebugLogger.kt) 在 Debug 与正式 Release 构建中均采用**显式开关机制**（`debugLogEnabled` 与 `debugLogOverlayEnabled` 默认均为 `false`，关闭时 `isActive == false` 零字符串拼接、零磁盘开销）。
- **协程上下文精准页码染色**：通过 `ThreadLocal<Int?>` 配合 `asContextElement` 提供 `withPageContext(pageNumber) { ... }`，包裹主翻译协程与并发推测预取协程，确保高并发下每一条 `[DETECT]` / `[OCR]` / `[ROUTER]` / `[CLOUD]` / `[LOCAL_LLM]` / `[TYPESET]` / `[CACHE]` 日志都精确携带所属的 `[P{n}]` 页码标签。
- **强制密钥脱敏与单页快照提取**：所有日志在进入 400 条内存环形缓冲区或通过 `Dispatchers.IO.limitedParallelism(1)` 写入 `translation-debug-YYYY-MM-DD.log`（支持 SAF 自定义目录或默认 `getExternalFilesDir("translation_logs")`）之前，均强制经过 `redactSecrets` 抹除 `Bearer ...`、`sk-...` 及当前配置的 API Key。阅读器调试浮窗与快捷操作栏提供一键复制当前页日志按钮（`formatEntriesForPage` 自动截取当前阅读会话中该页码的全部日志并附带版本号与会话头，若该页尚无独立条目则智能回退至当前会话最近 40 条日志）。

### 6.3 发布混淆、插件兼容、四段式版本号更新与桌面测试台

- **R8 / ProGuard 保活（[`app/proguard-rules.pro`](../app/proguard-rules.pro)）**：保留 `mihon.feature.translation.**$$serializer`、`Companion` 与 `serializer(...)` 以防 Release 包混淆导致缓存/协议 JSON 序列化崩溃，并保留 `ai.onnxruntime.**` 与 `org.nehuatl.llamacpp.**` JNI 反射入口。
- **图源插件 `1.4` + `1.6` 双代兼容（[`ExtensionLoader.kt`](../app/src/main/java/eu/kanade/tachiyomi/extension/util/ExtensionLoader.kt)）**：`SUPPORTED_LIB_VERSIONS = listOf(1.4, 1.6)`，同时恢复旧版 `Tachiyomi: ` 应用名回退、`tachiyomi.extension.nsfw` 18+ 标记解析与 `versionName` 库版本推断（由 `ExtensionLoaderCompatTest` 守护）。
- **应用内更新检查与四段式版本号约束（[`AppUpdateChecker.kt`](../app/src/main/java/eu/kanade/tachiyomi/data/updater/AppUpdateChecker.kt) + [`GetApplicationRelease.kt`](../domain/src/main/java/tachiyomi/domain/release/interactor/GetApplicationRelease.kt)）**：`GITHUB_REPO` 指向 `"ninatan777/mihon-builtin-translator"`。注意 `GetApplicationRelease.isNewVersion` 将 `versionName` 与 GitHub Release `tag_name` 按 `"."` 拆分为整数列表并按 `oldSemVer.forEachIndexed` 逐位比对 `newSemVer[index] > i`，因此**当前采用四段式版本号（如 `0.21.3.4` / Tag `v0.21.3.4`）后，后续正式 Release Tag 必须继续保持至少四段数字（如 `v0.21.3.5` 或 `v0.21.4.0`）且高位单调不降**，严禁回退为三段 Tag（如 `v0.21.4`），否则旧客户端检查更新时访问 `newSemVer[3]` 会越界异常。
- **独立桌面端测试台（[`tools/translation-harness/`](../tools/translation-harness/README.md)）**：拥有独立 `settings.gradle.kts`（不侵入根工程 Gradle 配置），通过 `sourceSets` 直接挂载 `app/src/main/java/mihon/feature/translation/` 下的纯 JVM 生产文件，配合桌面版 `onnxruntime:1.32.0` 与 AWT `Graphics2D` 在 5 秒内生成 `_translated.png`、`_compare.png` 与 `_report.txt`，与 `:app` 模块 **22 个测试套件共 150 项 JUnit 5 单元测试**共同构成快速回归防线。

---

## 7. 后续开放优化方向

欢迎社区开发者基于 `dev` 分支围绕以下工程方向展开探索与提交 PR（提交前请阅读 [`CONTRIBUTING.md`](../CONTRIBUTING.md)）：

1. **ARM64 端侧 OCR 自回归解码提速与 KV-Cache 复用**
   - 当前 `OnnxMangaOcrEngine` 与 `DesktopVisionPipeline` 在解码步中传入 `use_cache_branch = false` 全序列重算解码步。可进一步对接 `decoder_with_past` / `past_key_values` KV-Cache 分支，或引入 INT8 / FP16 量化解码器与线程亲和调优，降低多气泡页在中低端 ARM64 手机上的端侧 OCR 耗时。
2. **重描边 CG 艺术字字芯提取与复杂多列切分增强**
   - 部分同人 CG 或彩页对话框外文字带有极厚的多层彩色/黑色描边、渐变填充或斜向排版，导致投影波谷不明显或反相后笔画粘连。可在 `MangaOcrPostProcessor` / `MangaOcrColumnSplitter` 中引入基于连通域形态学骨架或距离变换的字芯提取预处理。
3. **阅读器状态胶囊点击插队优先调度与进度细化**
   - 支持在多页预取或慢速模型加载期间点击状态胶囊查看当前队列详情，或对当前停留页触发更高优先级的抢占式重调度。
4. **多字重自适应与台词 / 旁白 / 手写体多字体分级渲染**
   - 基于文本框视觉特征（常规椭圆气泡、方形旁白框、气泡外手写小字吐槽、爆炸吼叫框）支持分别绑定主对话字体、手写副字体或动态调整可变字体 `wght` 字重（如吼叫框自动切至 `wght 700` Bold、旁白小字切至 `wght 450`）。
5. **全彩条漫（Webtoon）渐变背景纹理修补与超长图分块内存削峰**
   - 针对韩漫/全彩条漫中的大面积线性/径向色彩渐变背景，进一步增强 `TypesetterInpainter` 的低频色彩梯度拟合能力；并对超高分辨率长条图探索局部 Region 解码 + 原位分块合成以进一步压低峰值 Bitmap 内存。
6. **多语种生肉源扩展（英语 EN / 韩语 KR）**
   - 当前视觉检测器已具备跨语种气泡/文本定位能力，后续可扩展按图源语言（`en` / `ko`）动态切换英文/韩文专用端侧 OCR 识别模型（如 PP-OCRv4 / Manga-OCR 多语种变体）并复用现有的云端/本地翻译与无痕嵌字管线。
