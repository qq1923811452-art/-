# OneShot Patcher (`oneshot-patcher`)

Google Antigravity 原生“预打包—单轮决策—零 Token 落地”混合三段式省流插件。

## 核心能力

1. **阶段一 · 0-Token 确定性打包引擎 (`pack_context`)**
   - 内置原生 `@vscode/ripgrep` 初筛（`discover` 模式零源码灌入）
   - `web-tree-sitter` + `tree-sitter-wasms` 多语言 AST 依赖图（Kotlin / Java / TS / TSX / JS / Python / C / C++ / C# / Go / Rust 等）+ PageRank 全局 Repo Map + Tier 2 函数体骨架折叠
   - `.gitignore` + 重型构建目录排除 + 敏感文件拦截（`.env` / `*.pem` / `*.jks` 等）与行内密钥自动脱敏
   - Token 预算告警与自动降级（默认 `35K`、软告警 `50K`、硬上限 `85K`）
   - **编辑密度自动切换**：Tier 1 目标总行数 `≤ 2000` 自动启用 **Selective Hashline**（仅给待改文件加 `行号:2位CRC32|` 锚点，只读依赖零锚点税）；`> 2000` 自动切回零输入税 `SEARCH/REPLACE`
   - **Append-Only Delta 追加模式**（`append_to_bundle_id`）：父包字节级不可变，保住 KV 提示词缓存前缀

2. **阶段二 · 主力单轮决策与轻量子智能体**
   - `/oneshot-patch` 渐进加载技能（`skills/oneshot-patch/SKILL.md`）+ 精简协议规则（`rules/AGENTS.md`）
   - `agents/context-curator.md`（`model: flash` 只读策展，仅返约 100 Token 文件系统指针清单）
   - `agents/patch-fixer.md`（`model: flash` 局部失配微创修复）

3. **阶段三 · 0-Token 确定性原子落地与回滚 (`apply_patch_batch` / `rollback_patch`)**
   - 文件级 SHA-256 + Selective Hashline 行级 CRC32 乐观并发锁（并发改写立刻返回 `STALE_CONFLICT`）
   - 四级渐进模糊匹配（精确 → 去尾空 → 忽略缩进并自动保留原文件 Tab/空格风格 → Middle-Out Levenshtein `≥ 0.92` 唯一最优）
   - 内存 Tree-sitter 语法预检（拦截新引入的 `ERROR`/`MISSING` 节点，落盘前拒写）
   - 原子影子快照（`${PLUGIN_DATA}/snapshots/<batch_id>/`）+ 原子落盘 + `rollback_patch` 一键字节级回滚

4. **日志压缩钩子与侧栏可视化面板 (MCP App)**
   - `hooks.json` 通过 Antigravity 原生 `PreToolUse` `overwrite` 自动包装冗长的测试/构建命令，保留完整原始日志落盘与精确退出码，同时剥离大量通过日志以省 Token（设置环境变量 `ONESHOT_DISABLE_LOG_COMPRESS=1` 可临时关闭）
   - 侧边栏 `+` 菜单与左侧全局栏 **OneShot Packer** 可视化选文件、切 Tier 1/Tier 2、实时看 Token 预算、一键挂载指针或回滚快照

## 常用测试与构建命令

```powershell
# 重新打包侧栏 MCP App 单文件 HTML
npm run build:ui

# 运行全套单元测试、MCP 协议测试与真实仓库验证
npm test
```
