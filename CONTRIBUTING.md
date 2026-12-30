# 贡献指南 / Contributing Guide

感谢你关注并参与 **Mihon 译 (`ninatan777/mihon-builtin-translator`)** 的开发！在动手编写代码或提交 Pull Request 之前，请仔细阅读本指南及 [`AGENTS.md`](./AGENTS.md)、[`docs/TRANSLATION_ARCHITECTURE.md`](./docs/TRANSLATION_ARCHITECTURE.md)。

---

## 1. 分支模型与 Pull Request 目标规范（必读）

本仓库采用 **`main`（稳定发布）+ `dev`（日常集成）** 双分支模型：

1. **Fork 本仓库**：在 GitHub 上 Fork `ninatan777/mihon-builtin-translator`。
2. **基于 `dev` 创建工作分支**：
   ```bash
   git fetch origin dev
   git checkout -b feat/your-concise-topic origin/dev
   ```
3. **PR 严格指向本仓库 `dev` 分支**：
   - 所有功能开发、算法调优、性能优化、测试补充与文档改进的 Pull Request **必须且只能提交至 `ninatan777/mihon-builtin-translator` 的 `dev` 分支**。
   - **切勿**向本仓库的 `main` 分支直接提交日常 PR（`main` 仅用于维护者合入经过完整回归验证的正式签名版本，如 `v0.21.3.4`）。
   - **切勿**将本分支特有的内置翻译代码误提交至上游 [`mihonapp/mihon`](https://github.com/mihonapp/mihon)。

---

## 2. 本地开发环境与强制提交前校验

### 环境要求

- **JDK 21**（与项目 Gradle 工具链及桌面端测试台保持一致）
- **Android SDK**（配置 `ANDROID_HOME`，目标最低系统 `minSdk = 26`）
- 真机或模拟器（涉及阅读器 UI 或交互行为变更时，必须在真机或模拟器上走通所触及的全部路径与边界场景）

### 提交前必跑检查（零警告门禁）

在创建 Commit 之前，**必须**在仓库根目录运行并通过以下全部检查：

```bash
./gradlew spotlessApply
./gradlew check
```

- `./gradlew check` 会依次执行 Spotless / ktlint 代码格式校验、Android Lint 静态分析、全部模块单元测试（当前 `:app` 模块包含 **22 个测试套件共 150 项单元测试**）以及数据库迁移校验。
- **严禁跳过或禁用任何检查，严禁新增编译器警告或 Lint 警告**：由于 Android Lint 警告默认不会令构建直接失败，修改代码后请主动检查 `app/build/reports/lint-results-debug.sarif`（或同目录 `.html` 报告），从根源修复警告而非随意添加 `@Suppress`。
- **禁止修改 `gradle/` 目录或根工程 `settings.gradle.kts`**（除非维护者在 Issue 中明确要求升级依赖）。

---

## 3. 纯 JVM 算法分层与桌面测试台基准验证

为了保持数秒级的迭代速度与高可测性：

- **核心算法保持纯 JVM 实现**：检测后处理（`DetectorPostProcessor`）、OCR 解码与门控（`MangaOcrPostProcessor`）、投影分段（`MangaOcrColumnSplitter`）、拟声词与熟肉识别（`SfxTextClassifier`、`ChineseContentDetector`）、云端协议与 JSON 解析（`CloudTranslationProtocol`）、像素修补与排版计算（`TypesetterInpainter`、`TypesetterLayout`）均应保持不依赖 Android Framework `Bitmap`/`Canvas` 的纯 JVM 实现，并配备对应的 JUnit 5 单元测试。
- **视觉/OCR/嵌字改动请附桌面测试台实测对比**：修改识别、过滤、提示词或抹字排版逻辑时，请使用 [`tools/translation-harness/run.ps1`](./tools/translation-harness/README.md) 在真实样张上验证前后 `_compare.png` 与 `_report.txt`（各阶段耗时、Token 消耗、`det`/`ocr` 置信度与视觉擦除质量），同时确认桌面测试台本身零警告编译通过：
  ```powershell
  .\gradlew.bat -p tools\translation-harness compileKotlin
  ```
- **工作区洁净铁律**：绝不向 Git 提交任何 API Key、`keystore.properties`、`local.properties`、`.onnx`/`.gguf` 模型权重文件或测试台输出图片。

---

## 4. 双层缓存版本号递增规则

[`TranslationPreferences.kt`](./app/src/main/java/mihon/feature/translation/data/TranslationPreferences.kt) 通过两个独立版本常量控制双层磁盘缓存自动失效，修改算法时请严格按影响范围递增：

- **`CONFIG_CACHE_VERSION`（当前 `"v12"`）**：当文本检测阈值、OCR 预处理/门控、多列切分、拟声词/熟肉过滤规则或翻译提示词/完整性校验发生变化，导致旧的 `PageTranslationMeta`（框集合、原文或译文）需要重新生成时递增。
- **`RENDER_CACHE_VERSION`（当前 `"v7"`）**：**仅当** `TypesetterInpainter` 抹字修补、`TypesetterLayout` 排版字号/标点旋转/纵中横或 `CanvasTypesetter` 绘制像素发生变化，而 `PageTranslationMeta` 本身无需重跑 OCR 与 LLM 时递增（这样用户升级后可直接从已缓存的 `meta` 零 Token 免费重绘新译图）。

---

## 5. 多语言本地化规范（`base` + `zh-rCN`）

- 翻译功能新增或修改的**每一处用户可见文本**（设置项、对话框、阅读器胶囊提示、错误文案、Toast 等）严禁在 Kotlin 代码中硬编码英文或中文，必须放入 `MR.strings` 并**同时维护以下两份资源文件**：
  1. 英文基准文案：[`i18n/src/commonMain/moko-resources/base/strings.xml`](./i18n/src/commonMain/moko-resources/base/strings.xml)
  2. 简体中文翻译：[`i18n/src/commonMain/moko-resources/zh-rCN/strings.xml`](./i18n/src/commonMain/moko-resources/zh-rCN/strings.xml)
- **切勿手动编辑其他语种的 Weblate 本地化文件**。

---

## 6. 代码风格、提交规范与 AI 贡献披露（`AGENTS.md`）

本仓库严格执行 [`AGENTS.md`](./AGENTS.md) 中的工程与协作准则：

- **代码与架构**：遵循现有分层（UI 通过 Interactor 的 `Flow` 派生状态，不直接跨层访问数据库或 Repository；不在新代码中使用仅用于兼容 `source-api` 的 Injekt 或 RxJava；耗时磁盘/网络/推理工作放入协程，严禁 `runBlocking` 或 `GlobalScope`）。拒绝过度工程化与无实际调用者的投机性抽象，仅对非显而易见的「为什么（约束、权衡、规避方案）」编写简短注释。
- **单一职责提交**：每个 Commit 仅聚焦一件事且独立可编译；提交标题采用简短英文祈使句（不超过 72 个字符，例如 `Skip redundant file checks after translation cache writes`）；用户可感知的变更请在 [`CHANGELOG.md`](./CHANGELOG.md) 中用平实易懂的语言补充记录。
- **尊重前人署名**：当你的提交是在他人已有代码或方案基础上改进（如性能优化或缺陷修复）时，请按 [`AGENTS.md`](./AGENTS.md) 在正文中说明来源，保留原作者或通过 `Co-authored-by` 完整致谢。
- **诚实披露 AI 参与（AI Disclosure）**：
  - 我们欢迎真正理解代码、经过严谨测试验证的高质量贡献（包括合理使用 AI 辅助或主导完成的变更），但**拒绝只为刷贡献数而不理解、不测试代码的敷衍提交，也严禁隐藏或伪造 AI 参与署名**。
  - 请按 [`AGENTS.md`](./AGENTS.md) 中「成因（Cause）、方案（Approach）、设计（Design）、正确性（Correctness）」四要素如实判定提交属于 **AI-assisted**（用户提供核心成因或方案并全程把控，用户作为 Author）还是 **AI-led**（代理独立主导方案与实现，使用代理名与 noreply 邮箱作为 `--author`，并将负责把关的提交者列为 `Co-authored-by`），并在 PR 描述中简明说明测试验证过程。

---

## English Quick Summary for Contributors

1. **Target `dev` Only**: Fork `ninatan777/mihon-builtin-translator`, branch off **`dev`**, and open all Pull Requests strictly against **`ninatan777/mihon-builtin-translator` branch `dev`** (never against `main` or upstream `mihonapp/mihon`).
2. **Verify Offline / Locally with JDK 21**: Run `./gradlew spotlessApply` and `./gradlew check` (**150/150** `:app` unit tests passing, **0** compiler warnings, **0** new Lint warnings). Do not edit `gradle/`.
3. **Pure-JVM Tests & Desktop Harness**: Keep vision, protocol, and typesetting algorithms in pure-JVM classes with JUnit 5 tests, and verify OCR/typesetting changes with `.\tools\translation-harness\run.ps1`.
4. **Cache Versions & i18n**: Bump `CONFIG_CACHE_VERSION` (`v12`) for OCR/filter/prompt changes or `RENDER_CACHE_VERSION` (`v7`) for pixel/layout-only changes; localize all new translation UI strings in both `base/strings.xml` and `zh-rCN/strings.xml`.
5. **Follow [`AGENTS.md`](./AGENTS.md)**: Keep commits focused, test everything you touch, credit prior authors when improving existing work, and apply transparent AI disclosure (`AI-assisted` vs. `AI-led` authorship & `Co-authored-by` trailers).
