<div align="center">

<img src="./.github/assets/logo.png" alt="Mihon Translator logo" title="Mihon Translator" width="80"/>

# Mihon 译 · Mihon Built-in Translator

**基于 [Mihon](https://github.com/mihonapp/mihon) 构建的 Android 漫画阅读器分支，原生内置端侧 ONNX 视觉检测/OCR 与实时 AI 翻译嵌字引擎**

[![Release](https://img.shields.io/badge/Release-v0.21.3.4-0877d2?logo=github)](https://github.com/ninatan777/mihon-builtin-translator/releases/tag/v0.21.3.4)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache%202.0-0877d2)](./LICENSE)
[![Platform](https://img.shields.io/badge/Android%208.0%2B-Kotlin%202.5%20%7C%20JDK%2021-3DDC84?logo=android&logoColor=white)](./app/build.gradle.kts)
[![Upstream](https://img.shields.io/badge/Upstream-mihonapp%2Fmihon-27303D?logo=github)](https://github.com/mihonapp/mihon)

*独立包名 `app.mihon.translator`（桌面名称 **`Mihon 译`** / **`Mihon Translator`**）· 可与官方原版 Mihon 并存安装 · 支持插件库 `1.4` 与 `1.6`*

[下载安装包 (Releases)](https://github.com/ninatan777/mihon-builtin-translator/releases) · [技术架构文档](./docs/TRANSLATION_ARCHITECTURE.md) · [桌面端 5 秒测试台](./tools/translation-harness/README.md) · [贡献指南](./CONTRIBUTING.md)

</div>

---

## 一、面向用户：核心特性与快速上手

本仓库完整保留上游 [Mihon](https://github.com/mihonapp/mihon) 的书架、阅读与 `.tachibk` 备份体系，并原生集成端到端的**实时日语漫画汉化与像素级无痕嵌字流水线**（全面兼容翻页 **Pager**、条漫 **Webtoon** 与 **WebGPU** 三种阅读器）：

### 核心功能亮点

- **端侧高精度漫画视觉检测与日文 OCR（ONNX Runtime + XNNPACK）**
  - 内置 `comic-text-and-bubble-detector`（RT-DETR INT8）与 `Manga-OCR` 模型下载器，支持 `hf-mirror.com` / `huggingface.co` HTTP 断点续传、SHA-256 完整性校验及本地文件导入。
  - **暗底白字自动反相 & 投影引导横/竖分段重识别**：自动将 `#3A3A3A` 等深色底白字反相拉伸为高对比白底黑字；自动按横向行缝或纵向列缝对多行简介与 5 列以上密集长旁白做二维分片重识别，普通短气泡零额外耗时。
  - **拟声词保护、气音保留与熟肉零消耗跳过**：三层手绘特效字识别、单字/叠字气音保留原画（如 `んっ`、`はぁはぁ`）、二维 `(det, ocr)` 幻觉门控，以及**已汉化中文页 / 汉化组尾页水印自动识别跳过（0 Token 消耗）**。
- **云端 OpenAI 兼容批量翻译 + 可选本地 Sakura-1.5B 混合防风控兜底**
  - 支持 DeepSeek、OpenAI、OpenRouter 等任意 OpenAI 兼容接口；内置 `GET /models` 模型列表一键拉取选择器，并对 DeepSeek 非推理模型自动附加 `"thinking": {"type": "disabled"}` 降低延迟与 Token 开销。
  - 支持 **1–2 页滑动对话上下文记忆**、全局术语表 + 单本漫画专属术语表（支持阅读器内 **AI 一键提炼角色名与称谓**），以及视觉预取与云端请求并发重叠加速。
  - **可选端侧离线大模型（`llama.cpp`）**：按需懒加载 `Sakura-1.5B-Qwen2.5` GGUF（平时占 **0 MB 内存**，闲置 60 秒自动卸载）；云端触发内容风控时通过 **`SMART_SPLIT_HYBRID` 二分拆泡 + 熔断路由**仅将受限台词交由本地模型兜底。
- **像素级气泡边缘保留与无痕笔画扩散嵌字**
  - **封闭气泡边缘感知填充**：双向泛洪仅填充气泡安全内部，**100% 保留弧形气泡黑线边框**并自动向内收紧排版区。
  - **浮字 / 网点 / 衣纹笔画级扩散修补**：告别生硬矩形色块，仅分割日文笔画与白边/灰边光晕做调和边界扩散修补，完整保留底层网点纸、衣物纹理与分镜直线框。
  - 支持直排中文标点 90° 居中旋转、**纵中横（Tate-Chu-Yoko，如 `！？`、`18`、`OK`）**，以及自定义导入 `.ttf` / `.otf` / `.ttc` 漫画字体（最高 160 MB，可变字体自动解析 SFNT `fvar` 表钳制至清晰的 `wght 500` 中黑字重，切换字体 0 Token 秒级重绘）。
- **阅读器快捷交互、整章后台预汉化与智能缓存治理**
  - 单击屏幕呼出阅读菜单即可一键切换**原图 / 译图**、编辑本书术语表、重译本页或加入缓存白名单；无字插画页（`NoText`）自动向后顺延预加载窗口。
  - 章节列表下载图标左侧内置**单章预汉化按钮与环形进度指示器**，配合双层磁盘缓存（`meta` + `WebP 88`）、LRU 容量上限与白名单保护，译图与章节原图缓存可独立清理且绝不误删离线下载章节。

### APK 架构选择指南

前往 [Releases 页面](https://github.com/ninatan777/mihon-builtin-translator/releases) 下载对应设备架构的签名安装包（同一签名证书支持跨版本原地覆盖升级）：

| APK 文件名 | 适用设备 / 处理器架构 | 体积（`v0.21.3.4`） | 推荐说明 |
| :--- | :--- | :--- | :--- |
| **`mihon-builtin-translator-v0.21.3.4-arm64-v8a.apk`** | 现代 64 位 ARM Android 手机与平板 | `102.24 MB` | **主力真机首选**（含 ARMv8 原生推理加速） |
| **`mihon-builtin-translator-v0.21.3.4-x86_64.apk`** | PC 端 64 位 Android 模拟器（MuMu 12、雷电 9、BlueStacks、WSA） | `94.26 MB` | **电脑模拟器首选**（原生 x86_64，免转译） |
| `mihon-builtin-translator-v0.21.3.4-armeabi-v7a.apk` | 老旧 32 位 ARM Android 设备 | `58.25 MB` | 仅用于不支持 64 位的旧设备 |
| `mihon-builtin-translator-v0.21.3.4-universal.apk` | 全架构通用包（打包全部 ABI 原生库） | `298.74 MB` | 仅在不确定设备架构时兜底使用 |

### 3 步快速上手

1. **并存安装与数据导入**：应用包名为 `app.mihon.translator`（桌面图标 **`Mihon 译`**），与官方原版 Mihon（`app.mihon`）数据完全隔离、互不覆盖；可通过 `.tachibk` 备份一键导入原有书架与插件（已同时兼容 `1.4` 与 `1.6` 版图源插件）。
2. **下载基础视觉模型包（约 184 MB，必选）**：进入 **`设置 -> 翻译`**，在「端侧视觉模型」中选择镜像源（默认 `https://hf-mirror.com`），点击**一键下载全部视觉模型**（含 RT-DETR 检测器 + Manga-OCR 编码器/解码器/词表），或使用本地文件导入。
3. **配置翻译引擎（云端或混合）**：
   - **云端模式（推荐）**：填写 OpenAI 兼容 `Base URL`（默认 `https://api.deepseek.com/v1`）与 `API Key`，点击「模型名称」从上游 `/models` 列表点选模型，点击「测试云端连接」即可开读。
   - **本地兜底 / 纯离线模式（可选）**：按需在「本地大模型」中下载或导入 `sakura-1.5b-qwen2.5-v1.0-Q5KS.gguf`（约 **1.17 GiB**）；不下载完全不影响云端翻译正常使用。

---

## 二、面向开发者：架构概览与本地极速调试

### 端到端翻译与嵌字流水线

```mermaid
flowchart LR
    Page["ReaderPage 原图流"] --> Coord["TranslationCoordinator (会话隔离 & 预取调度)"]
    Coord --> CacheCheck{"TranslationCache (meta / WebP88)"}
    CacheCheck -- "命中译图" --> Stream["effectiveStream 无缝切换"]
    CacheCheck -- "未命中" --> Det["OnnxTextDetector (RT-DETR 640x640 分块)"]
    Det -- "0 文本框" --> NoText["NoText (0 Token 顺延预取)"]
    Det --> Ocr["OnnxMangaOcrEngine (极性反相 + 二维分列重识别)"]
    Ocr --> Filter["SfxTextClassifier & ChineseContentDetector"]
    Filter -- "纯符号 / 熟肉页" --> NoText
    Filter --> Router["FallbackTranslator (云端批量 + 二分防风控本地兜底)"]
    Router --> Inpaint["TypesetterInpainter & CanvasTypesetter (气泡保留 / 笔画修补 / 纵中横)"]
    Inpaint --> CacheWrite["写入 meta + WebP88 & LRU 预检"]
    CacheWrite --> Stream
```

### 分支模型与协作约定

- **`main` 分支（稳定发布分支）**：仅合入已完成全量测试并对应正式签名 Tag（如 `v0.21.3.4`）的稳定代码，**不直接接收日常功能 PR**。
- **`dev` 分支（日常开发与唯一 PR 目标分支）**：所有新特性、OCR/嵌字算法调优与外部贡献均在 `dev` 演进；提交 Pull Request 时**请务必将目标分支设为 `ninatan777/mihon-builtin-translator` 的 `dev` 分支**（详见 [`CONTRIBUTING.md`](./CONTRIBUTING.md)）。

### 5 秒桌面端独立测试台（免打包 APK / 免启动模拟器）

仓库内置独立的桌面 JVM 21 端到端调试工具 [`tools/translation-harness/`](./tools/translation-harness/README.md)，直接复用 `app/src/main/java/mihon/feature/translation/` 下的纯 JVM 生产源码，在数秒内对本地样张输出译图、左右对比图（`_compare.png`）与逐块诊断报告（`_report.txt`）：

```powershell
# 1. 首次下载 184 MB 视觉模型（自动缓存至仓库外 ~/.mihon-dev-harness/models/）
.\tools\translation-harness\run.ps1 --download-models

# 2. 仅运行本地检测 + OCR + 拟声词/熟肉分类过滤（无需 API Key）
.\tools\translation-harness\run.ps1 --input "D:\samples\page01.jpg" --out-dir "C:\Users\90950\.mihon-dev-harness\ocr-out" --mode ocr-only

# 3. 运行检测 + OCR + 云端翻译 + 像素修补嵌字全流程（读取环境变量 DEEPSEEK_API_KEY）
.\tools\translation-harness\run.ps1 --input "D:\samples\page01.jpg" --out-dir "C:\Users\90950\.mihon-dev-harness\full-out" --mode full
```

### 进阶文档导航

- **[`docs/TRANSLATION_ARCHITECTURE.md`](./docs/TRANSLATION_ARCHITECTURE.md)**：完整代码级架构参考手册（涵盖模块地图、并发预取状态机、ONNX 检测/OCR 门控阈值、二分防风控路由、像素修补与直排纵中横算法、双层缓存治理及后续优化清单）。
- **[`tools/translation-harness/README.md`](./tools/translation-harness/README.md)**：桌面端独立翻译测试台参数说明与输出产物解析。
- **[`CONTRIBUTING.md`](./CONTRIBUTING.md)**：开发环境要求（JDK 21）、`dev` 分支 PR 流程、缓存版本号递增规则、双语本地化要求与 AI 贡献披露规范。

---

## 三、English Summary

**Mihon Translator** (`app.mihon.translator`, launcher name **Mihon Translator** / **`Mihon 译`**) is a co-installable Android manga reader fork of [Mihon](https://github.com/mihonapp/mihon) with a built-in real-time Japanese-to-Chinese translation pipeline across Pager, Webtoon, and WebGPU viewers:

- **On-device ONNX Vision (`~184 MB`)**: RT-DETR bubble/free-text detection + Manga-OCR with light-on-dark polarity auto-inversion, projection-guided horizontal/vertical multi-line splitting, 3-layer stylized SFX & short-vocalization preservation, and 0-token auto-skip for already-Chinese pages.
- **Cloud + Optional On-Device LLM**: OpenAI-compatible batch page translation (`GET /models` discovery, DeepSeek `thinking=disabled`, sliding 1–2 page dialogue context, AI per-manga glossary extraction) with an optional lazy-loaded `Sakura-1.5B` (`llama.cpp`, `0 MB` idle RAM) local GGUF engine and `SMART_SPLIT_HYBRID` content-filter bisection.
- **Pixel-Accurate Typesetting**: Closed-bubble flood-fill masking preserving 100% of curved black outlines, harmonic boundary-diffusion stroke/halo inpainting over screentones and clothing, 90° rotated vertical CJK punctuation with tate-chu-yoko (`！？`, `18`, `OK`), and custom `.ttf`/`.otf`/`.ttc` font import (clamping variable fonts to SFNT `fvar` `wght 500`).
- **Developer Docs & 5s Desktop Harness**: See [`docs/TRANSLATION_ARCHITECTURE.md`](./docs/TRANSLATION_ARCHITECTURE.md), [`tools/translation-harness/README.md`](./tools/translation-harness/README.md), and [`CONTRIBUTING.md`](./CONTRIBUTING.md) (all PRs target branch **`dev`**).

---

## 四、致谢与纯净阅读器声明 / Credits & Disclaimer

- **上游致谢（Upstream Credits）**：本项目基于 [Mihon Open Source Project (`mihonapp/mihon`)](https://github.com/mihonapp/mihon) 构建，遵循 [Apache License 2.0](./LICENSE) 开源协议，诚挚感谢 Mihon 团队及所有开源贡献者。
- **纯净阅读器声明（Pure-Reader Disclaimer）**：本软件仅提供本地阅读器与端侧/自定义接口翻译能力，**不托管、不内置、不预装、不分发任何漫画内容、图源扩展仓库或受版权保护的模型权重文件**，开发者与任何内容提供方均无关联。

## License

<pre>
Copyright © 2015 Javier Tomás
Copyright © 2024 Mihon Open Source Project
Copyright © 2026 ninatan777 (Built-in Translation Fork)

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
</pre>
