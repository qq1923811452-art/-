# Mistbell-Tavern 3.0 — Clean-Room Implementation

## Non-negotiable rule

This directory is the new 3.0 implementation. Application code must be designed and written from a clean slate; do not import, copy, or depend on the legacy `app/` source tree or on code from historical PRs. Legacy sources may be consulted only to identify user-visible capabilities, data formats that must be imported, and regression cases. Any compatibility layer must be newly implemented and tested against fixtures.

The repository's existing application remains untouched while this independent implementation is built. Do not delete or replace it until 3.0 passes the final acceptance gates.

## Target device and platform

- Primary device: Redmi K70 Pro, Snapdragon 8 Gen 3 / SM8650, 16 GB RAM.
- Android application, Kotlin, Jetpack Compose, coroutine-based asynchronous work.
- Keep routine validation fast. Build the full APK, run emulator/instrumented tests, and perform physical-device acceptance only at the final validation stage.
- Hardware acceleration is a capability to detect and measure, not a claim to make from device model alone.

## Architecture boundaries

```
app
├── core/model          immutable domain models and result/error types
├── core/storage        database, migrations, encrypted preferences, backup/restore
├── core/network        endpoint policy, HTTP clients, streaming and redaction
├── feature/chat        conversation UI, request orchestration, prompt assembly
├── feature/worldbook   new Mistbell format, legacy import, recursive scan/activation
├── feature/character   new character-card format, legacy import/export
├── feature/memory      facts/history, retrieval, local vector persistence/rebuild
├── feature/embedding   runtime abstraction, model management, backend capability probe
├── feature/image       independent image API and private-file handling
├── feature/settings    independent provider configuration and diagnostics
└── platform/inference runtime adapters and truthful CPU/GPU/NPU telemetry
```

These are logical boundaries, not a requirement to create a large number of Gradle modules prematurely. Keep interfaces explicit so runtime and provider implementations can be tested independently.

## Required design invariants

1. Chat, memory extraction, embeddings, and image generation have independent provider settings and credentials. A provider failure must not silently route secrets to another origin.
2. Memory extraction is a separately configurable model/API. Batch eligible conversation turns (target: every three turns), persist pending work, and retry safely without losing facts or duplicating history.
3. Structured facts retain temporal history. Conflicts supersede prior facts rather than erasing them; retrieval excludes superseded facts from active context.
4. Embedding vectors and indexes persist locally, survive app restarts, and support explicit integrity checking and rebuild. API caches are an optimization only, never the sole copy of vector data.
5. EmbeddingGemma 2 is the preferred local-model candidate. LiteRT-LM and other runtimes must be verified for Android/SM8650 compatibility before selection. Do not claim NPU use unless a runtime/device signal proves execution; expose actual backend, fallback reason, and current state. CPU/GPU fallback is allowed when it is the most reliable measured path.
6. Prompt assembly is deterministic: stable prefix first, volatile memories and activated worldbook entries later. Optimize token use without changing semantic meaning or needlessly harming provider prompt-cache hits.
7. Worldbook and character cards get a Mistbell-specific documented format. Legacy formats remain readable through newly written importers and fixtures. Constant/always-on entries, keyword activation, recursion, ordering, token budgets, and cycle protection require explicit tests.
8. The image API is independent of chat credentials, constrains response size and redirects, and stores generated assets in app-private storage until explicitly exported.
9. UI interactions use intentional, measured animations; no abrupt state changes for ordinary transitions. Animation must remain responsive under long chat histories.
10. Secrets are encrypted at rest; logs and audit reports redact credentials and private prompts. Backup/restore is transactional, validated, and non-destructive on failure.
11. Room schema changes require versioned migrations and migration tests. No destructive fallback for user data.
12. No feature is considered implemented because a file, PR, model dependency, setting, or AI report exists. Completion requires a traced call path, persistence/error-path checks, focused tests, and evidence.

## Delivery sequence

- Stage 0: independent project scaffold, package boundaries, build configuration, and architecture decision records.
- Stage 1: domain models, endpoint/security policy, persistence interfaces, and test fixtures.
- Stage 2: chat/API core and settings.
- Stage 3: new worldbook/character formats plus legacy importers.
- Stage 4: independent memory extraction, fact history, vector persistence/rebuild.
- Stage 5: EmbeddingGemma 2/runtime experiments and honest hardware telemetry.
- Stage 6: image API, UI motion/performance, backup/restore and hardening.
- Stage 7: cross-feature integration, targeted regression gates, then final APK/emulator/Redmi K70 Pro acceptance.

## Acceptance record

Each feature must have a checklist entry with: implementation path, data flow, persistence behavior, failure behavior, tests run and their exact result, plus device-only checks where applicable. Untested items remain explicitly incomplete.


## Current implementation record — 2026-10-16

Implemented in the clean-room source tree (not yet final-acceptance complete):

- Streaming chat request client, cancellation/error categories, and deterministic prompt assembly.
- Explicit per-capability provider profile selection; the memory extraction client uses only the selected `MEMORY_EXTRACTION` profile and validates that every extracted fact references a supplied source turn.
- Temporal fact reducer, three-turn batching policy, versioned vector snapshot codec, and atomic app-private snapshot storage.
- Local inference status contract and backend-selection policy. An accelerator is shown only when a runtime reports it; a device name or requested delegate is not evidence of NPU/GPU execution.
- Embedding output contract validates batch count, dimensions, finite values, model identity and runtime identity before vectors can be accepted.
- The home screen has a deliberately idle inference indicator until a real adapter reports an execution result.

Not yet implemented or verified: wiring the memory coordinator into the actual chat-turn completion/UI lifecycle and scheduling it through a durable Android worker; actual EmbeddingGemma 2 model packaging/tokenization and LiteRT-LM adapter; runtime-backed CPU/GPU/NPU probes on Redmi K70 Pro; vector similarity retrieval and full rebuild; dedicated image API; new worldbook/character parsers and import fixtures; end-to-end security/backup flows; UI motion/performance measurements.

Validation rule: do not mark a feature complete until the latest commit's focused tests pass and its data, cancellation, error, persistence and privacy paths have been reviewed. Routine CI must not package an APK; APK/emulator/instrumented and physical-device checks are reserved for final acceptance.


### Memory extraction queue (development status)

The clean-room project now has a deterministic job lifecycle model for memory extraction, including stable plan IDs, attempt counts, retry scheduling, permanent-failure classification and recovery of interrupted work. The ledger has a bounded, versioned, checksummed codec and an app-private `AtomicFile` store. Unit tests cover state transitions, retry timing, crash recovery, round-trip encoding and checksum/truncation rejection.

This is a persistence foundation, not yet an end-to-end completed memory pipeline: the chat-turn completion path must enqueue and persist plans, a worker must claim jobs and call the isolated extraction client, accepted facts must be committed atomically to durable fact history, and ledger completion must happen only after that commit. Those integration and crash-window tests remain required.


### Memory extraction pipeline (implementation status)

The clean-room source now includes a three-turn completion coordinator, durable job-claim worker contract, an isolated extraction-client interface, bounded/checksummed temporal fact-history codec, and atomic app-private fact-history storage. The worker saves a claimed job before dispatch, validates source-turn attribution again at the commit boundary, commits facts before marking a job complete, and uses stable fact IDs plus idempotent reduction so a retry after the fact commit does not duplicate history. Focused tests cover enqueue/worker flow, invalid source attribution, temporal codec integrity, and the crash window where fact history commits but job completion does not.

**Still incomplete:** the coordinator is not yet wired into the live chat-turn lifecycle; there is no durable Android scheduler/WorkManager integration or production conversation-text repository yet. Do not treat the memory feature as end-to-end usable until those are connected and the latest CI result is green.


## 端侧实时图像处理（战立绘 / 卡图抠图）与素材合规说明

### 功能定位

「端侧实时背景剥离」是运行在**用户本机**的图像处理管线，不是素材分发功能：

- 输入是用户自己导入到本机的游戏资源包（eraTW 图集或 eraOCG 卡图），App 不内置、不打包、不分发任何游戏美术资源；
- 处理在 `Dispatchers.IO` 上本地执行，结果只写入应用私有目录 `filesDir/era-cutout-cache/`（无损 WebP/PNG），供本机渲染使用；
- 一旦用户卸载应用，该缓存随应用私有目录一并删除，不上传、不联网、不参与任何云端同步。

### 模型与权重

- 仓库**不包含**任何 `.tflite` 模型权重；`app/src/main/assets/models/` 默认只有一个占位说明文件。
- 未放置模型或未开启 `-PeraLitert=true` 时，管线走「柔化椭圆暗角」保底，不执行任何神经网络推理。
- 用户可自行放入符合许可的动漫分割模型（内置 `isnet-anime-int8.onnx`，ONNX Runtime 推理，NNAPI 优先），App 仅提供推理接口（`EraAnimeCutout`，反射调用 `org.tensorflow.lite.Interpreter`）。
- 该类模型是通用的前景/背景分割算法，权重中不包含任何具体作品的角色图像。

### 第三方许可与署名

使用第三方模型时，请保留其原始许可与署名，并在此处补充实际使用的模型与版本：

- **IS-Net / DIS**（Xuebin Qin 等）：Apache License 2.0 — <https://github.com/xuebinqin/DIS>
- **anime-seg 权重导出**：以其原始仓库的 `LICENSE` 为准（使用前请核对）。

示例署名格式（放入模型时同步填写）：

```
This app optionally runs a user-supplied anime segmentation model.
Model: <模型名 / 版本>, by <作者>, licensed under <许可证> (<仓库链接>).
The model weights are not redistributed with this app.
```

### 对用户的说明文案（可用于设置页/关于页）

> 端侧实时背景剥离：内置轻量级端侧推理管线（支持加载标准 IS-Net 动漫分割模型），在本地运行时自动识别并剥离你自己资源包中矩形立绘/卡图的纯色背景，结合 AGSL 着色器实现透明舞台渲染。所有图像处理均在本机离线完成，不涉及任何游戏资产的内置或云端分发。
