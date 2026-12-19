# 版权与许可

## 1. 应用代码

Mistbell Tavern 3.0（`mistbell-v3/`）及 `era-engine/EraHost` 新增代码：

```
MIT License
Copyright (c) 2026 Wan
```

完整文本见 `LICENSE` 与 `mistbell-v3/LICENSE`。

## 2. 第三方组件

详细清单与许可文本见 `LICENSES/THIRD_PARTY_NOTICES.md`、`LICENSES/` 以及 `era-engine/` 内的 NOTICE。

| 组件 | 许可 | 备注 |
|---|---|---|
| EraCore / Emuera（LaoBro/era-core） | Emuera License（zlib 式）+ Apache-2.0 | 引擎来源，修改见 `era-engine/README.md` |
| LiteRT-LM 0.18.0 | Apache License 2.0 | 端侧推理运行时 |
| Dawn / WebGPU | BSD-3-Clause | LiteRT-LM 附带 |
| AndroidX / Kotlin / OkHttp 等 | Apache License 2.0 | 依赖 |
| EmbeddingGemma 2 (740M) | Gemma Terms of Use + Prohibited Use Policy | 运行时下载，不随仓库分发 |
| Qualcomm QNN / QAIRT 运行时 | Qualcomm SDK License | **再分发条款未确认**；公开分发 APK 前请自行核对，源码仓库不含这些二进制 |
| isnet-anime / depth-anything-v2 ONNX | 各自模型许可 | 见 `LICENSES/THIRD_PARTY_NOTICES.md` |

## 3. 用户内容与同人作品

- 角色卡、世界书、聊天记录、图片、语音、游戏数据包均由用户导入 / 生成，**不随本仓库分发**；其权利归各自的作者 / 权利人所有。
- 涉及第三方作品（崩坏学园2、Fate/Grand Order、东方 Project、龙族、BLACK SOULS 等）的名称与设定，属同人创作使用，相关权利归原权利人所有。
- 本项目不提供、也不协助绕过任何内容审核或服务条款的行为；使用者自行承担所在地区法律法规与模型服务条款的合规责任。

## 4. 免责声明

本项目按“现状”提供，不附带任何明示或暗示的担保。作者不对使用本软件产生的任何直接或间接损失负责。使用前请自行备份数据。

## 5. 数据与隐私

- 无自有后端服务器、无第一方遥测；
- API Key 使用 Android Keystore 加密存储；
- 所有记忆、向量、聊天数据默认仅保存在本地设备；
- 诊断日志导出前会在本地脱敏。

## 6. 仓库不含内容

本公开仓库**不包含**：

```
APK 安装包
游戏数据包（.zip 等）
角色卡 / 世界书 / 用户数据
签名密钥（.jks 等）
QNN / LiteRT 等二进制运行时
```

如需构建 APK，请按 `docs/DEV_ENV.md` 自行准备签名密钥与运行时。
