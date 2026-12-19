# Era UI 交接任务表

> 最后更新：2026-11-15 10:10　分支：`4.0幻想乡适配`　提交：`debe3a28`
> **开工守则：所有任务改完再构建一次。禁止改几行就出包。**
> （用户明确要求过多次；历史上有一次构建已被取消。）

---

## 一、现状一句话

单 APK 跑 eraTW 已能玩：顶部状态栏、角色条、右下指令胶囊 + 子菜单、背景图、自动推进、文本框清洗都在。
**唯一卡点：立绘**。高清包的别名表能建起来（`名表 55393 条`），但当前角色匹配不到角色号（日志 `立绘: 蓬莱山 辉夜 → id=null`），所以舞台取不到立绘；引擎自己推来的图片段里混着图集/图标，直接画会出现整张精灵图集。

## 二、环境与构建（照抄即可）

| 项 | 值 |
|---|---|
| 仓库 | `/root/Documents/deepseek-harness/default-workspace/repos/Mistbell-Tavern` |
| 分支 | `4.0幻想乡适配`（独立基线，禁止合到 `codex/mistbell-development-4.0`） |
| 本地能力 | 只有 .NET 8 + JDK17；**不能编译 net10.0-android**；**CI 是唯一编译器** |
| 触发 | `git push origin 4.0幻想乡适配` → workflow `Era Merged APK`（约 4–6 分钟） |
| 产物 | artifact `mistbell-era-merged-apk`（zip 内 91.8 MB APK） |
| 下载 | GitHub API `/actions/runs/<id>/artifacts` → `archive_download_url` |
| 分发到手机 | 放 `/root/era-dist/`；`cd /root/era-dist && nohup python3 -m http.server 8124 --bind 127.0.0.1 &`；`/app/open?url=http://127.0.0.1:8124/<file>.apk` |
| 签名 | dev keystore，换签名需卸载重装 |
| 格式检查 | `/tmp/ktlint.sh`（本地已配好的 ktlint 1.1.1 包装脚本），改完先跑 `-F` 再跑一遍 |

## 三、已实现（不要重做）

1. **顶部状态栏** `ui/EraHud.kt`
   `冬之月 7日(日) · 01:08 · 丑时 · 多云 2.3℃ · 地点 · 体/法 · 饥饿·要睡眠 · 金钱 · [自动][背景][日志][菜单]`
   全部从回合文本正则抽取，抽不到就不显示。
2. **角色条** 同文件：`名字(好感度:…)` → `蓬莱山 辉夜 ♥Ex`
3. **背景图** `ui/EraBackgroundStore.kt`
   整屏铺满；SAF 选文件夹（授权持久化）；命名 `{地点}.jpeg`、`{地点}_夜.jpeg`、`default.jpeg`；支持 jpg/jpeg/png/webp。
4. **右下指令** `EraPlayScreen.kt` 里的 `EraCommandCapsule` / `EraCommandMenu`
   胶囊 `◈全部 ◈互动 ◈亲密 ◈生活 ◈功能`，**默认选「全部」并展开子菜单**；子菜单只渲染当前回合真实按钮（已清 `[641]` 前后编号），点击回传原值；分类无命中自动退回全部。
5. **输入** 平时隐藏；需要时胶囊旁出现「输入」小按钮，展开输入条，发完自动收起。
6. **自动推进** 顶栏 `自动 ON/OFF`，等确认时 700ms 自动继续。
7. **文本框** 固定页面不滚动；过滤：纯符号行、状态行（`之月/气温/法力/饥饿值/行动/体(`…）、整行按钮的菜单行、重复同一字的地形行（`森森森森`、`~~~~`）；空回合保留上一屏。
8. **立绘资源索引** `ui/EraSpriteStore.kt`
   - 扫 `resources/` **以及游戏根下其他图片目录**（`highresChara/` 这类，跳过 sav/ERB/font/sound…）
   - csv 编码 UTF-8 → Shift_JIS → GBK；文件名索引大小写无关、带/不带后缀
   - `名,文件,x,y,w,h` → 裁切矩形；**裁切永远优先，禁止整图**
   - `顔絵_` ↔ `立ち絵_` 互换，`_N` 尾号去掉后再查
9. **诊断**（日志抽屉）：`图片段 N · 解析 N · 命中 N · 名表 N 条`、`立绘: 名字 → id=?`、`src: a|b|c`
10. **引擎补丁** `era-engine/patches/eracore-mistbell.patch`：浮点、编码探测、SAF 路径、INPUT 空引用、`<div>` 拍平、`#DIMF` 告警

## 四、待办（按优先级，全部做完再构建）

### T1 ★ 立绘：角色名 → 角色号（阻塞全部立绘）

**现象**：日志 `立绘: 蓬莱山 辉夜 → id=null`；`EraCharaTable` 没在游戏 CSV 里命中。

**已知事实**
- 引擎推来的图片段样本：`TW_title`、`钟表_01_05`、`顔絵_服_通常_0`
- 高清包（325 文件 / 144 角色）的精灵名格式：`highres_<角色号>_立ち絵_立ち絵`、`_顔絵_顔絵`、`_本体_通常`、`_表情_通常`、`_効果_赤面`…
- 包内 csv 行例：`highres_1_立ち絵_立ち絵,001霊夢.webp,0,0,600,600,0,0`
- 名表能建到 55393 条（含游戏本体 resources 的别名），说明索引没问题，缺的是「名字→号」

**做法（按顺序试）**
1. 让用户导出游戏 `CSV/` 目录清单（或 `Chara*.csv` 前 3 行），确认角色名到底在哪一列/哪个文件；
2. `EraCharaTable.kt` 放宽：不只认 `Chara` 文件名，扫描 `CSV/**` 任意 csv；行内取「首列整数 + 后续任意列作名字」；
3. 若中文名与包内日文名不同（`辉夜` vs `輝夜`）：用包内 144 个 csv 文件名建候选表，按「去空格后末 2 字，允 1 字不同」模糊匹配；
4. 命中后 `EraSpriteStore.portraitFor(gameDir, name)` 已会取 `highres_<id>_立ち絵_立ち絵`。

**验收**：日志出现 `立绘: 蓬莱山 辉夜 → id=62`，舞台底部出现完整立绘。

### T2 舞台立绘（已改，待验证）

`EraStageSprites(gameDir, hudName)` 现在**只画自己解析的立绘**（92% 舞台高度），不画引擎图片段；解析不到就空着。
→ 若 T1 没解决，舞台会一直空。这是有意的（不再出图集网格）。

### T3 文本框清洗（已改，待验证）

`cleanStoryLines` + `DIVIDER_LINE` + `STATUS_HINTS` + `isRepeatedGlyphs`。
**验收**：散步后左下角不再出现 `森森森森…`、`~~~~`、`====`、`体( …` 这类行。

### T4 右侧指令（已改，待验证）

**验收**：进标题页直接看到 `开始游戏/DEMO/继续游戏`；点「亲密」只列亲密类；无命中退回全部。

### T5 系统栏（已改，待验证）

`WindowInsetsControllerCompat.hide(systemBars)` + 老式 `SYSTEM_UI_FLAG_IMMERSIVE_STICKY`，每回合再压一次。
**验收**：右侧 `< □ ≡` 消失（如果 MIUI 仍显示，就是 ROM 强制导航键，非应用问题）。

### T6 背景图（等用户放图）

用户尚未放图。放好后进游戏点「背景」选文件夹即可，命名规则见上。

### T7 长期项（不在本轮）

多游戏共存、存档管理、设置页布局、用游戏 CSV 指令表替代正则分类、120fps 动效、语音/音效。

## 五、代码地图

| 文件 | 作用 |
|---|---|
| `feature/era/EraPlayScreen.kt` | 主界面：布局、状态栏调用、胶囊+子菜单、文本框清洗、日志抽屉、立绘舞台调用 |
| `feature/era/ui/EraHud.kt` | 状态栏数据模型与解析、渲染 |
| `feature/era/ui/EraSpriteStore.kt` | 资源索引（别名/裁切）、解码缓存、立绘渲染、舞台 |
| `feature/era/ui/EraCharaTable.kt` | 角色名 → 角色号（T1 就在这里改） |
| `feature/era/ui/EraBackgroundStore.kt` | 背景图 SAF + 命名解析 + 渲染 |
| `feature/era/ui/EraCommandNames.kt` | 游戏 CSV 指令名兜底 |
| `feature/era/ui/EraActionDock.kt` | 旧动作面板（已不被主界面使用，但分类关键词 `CATEGORY_KEYWORDS` / `filterByCategory` 还在被引用，**删之前先搬走这两个**） |
| `feature/era/engine/EraEngineSession.kt` | 引擎会话、按钮提取与清洗 |
| `feature/era/engine/TurnProtocol.kt` | EWP/0.3 协议解析（含 image.crop） |
| `era-engine/EraHost/Android/SnapshotJsonWriter.cs` | 宿主侧 JSON（crop 序列化） |
| `era-engine/EraHost/Android/EraSessionHost.cs` | 会话/日志（`snapshot: lines=… images=…`） |
| `era-engine/patches/eracore-mistbell.patch` | 引擎补丁 |

## 六、调试入口

| 位置 | 看什么 |
|---|---|
| 游戏内「日志」 | `图片段/解析/命中/名表`、`立绘: 名字→id`、`src:` 样本、分页原文 |
| logcat | tag `EraSprite`（找不到的 sprite 名）、`EraCsv`（角色表）、`EraBg`（背景目录） |
| 宿主日志 | `era-engine.log`：`snapshot: lines=… images=…` |
| CI 日志 | 失败时拉 `actions/jobs/<id>/logs`，搜 `^e: ` 找 Kotlin 错误 |

## 七、已知坑

1. **CI 是唯一编译手段**；本地 ktlint 查不出未定义引用，改完必须过 CI。
2. **不要在 APK 里打包图片资源**（用户明确要求用游戏自带目录）：91.8 MB → 124.5 MB 就是打包 325 个 webp 的代价。
3. 引擎的 `SegmentImage.src` 是**精灵别名**，不是文件路径。
4. eraTW 立绘走 HTML `<img>` + `SPRITECREATED`；`SETIMAGELAYER` 基本没用到。
5. 目录/文件名含日文全角字符；Android 区分大小写。
6. 改 UI 结构后先 `ktlint -F`，再确认 import 没漏（历史上三次构建失败都是漏 import / 状态声明顺序）。

## 八、产物与提交

| 提交 | 体积 | 说明 |
|---|---|---|
| `debe3a28` | 91.8 MB | 最新（构建被用户要求取消） |
| `38ed54cd` | 91.8 MB | 胶囊默认展开「全部」 |
| `df49dd59` | 91.8 MB | 胶囊+子菜单首版 |
| `a865a3bb` | 124.6 MB | 内置图片包版（已废弃） |

> 手机上最后一个可用的包是 `mistbell-era-38ed54cd.apk`（`/root/era-dist/` 里还有）。
