<div align="center">

<img src="./.github/assets/logo.png" alt="Mihon Translator logo" title="Mihon Translator" width="80"/>

# Mihon 译 · Mihon Built-in Translator

**基于 [Mihon](https://github.com/mihonapp/mihon)（`v0.21.3`）构建的 Android 漫画阅读器分支，内置端侧视觉检测/OCR 与实时 AI 翻译嵌字引擎**

[![Release](https://img.shields.io/github/v/release/ninatan777/mihon-builtin-translator?label=Release&color=0877d2)](https://github.com/ninatan777/mihon-builtin-translator/releases)
[![Upstream](https://img.shields.io/badge/Upstream-mihonapp%2Fmihon-27303D?logo=github)](https://github.com/mihonapp/mihon)
[![License: Apache-2.0](https://img.shields.io/badge/License-Apache%202.0-0877d2)](./LICENSE)

*支持 Android 8.0（API 26）及以上系统 · 独立包名 `app.mihon.translator` 可与官方版 Mihon 并存安装*

</div>

---

## 核心特性（中文说明）

本仓库完整保留上游 [Mihon](https://github.com/mihonapp/mihon) 的全部阅读、书架与备份体验，并原生集成端到端的**实时漫画生肉汉化与智能嵌字流水线**（全面兼容翻页 Pager、条漫 Webtoon 及 WebGPU 三种阅读引擎）：

- **端侧高精度漫画视觉检测与日文 OCR（ONNX Runtime）**
  - 内置 `comic-text-and-bubble-detector`（RT-DETR INT8）与 `Manga-OCR`（Encoder/Decoder ONNX）模型管理，支持 HuggingFace / `hf-mirror.com` 断点续传下载与本地文件导入。
  - **多列/多行密集旁白二阶段重识别**：自动对 5 列以上密集旁白或前情提要按日漫阅读顺序（竖排从右向左、横排从上到下）均衡分片重识别，单气泡零额外耗时。
  - **智能拟声词与原画保护**：三层手绘特效字分类、单字/叠字气音保留（如 `んっ`、`はぁはぁ` 保留原画不覆盖）、二维 `(det, ocr)` 幻觉过滤及纯黑分镜边框防误触。
- **云端 OpenAI 兼容批量翻译 + 本地 Sakura-1.5B 混合兜底**
  - 支持 DeepSeek、OpenAI、OpenRouter 等任意 OpenAI 兼容接口；内置 `/models` 模型列表自动拉取选择器，并对 DeepSeek 非推理模型自动关闭隐藏思考链以降低延迟与 Token 消耗。
  - 支持跨页 1–2 页滑动对话上下文记忆、全局术语表 + 单本漫画专属术语表（支持 **AI 一键提炼角色名与专有名词**）。
  - **可选端侧离线大模型（`llama.cpp`）**：支持按需加载 `Sakura-1.5B-Qwen2.5` GGUF 模型（平时占 **0 MB 内存**，空闲 60 秒自动卸载），在遇到云端风控时通过二分拆泡混合路由仅将受限台词交由本地模型兜底。
- **像素级无损气泡遮罩与笔画扩散嵌字**
  - **封闭气泡边缘感知填充**：仅填充气泡安全内部区域，**100% 保留弧形气泡黑线边框**并自动向内收紧排版框。
  - **无框旁白 / 网点 / 衣纹笔画修补**：摒弃突兀的大面积矩形底色块，仅提取日文墨迹与白边光晕做边界扩散修补，完整保留底层网点纸、衣物褶皱与直线分镜框。
  - 支持直排中文标点（`…`、`—`、`～`、括号引号等）90° 居中旋转与角标偏移，支持导入本地 `.ttf` / `.otf` / `.ttc` 漫画字体（可变字体自动钳制至清晰的 `wght 500` 中黑字重）。
- **阅读器快捷交互、后台整章预汉化与缓存治理**
  - 点击呼出阅读菜单即可一键切换**原图 / 译图**、打开本书术语表、重译本页或将漫画加入缓存白名单；无字插画页（`NoText`）自动零 Token 跳过并动态向后顺延预加载。
  - 漫画详情页章节列表内置**后台整章预汉化按钮与环形进度指示器**，支持按容量上限（LRU）或退出自动清理缓存并保护白名单作品。

---

## APK 架构选择指南

前往 [Releases 页面](https://github.com/ninatan777/mihon-builtin-translator/releases) 下载对应设备架构的安装包：

| APK 文件名后缀 | 适用设备 / 处理器架构 | 说明与推荐度 |
| :--- | :--- | :--- |
| **`arm64-v8a`** | 绝大多数现代 Android 手机与平板（64 位 ARMv8） | **强烈推荐（主力手机首选）**，体积适中，含 ARMv8.2 `dotprod` / `i8mm` 推理加速指令集 |
| **`x86_64`** | 电脑端 Android 模拟器（MuMu 12、雷电 9、WSA、Android Studio 64 位模拟器） | **PC 模拟器首选**，原生 64 位 x86 指令集，无需 ARM 转译 |
| **`armeabi-v7a`** | 老旧 32 位 ARM Android 设备 | 仅用于不支持 64 位的旧款 32 位设备 |
| **`universal`** | 全架构通用包（包含全部 ABI 原生库） | 体积最大，仅在不确定设备架构时作为兜底使用 |

---

## 快速上手（3 步开启实时汉化）

1. **并存安装与数据迁移**：本应用包名为 `app.mihon.translator`（桌面名称 **`Mihon 译`** / **`Mihon Translator`**），可与官方版 Mihon（`app.mihon`）同时安装且互不覆盖数据；可通过 Mihon 原生备份文件（`.tachibk`）双向导入书架与插件配置。
2. **下载基础视觉模型（约 184 MB，必选）**：打开 **`设置 -> 翻译`**，在「端侧视觉模型」卡片中选择镜像源（国内网络默认推荐 `hf-mirror.com`），点击**一键下载全部视觉模型**（检测器 + Manga-OCR），或通过本地文件手动导入。
3. **配置翻译引擎（二选一或混合）**：
   - **云端模式（推荐，轻量省电）**：填入任意 OpenAI 兼容接口的 `Base URL`（默认预置 DeepSeek `https://api.deepseek.com/v1`）与 `API Key`，点击「模型名称」即可自动拉取可用模型并点击「测试云端连接」。
   - **本地兜底 / 纯离线模式（可选）**：如需离线翻译或云端内容过滤自动兜底，可在「本地大模型」卡片中下载或导入 `Sakura-1.5B-Qwen2.5-v1.0-Q5KS.gguf`（约 **1.17 GB**）；不下载也不影响云端正常使用。

---

## English Overview

**Mihon Translator** (`app.mihon.translator`) is a fork of [Mihon](https://github.com/mihonapp/mihon) (`v0.21.3`) with an integrated, end-to-end real-time Japanese-to-Chinese manga translation pipeline across Pager, Webtoon, and WebGPU readers:

- **On-device ONNX vision**: RT-DETR text/bubble detection + Manga-OCR with automatic 2nd-pass multi-column/multi-line projection splitting for dense narration paragraphs.
- **Cloud + optional on-device LLM**: OpenAI-compatible batch page translation (with `/models` discovery, sliding 1–2 page dialogue context, and AI per-manga glossary extraction) paired with an optional lazy-loaded `Sakura-1.5B` (`llama.cpp`) GGUF local engine and smart split-bubble hybrid fallback.
- **Pixel-accurate typesetting**: Closed-bubble flood-fill masking that preserves 100% of curved black bubble outlines, boundary-diffusion stroke/halo inpainting over screentones and clothing, rotated vertical CJK punctuation, and custom `.ttf`/`.otf`/`.ttc` comic font import (auto-clamping variable fonts to `wght 500`).
- **Co-installable**: Uses `app.mihon.translator` so it installs cleanly alongside official `app.mihon`.
- **Quick setup**: Go to **Settings -> Translation**, download the **~184 MB** on-device vision pack (Detector + Manga-OCR), and configure your OpenAI-compatible API key (the **~1.17 GB** Sakura-1.5B GGUF local model is completely optional).

---

## 致谢与免责声明 / Credits & Disclaimer

- **上游致谢（Upstream Credits）**：本项目基于 [Mihon Open Source Project (`mihonapp/mihon`)](https://github.com/mihonapp/mihon) 构建，遵循 [Apache License 2.0](./LICENSE) 开源协议，感谢 Mihon 与历代开源贡献者的卓越工作。
- **纯净阅读器声明（Disclaimer）**：本应用仅提供本地阅读器与端侧/自定义接口翻译工具，**不托管、不内置、不分发任何漫画内容、图源插件仓库或受版权保护的模型权重文件**，开发者与任何内容提供方均无关联。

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
