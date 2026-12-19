# Mistbell Tavern 3.0 — Notice

`mistbell-v3/` is an independent implementation of the Mistbell Tavern application.

- It does not contain source code copied from the upstream 2.x application (`app/`, archived at
  tag `2.x-final`), which is licensed under the MIT license in the repository root.
- Field names that match the SillyTavern world-info format are interface conventions, not copied
  expression.
- Third-party components and model terms are listed in `LICENSES/THIRD_PARTY_NOTICES.md`.

The 3.0 application is licensed under the MIT license in `mistbell-v3/LICENSE`. The root `LICENSE`
remains in place for the archived 2.x code and repository history; it does not describe the 3.0
application.


## 引擎与素材声明（4.0 幻想乡适配）

本项目的 Era 引擎部分不是原创，基于第三方开源实现修改而来：

- 引擎来源：[EvilMask/emuera.em](https://gitlab.com/EvilMask/emuera.em) 及其重构版
  [LaoBro/era-core](https://github.com/LaoBro/era-core)；
- 许可：**Emuera License（zlib 式）** —— 允许任意目的使用、修改与再分发，条件是
  不得虚构来源、不得声称自己是原作者、修改后必须明确说明、不得删除或改写许可声明；
- 本项目的修改：
  1. 新增无界面服务宿主 `era-engine/EraHost`（Android 服务、无头泵循环、游戏包解压）；
  2. 新增 EWP/0.3 事件协议与前端绑定契约；
  3. Android 合并打包（引擎与服务同包）与相关构建脚本；
- 许可全文与上游说明见 `era-engine/upstream/NOTICE.md`、`era-engine/upstream/LICENSES/`。

### 美术与游戏素材

本仓库与发布物**不包含任何游戏美术资源**（角色立绘、卡图、服饰贴图、场景图）：

- 游戏脚本、图集、卡图由玩家自行导入，仅在用户本机解压和运行；
- 历史提交中曾为调试目的临时包含 `highresChara/` 测试立绘，已从当前代码树移除，
  相关版权归各原作者所有，本项目不主张任何权利，也不随任何发布物分发；
- 立绘抠图模型 `isnet-anime-int8.onnx` 来自
  [danielgatis/rembg](https://github.com/danielgatis/rembg)（上游 IS-Net:
  [xuebinqin/DIS](https://github.com/xuebinqin/DIS)，Apache-2.0），推理全程在本机离线完成，
  不涉及任何游戏资产的内置或云端分发。

### 非商业

本项目为东方 Project 非商业二次创作工具，不收费、不设付费解锁、不随附游戏本体；
东方 Project 及其角色的权利归上海爱丽丝幻乐团与各原作者所有。
