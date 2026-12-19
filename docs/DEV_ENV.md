# 开发环境

## 1. 基础环境

| 项目 | 版本 / 路径 |
|---|---|
| JDK | 17（`/usr/lib/jvm/java-17-openjdk-arm64`） |
| Kotlin | 2.4.21 |
| Gradle | 9.3.1（使用仓库 `gradlew`） |
| Android Gradle Plugin | 9.1.1 |
| Android SDK | `ANDROID_HOME=/opt/android-sdk`，compileSdk 37，targetSdk 37，minSdk 26 |
| NDK | 28.1.13356709 |
| CMake | 3.22.1 |
| aapt2 | 本机用 `/tmp/aapt2` 包装（因 host 为 arm64，SDK 自带 aapt2 为 x86_64，需 qemu 包装），构建时传 `-Pandroid.aapt2FromMavenOverride=/tmp/aapt2` |
| 设备建议 | 骁龙 8 Gen 3 / SM8650，16GB RAM（NPU 推理） |

环境变量：

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export ANDROID_HOME=/opt/android-sdk
export PATH=$JAVA_HOME/bin:$PATH
export LANG=C.UTF-8
```

## 2. 源码布局

```
mistbell-v3/                Android 应用
  app/src/main/java/com/mistbell/tavern/v3/
    core/                   模型、存储、网络、记忆基础设施
    feature/chat/           聊天 UI / 提示词 / 群聊 / 发送链路
    feature/character/      角色卡 / 立绘 / 卡库
    feature/worldbook/      世界书解析 / 触发 / 语义门控 / 分块
    feature/memory/         记忆抽取 / 合并 / 队列 / 检索
    feature/embedding/      LiteRT-LM / EmbeddingGemma2 / 多模态引擎
    feature/era/            Era 游戏（UI、战斗、duel、ocg、memory 等）
    feature/image/          图像生成与处理
    feature/settings/       设置
    platform/               NPU / GPU 运行时适配
  app/src/main/cpp/         向量 NEON 内核（CMake）
  app/src/main/assets/      ONNX 模型（depth / isnet）
  app/src/test/             JVM 单元测试
era-engine/                 EraCore（.NET）无头宿主与补丁
  EraHost/                  服务宿主
  scripts/                  构建脚本
  patches/                  上游补丁
  upstream/                 上游源码（CI 从 LaoBro/era-core 拉取）
.github/workflows/          CI（引擎 / 合并 APK / 质量门）
docs/                       文档
LICENSES/                   第三方许可
```

## 3. 构建命令

所有 Gradle 命令建议带 `--no-daemon --no-parallel`，并传 aapt2 override。

```bash
# 质量门
bash ./gradlew -p mistbell-v3 :app:ktlintCheck :app:detekt \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel

# 单元测试（约 899 条）
bash ./gradlew -p mistbell-v3 :app:testDebugUnitTest \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel

# Debug APK
bash ./gradlew -p mistbell-v3 :app:assembleDebug \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel

# 启用向量 NEON 内核（arm64）
bash ./gradlew -p mistbell-v3 :app:assembleDebug \
  -PenableVectorNeon=true -PabiFilter=arm64-v8a \
  -Pandroid.aapt2FromMavenOverride=/tmp/aapt2 --no-daemon --no-parallel

# 启用 Qualcomm NPU 运行时
-PenableQualcommNpuRuntime=true
```

### 打包（含 8GB 引擎载荷）

游戏引擎以独立 APK 载荷注入合并包（引擎源码在 `era-engine/`，CI 构建）。

```bash
cd /sdcard/Dsh
ERA_ENGINE_APK=/path/to/mistbell-era-engine-8gb.apk \
MISTBELL_GRADLE_EXTRA="--no-problems-report" \
bash mistbell-build.sh era
```

- `ERA_ENGINE_APK`：预构建的 EraCore 引擎载荷（含 `libmonodroid.so` 等）
- `MISTBELL_GRADLE_EXTRA`：额外 Gradle 参数
- 产物：`Mistbell-Tavern/out/mistbell-era-merged.apk`

注意事项：

- 在 FUSE 挂载（如 `/sdcard`）上 Gradle 的 problems-report 可能超时，加 `--no-problems-report`；
- CMake 报 `manifest 'build.ninja' still dirty after 100 tries` 时删除 `app/.cxx/Debug` 后重试；
- `libmistbell_vector_neon.so` 由 CMake 打包时生成，不提交进 git；
- 某些单测依赖本地游戏数据（`/sdcard/Dsh/era-games`），CI 用 `-PskipGgzTests=true` 跳过 `CombatEngineVerificationTest`、`SelfConvergenceAndWorldsTest`。

## 4. 原生 / 推理运行时

| 组件 | 文件 | 说明 |
|---|---|---|
| 向量内核 | `app/src/main/cpp/vector_neon_*.cpp` | ARM64 NEON / SDOT，`-march=armv8.2-a+dotprod`，运行时检测 CPU 能力 |
| LiteRT-LM | `jniLibs/arm64-v8a/libLiteRt*.so` 等 | 由 CI / 脚本按清单拉取，校验 SHA256 |
| QNN NPU | `libQnnHtp*.so`、`libQnnSystem.so` | `enableQualcommNpuRuntime` 开启时打包；**再分发条款需自行确认** |
| EmbeddingGemma 2 | 运行时下载到应用私有目录 | 不随源码 / APK 分发，遵循 Gemma Terms of Use |
| ONNX 模型 | `assets/models/isnet-anime-int8.onnx`、`depth-anything-v2-small.onnx` | 图像抠图 / 深度 |

清单与校验：

```
app/src/main/assets/native-runtime/
  litertlm-gpu.sha256 / qualcomm-sm8650.sha256 等
```

构建脚本 `stage_gpu_runtime` 会按清单校验并按需重新拉取。

## 5. 测试

- JVM 单测：`app/src/test`（约 13 个包、899 用例）
- 设备测试：`app/src/androidTest`
- 覆盖重点：提示词拼装、世界书解析/触发、记忆抽取/去重/整理、向量检索、多模态 WAV、Era 战斗数值、EraOCG2 场景解析与补丁、EMZ 双 EX 补丁等

## 6. 常见问题

| 现象 | 处理 |
|---|---|
| `aapt2` 无法执行 | 使用 `-Pandroid.aapt2FromMavenOverride=/tmp/aapt2` |
| ninja 循环 dirty | 删除 `mistbell-v3/app/.cxx/Debug` 与 `RelWithDebInfo` |
| 单测找不到 era 数据 | 加 `-PskipGgzTests=true` 或放入游戏数据目录 |
| 引擎导入报 archive too large | 使用 8GB 版本引擎载荷（`MaxEntries=200000 / MaxBytes=8000000000`） |
