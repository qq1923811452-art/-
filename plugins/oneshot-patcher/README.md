# OneShot Patcher (`oneshot-patcher`)

面向 Antigravity、Codnexture、DeepSeek Harness 等 stdio 宿主的补丁工具。网页模型只需给出补丁，验证与写入由本地执行。支持一次完成，也支持按失败位置补一轮。

## 工作区和上下文恢复

- 默认保留原编辑器和侧栏。`ONESHOT_UI_MODE=disabled` 只注册打包、应用和回滚三个工具，**仍可写**。`ONESHOT_WORKSPACE_POLICY=fixed` 配合绝对路径 `ONESHOT_WORKSPACE_ROOT` 固定当前进程的物理目录；默认 `dynamic`。用独立私有 `PLUGIN_DATA_DIR`，不要把这些变量全局导出给临时副本工具。
- 新会话、上下文压缩、历史挂载和当前包发送均先 `pack_context({mode:"resume",bundle_id,workspace_root})`。除可省略的工作区外不传其他字段。仅接受 `verified`；主包或链异常、旧包未验证时重打包，不猜历史格式。先读 `bundle.path`，再按 `deltas` 的返回顺序读取；已保留且核对过的前缀只读新增部分。恢复的是本地内容，不是聊天记录或服务端缓存。
- `targets` 支持 `路径:符号`，可配显式 `slices`。锚点使用原行号，折叠段、骨架及修复 Delta 不可编辑。主包切片不能用 Delta 绕过，需扩大授权时重打包。编辑格式以实际文件为准。
- 只在可信项目上按需启用 `ONESHOT_REPO_CACHE=1`，将图索引、符号、导入、边与排名放入私有数据目录。另可设 `ONESHOT_GIT_HINTS=1` 调用本地 Git 获取变化提示；仍按内容哈希复核。持久缓存不参与写入授权，损坏时重建，不能把项目标识符当作可公开资料。
- 图缓存目录与项目不能互相包含。Android 拒绝公共存储；Linux 普通挂载点不因位于 `/mnt` 就被拒绝，仍需自行确认权限。成功写入后按最多 20 份、14 天清理图缓存。压缩钩子的原始日志可能含敏感内容，使用私有目录，按最多 100 份、7 天清理。

## 写入契约

- MCP 写入、回滚工具拒绝未知字段，包括 `edits[]`、`hunks[]` 内的拼写错误。试运行必须显式传 `dry_run: true`，不是 `dryRun`；**省略 `dry_run` 仍是实际写入请求**。优先用 `action: "modify" | "create" | "delete"`；旧的 `create_file`、`delete_file` 布尔值不得彼此冲突或与 `action` 矛盾。
- 绑定带完整性校验的主包时，编辑器按主 XML 拒绝修改、删除或覆盖 Tier 2 骨架，显式 SHA 和追加 Delta 也不能提升权限。要改该文件，必须重新打包为可编辑目标。需要任一文件失败时整批不写，请传 `atomic_all: true`。通用编辑器仍允许新建文件，不是仅允许指定路径的严格验证器。
- 替换已有文件时只用同目录临时文件重命名。`EBUSY` 和 `EPERM` 最多尝试三次，每次重验目标。`EXDEV` 直接失败，不复制覆盖；若已写入的文件无法安全恢复，检查 `RECOVERY_REQUIRED`，不要假定已回滚。
- 回滚建议同时传 `workspace_root` 和 `batch_id`。动态模式校验显式项目，省略项目时兼容按批次回滚；固定模式始终校验进程绑定，侧栏工作区只读。`force` 不绕过项目归属。
- 原生 Hashline 在同一边界先输出插入行，再输出替换结果；同点插入保持请求顺序。Raw 的 `@@AFTER` 仍保留后继行，不接受交叠。切片支持单个 UTF-8 BOM，拒绝重复 BOM 和混合换行。

## 异常中断

启动时仅向标准错误报告当前默认工作区的候选事务；其他项目用明确路径扫描。先停掉同一项目的其他写入，检查快照，再决定是否恢复。以下命令从插件目录运行：

```sh
node server/recover.mjs scan "$WORKSPACE" "$PRIVATE_DATA"
node server/recover.mjs inspect "$WORKSPACE" "$PRIVATE_DATA" "$BATCH_ID"
node server/recover.mjs recover "$WORKSPACE" "$PRIVATE_DATA" "$BATCH_ID"
```

扫描不是写入许可，活跃事务也可能出现在结果里。`inspect` 不修改项目，`recover` 重新加锁检查，只处理未完成事务，不支持强制覆盖。外部保存、权限变化、备份损坏或归属不明时先人工检查。正常已提交的批次使用 `rollback_patch`，不是中断恢复。

有冲突时退出码为 2，输出总数及最多 50 条相对路径和原因分类，无法安全显示的路径为 `null`。其他拒绝退出码为 1。竞争者默认在 3 秒后可尝试回收零字节锁，非空残缺锁仍等待 60 秒；不会仅因锁旧而抢占有效活进程。

## 核心能力

1. **阶段一 · 0-Token 确定性打包引擎 (`pack_context`)**
   - 内置原生 `@vscode/ripgrep` 初筛（`discover` 模式零源码灌入）
   - `web-tree-sitter` + `tree-sitter-wasms` 多语言 AST 依赖图（Kotlin / Java / TS / TSX / JS / Python / C / C++ / C# / Go / Rust 等）+ PageRank 全局 Repo Map + Tier 2 函数体骨架折叠
   - `.gitignore` + 重型构建目录排除 + 敏感文件拦截（`.env` / `*.pem` / `*.jks` 等）与行内密钥自动脱敏
   - Token 预算告警与自动降级（默认 `35K`、软告警 `50K`、硬上限 `85K`）
   - **按文件切换编辑格式**：`auto` 按各文件实际展示的行数判断，默认阈值 `2000`。同一包可混用两种格式，以各文件的 `format` 为准，混合时需指定 `edits[].format`。
   - **Append-Only Delta 追加模式**（`append_to_bundle_id`）：父包字节级不可变，便于复用原前缀，不保证服务端缓存命中。

2. **阶段二 · 主力单轮决策与轻量子智能体**
   - `/oneshot-patch` 渐进加载技能（`skills/oneshot-patch/SKILL.md`）+ 精简协议规则（`rules/AGENTS.md`）
   - `agents/context-curator.md`（`model: flash` 只读策展，仅返约 100 Token 文件系统指针清单）
   - `agents/patch-fixer.md`（`model: flash` 仅建议局部修复，不直接修改文件）

3. **阶段三 · 0-Token 确定性原子落地与回滚 (`apply_patch_batch` / `rollback_patch`)**
   - 文件级 SHA-256 + Selective Hashline 行级 CRC32 乐观并发锁（并发改写立刻返回 `STALE_CONFLICT`）
   - 四级渐进模糊匹配（精确 → 去尾空 → 忽略缩进并自动保留原文件 Tab/空格风格 → Middle-Out Levenshtein `≥ 0.92` 唯一最优）
   - 内存 Tree-sitter 语法预检（拦截新引入的 `ERROR`/`MISSING` 节点，落盘前拒写）
   - `apply_patch_batch` 正常返回的 `syntax_checks` 按处理顺序记录 `{path, status}`。未改动的文本也记录，最终删除或提前拒绝的文件不记录。它不是提交清单。
   - `ok` 表示相对原文未检测到新增语法错误，`syntax_error` 表示检查未通过。`unsupported_language`、`parser_unavailable`、`parse_error`、`skipped` 均表示没有完成检查；这四种状态中，严格模式仅将 `parse_error` 计入语法错误。
   - 原子影子快照（`${PLUGIN_DATA}/snapshots/<batch_id>/`）+ 原子落盘 + `rollback_patch` 一键字节级回滚

4. **日志压缩钩子与侧栏可视化面板 (MCP App)**
   - `hooks.json` 通过 Antigravity 原生 `PreToolUse` `overwrite` 自动包装冗长的测试/构建命令，保留完整原始日志落盘与精确退出码，同时剥离大量通过日志以省 Token（设置环境变量 `ONESHOT_DISABLE_LOG_COMPRESS=1` 可临时关闭）
   - 侧边栏 `+` 菜单与左侧全局栏 **OneShot Packer** 可视化选文件、切 Tier 1/Tier 2、实时看 Token 预算、一键挂载指针或回滚快照

## 可选的严格模式

配套 Raw 适配器的 `bind.mjs` 可为本地主包创建私有计划，`host-config.mjs` 只预览配置。独立的 `strict.mjs` 默认只允许 `verify_reply` 在临时副本试写，不运行测试、不提交源码；本地显式加 `--share-context` 才能读取已授权片段。Raw 的 `@@BLOCK` 可用一个起始锚点替换同一可见区间内的完整函数。

默认编辑器 `server/index.mjs` 仍有写入、回滚及 UI 权限。需要只验证时请使用独立入口，避免向同一模型同时开放原编辑器和其他写入工具。详见 Raw 适配器的 `README.md`。

独立包从包根运行 Raw 脚本；仓库补丁版从插件的 `raw/` 运行。`flow.mjs` 可以把语法或已批准测试的失败反馈接入只读 Delta；只有本地显式 `apply`、批准精确的回复字节、受限测试通过且再次校验成功，才会经此流程提交源码。`usage.mjs` 仅读取宿主提供的计量数据，不接管模型请求。

核心编辑器和预检要求 Node.js 22+；这不保证能执行受限测试。先用 `npm run check:runner` 在插件根目录查看缺失的运行时标志。本机验收环境为 Node.js 26.15.0。缺少网络权限控制等能力时，受审执行返回 `TEST_UNAVAILABLE`，不会给子进程授予网络权限或退回无限制执行。`STAGED_ONLY`、测试跳过均不代表受审执行通过。Node 权限限制不是面向不可信代码的安全沙箱。

## 常用测试与构建命令

```powershell
# 只在修改侧栏源码后重新打包，并将生成的 HTML 一并纳入变更
npm run build:ui

# 只读检查 UI 产物、运行 test:core 和 test:raw。不要在 CI 检查前自动重建。
# 真实仓库测试需要 ONESHOT_REAL_REPO 指向 Mistbell Tavern 根目录，否则跳过。
# 具备硬链接能力的验收机可设 ONESHOT_REQUIRE_HARDLINKS=1，禁止跳过 V05b。
npm test
```
