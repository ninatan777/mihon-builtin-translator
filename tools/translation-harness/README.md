# Mihon Desktop Translation Harness (`tools/translation-harness`)

独立的桌面端（Windows / macOS / Linux，JDK 21）漫画翻译端到端调试工具，**无需打包 APK 或启动安卓模拟器**，在数秒内直接对本地漫画原图运行与 Android 正式包**完全共享同一份纯 JVM 核心源码**的全流程检测、OCR、过滤、DeepSeek 云端翻译与智能擦除嵌字。

---

## 共享生产代码（零拷贝同步演进）

本工具通过独立 Gradle 工程（不侵入根工程 `settings.gradle.kts` 与 `gradle/`）直接挂载 `app/src/main/java/mihon/feature/translation/` 下的纯 JVM 生产实现：
- **检测后处理与阅读顺序**：`DetectorPostProcessor`、`MangaReadingOrderSorter`
- **OCR 解码、空白框拦截、2D 幻觉门控与多列切分重识别**：`MangaOcrPostProcessor`、`MangaOcrColumnSplitter`
- **拟声词 / 气音 / 汉化熟肉自动跳过**：`SfxTextClassifier`、`ChineseContentDetector`
- **云端提示词、DeepSeek `thinking=disabled` 与 JSON 解析**：`CloudTranslationProtocol`
- **气泡边缘感知擦除、浮字笔画级修补与竖排纵中横排版**：`TypesetterInpainter`、`TypesetterLayout`

---

## 快速开始（Windows PowerShell）

### 1. 首次下载 184 MB 视觉模型（缓存在仓库外的 `~/.mihon-dev-harness/models/`）
```powershell
.\tools\translation-harness\run.ps1 --download-models
```
> 可通过 `--models-dir <路径>` 或环境变量 `MIHON_HARNESS_MODELS_DIR` 自定义模型目录，绝不污染 Git 工作区。

### 2. 端到端全流程测试（`--mode full`）
确保系统环境变量或当前终端已配置 `DEEPSEEK_API_KEY`（脚本会自动兼容处理 Windows 用户环境变量名首尾误带空格的情况，且全程绝不打印密钥内容）：
```powershell
.\tools\translation-harness\run.ps1 `
    --input "D:\samples\page01.jpg" `
    --out-dir "C:\Users\90950\.mihon-dev-harness\smoke-out" `
    --mode full
```

### 3. 仅测试本地检测 + OCR + 分类过滤（无需 API Key，`--mode ocr-only`）
```powershell
.\tools\translation-harness\run.ps1 `
    --input "D:\samples\page01.jpg" `
    --out-dir "C:\Users\90950\.mihon-dev-harness\ocr-out" `
    --mode ocr-only
```

---

## 输出产物（每张输入图片生成 3 个文件）

- `<name>_translated.png`：嵌字完成后的高清译图（`ocr-only` 模式下为带编号与类别颜色标注的检测框预览图）
- `<name>_compare.png`：**左原图 / 右译图**并排对比长图，便于一眼核验擦除边缘、字号与纵中横排版
- `<name>_report.txt`：完整诊断报告（各阶段毫秒耗时、Token 用量、分类计数，以及每个文本框的坐标、`det`/`ocr` 置信度、日文原文、中文译文与修补模式）
