# Mistbell Tavern 3.0 · 崩坏：圣痕诸天录

Android 原生 AI 角色扮演 / 酒馆 / Era 游戏 / 卡牌对局一体化应用。

> 当前版本：`3.0.0-dev`（`versionCode = 1`，开发版）
> 应用包名：`com.mistbell.tavern.v3`

## 项目简介

Mistbell Tavern（雾铃酒馆）是一个完全运行在 Android 设备本地的 AI 对话与游戏平台：

- **AI 酒馆**：SillyTavern 风格角色卡 / 世界书 / 群聊 / 长期记忆 / 多模型接入；
- **本地向量记忆**：端侧 EmbeddingGemma 2（740M）文本 / 视觉 / 音频三塔，NPU/GPU/CPU 自动降级；
- **Era 游戏引擎**：内置 .NET `era-core`（Emuera）无头引擎，可运行 ERA 文本 RPG；
- **《崩坏：圣痕诸天录》**：12 个世界的 Era 游戏整合包（角色 / 养成 / 战斗 / 跨世界修炼）；
- **EraOCG2 决斗**：eraOCG2 的牌桌 UI 与规则补丁（双 EX 怪兽区、接触调教 / 直播事件等）。

应用不内置任何自有服务器，所有聊天、记忆、模型推理默认在本地完成；用户的 API Key 使用 Android Keystore 加密存储。

## 核心功能

### AI 酒馆

- OpenAI 兼容接口 + 自定义端点，支持流式输出、思考过程、Token 统计
- SillyTavern V2/V3 角色卡、世界书（JSON / PNG）导入导出
- 群聊、多角色、角色卡库、以文搜图
- 提示词拼装：SYSTEM 稳定前缀（服务端 KV 缓存命中）、世界书注入、Author Note、后置指令
- 回复长度 / 文风 / 审核友好的规则体系

### 本地记忆

- 记忆抽取（事实 / 摘要）、语义去重、极性检测、时间账本、深度整理（CAS 防复活）
- 本地向量检索：EmbeddingGemma 2 文本塔，Base + Delta 增量索引，NEON SDOT 加速
- 混合检索：向量 + BM25 关键词门控 + MMR 去重
- 多模态记忆：聊天图片 / 16kHz WAV 语音直接入库，纯语音可跨会话检索图片记忆

### Era 游戏

- 无头 EraCore 引擎（独立服务进程，前端通过 EWP/0.3 协议绑定）
- 游戏包导入、热补丁（按游戏指纹隔离，不误伤其他 era 游戏）
- 《崩坏：圣痕诸天录》：角色 / 好感 / 修行 / 战斗 / 多世界修炼 / 图鉴 / 成就
- EraOCG2：决斗牌桌、连锁 / 诱发 / 特殊召唤、共享双 EX 怪兽区、触摸调教事件演出

### 其他

- 本地图片生成接口、立绘超分 / 抠图（ONNX）
- 全量备份与恢复、诊断日志（本地脱敏）
- 深色主题、竖屏 / 横屏自适应

## 技术栈

| 层 | 技术 |
|---|---|
| 语言 | Kotlin 2.4.21 / Java 17 / C++17 |
| UI | Jetpack Compose + Material 3 |
| 构建 | Gradle 9.3.1 / AGP 9.1.1 |
| 最低系统 | Android 8.0（API 26），targetSdk 37 |
| 推理 | LiteRT-LM 0.18.0 + EmbeddingGemma 2 740M（NPU / GPU / CPU） |
| 原生加速 | ARM64 NEON / SDOT（`libmistbell_vector_neon.so`） |
| 游戏引擎 | EraCore（LaoBro/era-core @ 29ae621，Apache-2.0） |
| 存储 | SQLite + 原子文件存储 |

## 开发环境

详见 [docs/DEV_ENV.md](docs/DEV_ENV.md)。

```
JDK          17 (/usr/lib/jvm/java-17-openjdk-arm64)
Android SDK  compileSdk 37, minSdk 26, targetSdk 37
NDK          28.1.13356709
CMake        3.22.1
Gradle       9.3.1（wrapper）
```

常用命令：

```bash
# 静态检查 + 单测 + Debug 构建
bash ./gradlew -p mistbell-v3 :app:ktlintCheck :app:detekt \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel
bash ./gradlew -p mistbell-v3 :app:testDebugUnitTest \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel
bash ./gradlew -p mistbell-v3 :app:assembleDebug \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel

# 启用向量 NEON 内核
bash ./gradlew -p mistbell-v3 :app:assembleDebug \
  -PenableVectorNeon=true -PabiFilter=arm64-v8a \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel
```

## 目录结构

```
mistbell-v3/                 Android 应用（Kotlin + Compose）
  app/src/main/java/...      业务代码
  app/src/main/cpp/          NEON 向量内核
  app/src/main/assets/       ONNX 模型与资源
  app/src/test/              JVM 单元测试
era-engine/                  EraCore 无头宿主（C#）与补丁
.github/workflows/           CI（引擎 / APK / 质量门）
docs/                        开发文档
LICENSES/                    第三方许可与声明
```

## 许可与版权

详见 [COPYRIGHT.md](COPYRIGHT.md)。

- **应用代码**：MIT License，Copyright (c) 2026 Wan（见 `LICENSE`、`mistbell-v3/LICENSE`）
- **Era 引擎**：Emuera License（zlib 式）+ era-core Apache-2.0
- **推理运行时**：LiteRT-LM（Apache-2.0）、Dawn（BSD-3-Clause）
- **EmbeddingGemma 2 模型**：Gemma Terms of Use（首次使用下载，不随源码分发）
- **Qualcomm QNN 运行时**：Qualcomm SDK License（**再分发条款未确认，公开发布前请自行核实**；源码仓库不包含这些二进制）

> 本项目为个人非商业作品。涉及第三方作品（崩坏学园2 / Fate / 东方 / 龙族 等）名称与设定均为同人使用，权利归各自权利人所有；应用不随包分发导入的角色卡、世界书与游戏数据。

## 仓库说明

- 源码：<https://github.com/qq1923811452-art/->
- 原私有开发仓库：`qq1923811452-art/Mistbell-Tavern`
- 历史 `ygo` 模块已从应用中移除，归档于私有仓库 tag `ygo-archive-20261210`，本公开仓库不含该模块。
- 本仓库不包含：APK、游戏数据包、角色卡 / 世界书、签名密钥、用户数据。
