# OneShot Patcher 维护笔记：反直觉设计、历史踩坑与回归判据

适用基线：**v1.2.0（48C，含 48A、48B）**。面向改代码、审 PR 和排查误报的人或模型。路径从仓库的 `plugins/oneshot-patcher/` 起算。使用说明见 [插件 README](../plugins/oneshot-patcher/README.md)，离线补丁协议见 [Raw README](../plugins/oneshot-patcher/raw/README.md)。

**这不是误报白名单。** 先确认入口、输入、版本和实际结果。若当前行为违反下列边界，照常报告；若只是希望改变兼容策略，单列为设计建议。下文的数字、阈值和测试名用于定位这个版本，不是永久规范。

## 先用一分钟分流

按症状跳到对应小节即可。模型只拿到源码切片时，先补读负责决定行为的调用方和被调函数，不要从一条局部判断推导整个入口的行为。

| 看到的现象 | 先查什么 | 值得报回归的例子 |
| --- | --- | --- |
| 指定了几行却收到全文 | §1–2：是另一个裸目标，还是同一路径的切片失效？ | 显式错键被忽略，仍发布了包 |
| 公共依赖分数低、概率行和小于 1 | §3–4：`graphRanks` 把扣掉的概率送去了哪里 | 总质量丢失，或换种子仍沿用旧排名 |
| 搜不到文件、`cases: 0` | §4–5：查询模式、目标、扫描上限、测试是否已被手选为骨架 | 同一夹具中绑定明确、预算充足的断言消失 |
| 打包估值比预算大 | §6：普通预算、预警、硬上限分别是多少 | 超过有效硬上限仍发布 |
| 看到源码却不能改 | §7：主 XML 的 `tier`、逐文件 `format`、原始分段 | 主包骨架因新 Delta 或显式 SHA 变成可写 |
| `verified` 后写入仍冲突 | §8：包完整性和当前磁盘版本是两次检查 | 外部保存被静默覆盖 |
| `applied_files` 非空却没落盘 | §8–9：`dry_run`、`status`、`batch_id`、执行入口 | 试运行改了项目文件 |
| 代理能启动，或 UI 已禁用 | §10：实例实际工具集和服务入口 | 声称只有验证权限的入口实际注册了编辑工具 |
| 失败栈在测试夹具里 | §11：区分准备、功能断言、环境跳过 | 尚未运行的断言被计作通过 |

一个好用的判断顺序：**检索决定先看谁，打包决定实际看见什么，授权决定能改哪里，提交回执才说明是否真的改了。** 不要用上一层的结果替下一层作证明。

## 1. 两个 `auto`，三种符号定位

`strategy:"auto"` 决定**选哪些材料**；`format:"auto"` 决定**每个文件用什么编辑格式**。只传后者不是自动选材。`task` 只给编辑器的自动 `pack` 做中英文关键词匹配，不解释否定句，不从描述里提取新目标。两个符号来自同一文件也不等于跨文件。显式布尔值优先，不能用 `value || defaultValue` 吃掉 `false`。

| 路径 | 反直觉但有意的行为 |
| --- | --- |
| `analyzeFileAst` | 图索引的符号遍历遇到 `depth > 4` 就停。不是整套解析器的深度上限，也不能据此断言深层函数不存在。 |
| 手动 `findSymbolLineRange` | 索引首个同名命中会向前后各补 2 行，找不到还有文本兜底。第 1、2 行各一个函数时，第 3 行注释可能真的在包里。不能拿函数体行数直接写断言。 |
| 自动 `exactSymbolMatches` | 另走有界的全树查找，只取唯一声明的完整物理行，不补上下文。重名、同一边界行夹带其他语句或无法证明范围时拒绝；不降级成模糊命中或全文。 |

**踩坑：** 手动符号周围的上下文可见，不代表那里每个同名函数都成了本次测试或调用分析的焦点。也不要把 Scout 的严格选材条件、侧栏的输入限制和编辑器直调的兼容规则机械合并。

定位：[treesitter.mjs](../plugins/oneshot-patcher/server/lib/treesitter.mjs) 上述三个函数；[packer.mjs](../plugins/oneshot-patcher/server/lib/packer.mjs) 的 `autoOptions`、`groupTargets`、`contractFocus`。回归：`test/strategy.test.mjs` 的 `48B: exact one-file scope`、`48B: ambiguous`，`test/packer.test.mjs` 的 `symbol padding is not focus`。

## 2. 切片是约束，不是尽量满足的建议

下面假设两个文件存在且行数足够，预算充足。这个请求只切第一个文件，第二个文件保持全文，**不是漏裁**。

```json
{
  "mode": "pack",
  "strategy": "auto",
  "targets": ["src/Api.kt", "src/Types.kt"],
  "slices": {"src/Api.kt": [[40, 52]]}
}
```

- 使用原文件 **1 基、两端包含**的行号。上例 `Api.kt` 应显示 13 行。键使用完整项目相对路径，不带 `:symbol`。同一目标给出显式区间时，编辑器核心优先用区间。
- **省略 `slices` 与传 `{}` 不等价。** 把上例键换成 `Api.kt`、给空列表、混入一个未选路径或整段落在文件外，都应拒绝且不发布。不要捕获错误后去掉切片重试。Raw 重建纯全文请求时也应省略空映射。
- 手动核心兼容起点 0 或末端越界但与正文相交的旧请求，裁到边界并提示；自动模式要求范围在正文内、不交叠、每文件至多 128 段，切片必须用 Hashline。侧栏可以比手动核心更早拒绝输入。
- 主包其他文件的精确只读摘录用 `reference_slices`，不能与目标或手选骨架重复。追加时显式 `slices` 必须匹配**本次实际追加**的文件，错键不能改变父包和链。
- 编辑器 `pack` / 侧栏看 `target_stats`，不是请求里的 `targets`。`sliced:true` 表示用了区间，不保证省行；重复展示的行逐次计数，间隔标记不计。最终降成骨架的不算可编辑目标。整篇达到 300 行会提示复用，不是自动截断点。

**历史复现，不是对旧请求的猜测：** 2,430 行夹具分成 `1–1220` 和 `1221–2430`。手动与自动各测空映射、短文件名错键和正确路径。8 次错误应无新包；4 次正确请求恢复后只能看到对应半段。不能仅断言请求发出成功。

定位：`normalizeSlicesMap`、`checkTargetScope`、`checkSliceBounds`。回归：[strategy.test.mjs](../plugins/oneshot-patcher/test/strategy.test.mjs) 的 `48C:`，以及 [host.test.mjs](../plugins/oneshot-patcher/test/host.test.mjs) 的 `48C: stdio`。

## 3. 为什么 PPR 的一行概率故意加不到 1

有已索引任务种子时，图排名既看正向依赖，也看反向调用。先按未惩罚的权重分配，再对**目的节点**降权。`unrelated` 是当前图中来自非种子节点的入边数，不是语义相似度。

```text
penalty(v) = 1 / sqrt(1 + unrelated(v))
total(u)   = 正向边数 + 0.45 × 反向边数
share(u,v) = 方向权重 × penalty(v) / total(u)    # 有边时；方向权重为 1 或 0.45
loss(u)    = max(0, 1 - sum(share(u,*)))         # 无边时为 1
```

**最小反例：** 某节点只有一条正向边，没有反向边，指向的公共工具有 3 个非种子入边。该边只拿到 `0.5`。若再用惩罚后的行和归一化，`0.5 / 0.5 = 1`，叶子节点的 Hub 惩罚就被完全抵消了。

`graphRanks` 将 `0.85 × 当前节点质量 × loss` 加回重启池，再和常规重启质量一起分给种子。检查的是**迭代后全图质量约为 1**，不是每行强行补满。没有种子时改走普通正向 PageRank。`getNeighbors` 另按一跳候选打分；远处文件有正排名不代表应被装包，更不代表可写。

回归：[graph.test.mjs](../plugins/oneshot-patcher/test/graph.test.mjs) 的 `graph: task-specific ranks damp hubs`。其中 `a.js` 依赖 `b.js`、`c.js`，`entry.js` 调用 `a.js`，另有 20 个文件指向 `b.js`。期望邻居顺序是 `c.js → entry.js → b.js`。

## 4. 检索、缓存和覆盖率不是同一件事

- `discover` 中非空 `queries` 优先，走旧 OR；单个非正则 `query` 才走混合检索。`regex:true` 不是混合搜索。底层预筛命中还要复核文件；内容通道失败时丢弃不完整结果再回退，不能拼两套半成品。
- `auto_deps:false` 不等于完全不建图：手动模式下 Repo Map 也需要图。若既不需要自动邻居也不要地图，同时设 `skip_repo_map:true`。测试或生产契约仍有自己的扫描，不属于这两项。
- `list_truncated`、`search_truncated`、`result_truncated` 分别指文件枚举、候选搜索、返回条数受限。`low_confidence` 也要单看。`coverage` 的 `eligible_static_only` 只谈符合条件的静态分析，`complete` 不证明运行时调用链完整。
- 图缓存是可选加速，不是文件可信证明。Git 状态、大小、mtime 都不能替代内容哈希。JS 换种子可能复用边但不能复用旧个性化排名；JVM 同包推断本身依赖种子，换种子还可能要撤掉旧边。缓存丢失、损坏或不可用时可以重建。
- **先隔离，再扫描。** 开启相关证据功能后，受保护的候选先从普通图通道分离，必要时关闭全仓反向搜索。测试没入选、超过扫描上限或解析失败，不代表可以再从热缓存、Repo Map 或自动骨架把它捞回来。只在最终 XML 过滤已经太晚。

回归：`test/graph.test.mjs` 的 `same-size preserved-mtime`、`changing a JS seed`、`changing a JVM seed`；[packer.test.mjs](../plugins/oneshot-patcher/test/packer.test.mjs) 的 `discover: failed content channel`、`B2: graph partition`。冷热对比要固定输入、根目录、限额和种子；比较不同新包时只归一化确知变化的包 ID，不要删掉路径、次序、范围和权限差异。

## 5. 自动契约只收有依据的原文，不执行测试

`selection_plan` 说明**选择了哪些策略**，不是成功提取清单。区分字段缺失、开关开启但 `cases:0`、真的拿到断言。`contract_stats.files > 0` 也可能只有类型形状、`calls:0`。曾有发送失败调查选中了发送前准备文件，拿到了类型却没拿到重试调用点；这时要找实际调用方，不能凭文件名宣布已经定位。

### JS/TS 和 Kotlin 都有意少猜

- `test_hint` 是字面排序线索，不会让无关用例变合格。手选测试文件为普通骨架会折叠方法体并占用该路径，想看断言时不要先把它塞进 `skeletons`。
- JS/TS 的 `traceArgument` 只追可证明的绑定和唯一返回，最多追 4 次工厂调用。动态属性、已变更的来源、多个候选不靠猜。这里的 4 与图索引的 AST 深度 4 **不是同一个限制**。
- Kotlin 不能按文件名或同包字符串直接配对。要看模块、导入和别名、接收者、声明可见性、局部遮蔽及 `when` 分支证据。`mentioned_refs` 指 JS/TS 导出或 Kotlin `.kt` 顶层声明，不是任意全文搜索。
- Kotlin 生产契约与测试契约共享目标快照和一次契约解析；`collectKotlinContracts` 会原地标注声明图，所以通过 `structuredClone` 隔离。**不要删克隆，也不要改成读第二遍文件。** 单次契约解析不等于导航、语法检查和整次打包只能解析一次。
- Tree-sitter 的语言加载、解析器和语法树不是同一生命周期。并发加载共享进行中的 Promise，失败要允许重试；解析失败要丢弃坏解析器，每次产生的树仍需释放。不要让已释放树的节点进入跨请求缓存。见 `test/packer.test.mjs` 的 `transient initialization` 和 `parallel parsing`。
- JS/TS 与 Kotlin 测试共享 32 个扫描名额、最多 3 个测试文件，每文件最多 3 个用例。读取失败消耗扫描名额；`testOrder` 却只有在完整用例装入后才记语言轮次。必要 helper 与用例一起试装，不能留下半截断言或孤立 helper。

### Kotlin 里曾经误判的几种写法

| 形状 | 必须保留的区别 |
| --- | --- |
| 紧凑 `class_body` 的 `hasError` | 当前语法树偶尔在真实 `}` 前报虚拟分号问题。局部容错要验证闭合与节点，不能全树一票否决，也不能吞掉真实 `ERROR` 或缺失分隔符。 |
| `val String.step: Int get() = 9` | 扩展属性不占用裸调用 `step()`；`"x".step` 也不能证明调用了目标函数。普通属性的类型或初始化式里有点号，不代表它是扩展属性。 |
| `val f = f()`、`when (val x = …)` | 绑定在初始化表达式之后生效。中缀操作符名不是对同名局部值的一次读取。 |
| 分开的 `import_list`、别名、`@[...]` | JUnit 识别要看所有相关导入和整组注解；不能只取第一个，也不能只按 `Test`、`Disabled` 短名认定。 |
| `assertThrows`、`Test.None` | 真正执行的块才是证据，消息供应器不是。`ThrowingRunnable` 要解析到正确绑定；`None` 即使用别名也不是预期异常。 |

回归：`test/packer.test.mjs` 搜 `source contracts:`、`Kotlin contracts:`、`B2: only one contract parse`、`B2: V3` 至 `B2: V5`。改解析器时至少保留一对「应该命中 / 形似但不能命中」夹具。

## 6. 预算与导航：选择顺序不等于输出顺序

**三条线。** 默认普通预算 35,000、软告警 50,000、服务端硬上限 85,000，可配置。显式材料可能超过普通预算；硬上限不能由调用方抬高。必要时可以裁骨架、去地图，或在允许时降级非首个未切片目标；仍超限则拒绝发布。Delta 看整条链的累计估值。

**两套数字。** `token_count` 是 XML 估值。`token_advisory.estimated_tokens = token_count + 2 × hashline_rows` 只作预警，不回灌旧裁剪逻辑。两个 `over_*` 标志独立按严格大于判断。只数最终可编辑 Hashline 行的实际出现次数，包括真实空行和保留的脱敏行；不数骨架、间隔标记或 CDATA 包装。两者都不是模型账单。

**试装不能只加正文长度。** 自动模式在基础选材后依次给显式只读摘录、测试契约、生产契约、导航留位，再试装可选图骨架。手动模式保留原有装配逻辑。计价要考虑整个序列化结果，包括转义、标签和旧提纲替换。显式只读摘录放不下时不能悄悄少装几段。

**导航先保解释力。** `sliceNavigation` 优先补「看见函数体却没看见声明名」的外围签名，按独立缺头段数、签名信息和距离等排序；同条件偏向更近的内层。`addNavigation` 先做能省空间的替换，再按优先级分别给各文件轮次，最终按稳定顺序渲染。不能用全文件总下标代替每档轮次。`calls_outside` 只统计同文件可证明的直接调用，`unknown` 不等于 0。

回归：`test/packer.test.mjs` 的 `A3:`、`navigation:`、`reference budget`，`test/strategy.test.mjs` 的 `48B: a tight budget`。**加导航后不应扩大授权，或改变先前已选证据的计价。**

## 7. 看见了不一定能写：主包、锚点和文件字节

1. **先说清入口。** 通用编辑器允许新建文件，不是封闭路径验证器。绑定有完整性记录的主包时，`readEditorRestrictions` 从已核验的主 XML 读取骨架与切片限制，不靠候选列表或可更新的元数据。主包骨架不能被删除、覆盖或用 Delta、显式 SHA 提权。需要编辑就重新授权打主包。
2. **区分展示和强制限制。** `format:"auto"` 按每个文件实际展示行数选择，默认超过 2,000 行转 `search_replace`。同包可混用，回写看 `edits[].format`。手动 SEARCH/REPLACE 的 `ranges` 是展示范围，不提供切片 Hashline 的行级强制边界。需要这种边界时不要依赖展示裁剪；Raw 也不接受 SEARCH/REPLACE 目标。
3. **两端可见不等于中间授权。** 原始显式段 `[2,3]`、`[4,5]` 即使相邻也不能用一个 hunk 改 3–4 行；第 3 行后插入同样不行。插入要求后继行仍在本段，真实 EOF 例外。导航可以合并区间算覆盖率，授权解析不能照搬。重叠或脱敏导致无法可靠还原锚点时，保留受限路径、不给可写锚点，不得当作无限制文件。
4. **两位行哈希只是定位提示。** `lineHash2` 对去首尾空白的行取 CRC32 低字节。不能单独证明文件版本或权限；切片还核对整文件 SHA、可见原行和分段。文件没换行结尾时，删除最后一行可能连带改变前一条隐藏行的换行；删除与替换为空白行不同。
5. **不要为“清理格式”改隐藏字节。** 切片保留单个 UTF-8 BOM、统一的 CRLF 或 LF，拒绝重复 BOM、混合行尾等无法安全重写的情况。末尾换行不凭空多算一行，切片末尾真实空行却必须有锚点。多行密钥先按原始行脱敏再切片，不能把整块压成一行。不能将脱敏占位符当作新源码写回。
6. **这里解析的是插件自己的规范 XML。** `parseMain` 按结构消费 CDATA、解码属性并检查尾部。源码示例里可以出现看似真的 `<file>`。不能全局正则搜标签拿授权，也不能只改生成器就给 XML 增加字段或调整顺序。`target_stats` 和预算预警在 JSON 回执里，不是 XML 新授权。

定位：[visible-grants.mjs](../plugins/oneshot-patcher/server/lib/visible-grants.mjs)、`hashline.mjs`、`secrets.mjs`。回归：[slices.test.mjs](../plugins/oneshot-patcher/raw/slices.test.mjs) 的 `Y02`、`Y04`、`Y06`、`Y10`–`Y13`，`test/host.test.mjs` 的 `fixed editor`、`editor restrictions`。

## 8. 恢复、并发和落盘分别证明什么

**恢复的是包，不是整个会话。** MCP `resume` 只传 `mode`、`bundle_id` 和可选 `workspace_root`。核对物理项目、ID、`integrity_status:"verified"`、主 XML 摘要和有序链指纹。新包交接应无 Delta；历史包按返回顺序读主包再读增量。不自行排序、修复坏链或猜最近一个包。旧包兼容读取不等于已验证。

**父 XML 不变，链和磁盘可以变化。** `append_delta` 追加新文件和链记录，不重写父 XML。`need_files` 默认不是只读请求，只补阅读材料请显式用 `delta_tier:"skeleton"`。修复 Delta 不授予文件权限。`verified` 不是当前源码没变、服务端缓存命中或已经获准提交的证明。

**不要合并不同的基线规则。** 未给显式 SHA 时，单项 `edits[].delta_id` 必须覆盖那一个文件且有记录哈希；顶层默认 `delta_id` 未列出某文件时可继续查其可信基线。受旧无哈希 Delta 影响且基线不明的文件不能猜版本。同一文件多条编辑要合组检查，冲突的预期 SHA 不是「最后一个赢」。

| 结果或选项 | 正确解读 |
| --- | --- |
| `dry_run:true`、`DRY_RUN_OK` | `applied_files` 是拟变更清单，未写项目。省略 `dry_run` 是实际写请求；`dryRun` 是错键，MCP 写工具应拒绝。 |
| `atomic_all:true` | 要求任一失败整批不写。普通编辑器默认不等价；`PARTIAL_FAIL` 要查实际清单。`STALE_CONFLICT` 会阻断整批，语法失败默认也阻断。 |
| `syntax_checks` | 记录走到语法检查阶段的文件，包括内容未变者；最终删除或提前拒绝者可缺席。不是提交清单。 |
| `ok` / `syntax_error` | 同一语法比较前后树，检查新增错误特征、数量增加和错误跨度恶化。允许旧 AST 怪癖，不等于编译或测试通过。 |
| `unsupported_language` / `parser_unavailable` / `parse_error` / `skipped` | 均未完成检查。编辑器 `strict_syntax_check` 在这四者中只额外拦 `parse_error`；受审 Raw 提交要求更严格。不要混同独立 Strict MCP。 |
| `RECOVERY_REQUIRED` | 不能宣称自动恢复成功。先停并检查未完成事务；已提交批次的回滚是另一条路径。 |

**重复检查不是无用 I/O。** `discover` 可以展示用户路径，主包绑定物理根。等待解析、加锁、重试 rename 期间，外部编辑器仍可能保存。受限读取会对比路径与打开的文件描述符、读前读后的身份和大小。`size + 1` 是多探测一个字节确认 EOF；Raw 的 `bound-file` 还要求单硬链接，不能把它与编辑器的 `readEditableSource` 当成重复实现。相同路径、mtime 甚至相同内容都不能证明另一个批次的文件属于本次回滚。

替换已有文件走同目录临时文件重命名，`EXDEV` 不退化为复制覆盖。`EBUSY` / `EPERM` 重试前重验目标。多文件提交靠逐文件替换、事务记录和补偿，不是整个目录瞬间原子切换。零字节残锁与非空残锁等待不同，不能因锁龄大就踢活进程；`force` 也不取消项目归属检查。

定位：[applier.mjs](../plugins/oneshot-patcher/server/lib/applier.mjs)、`locks.mjs`、`bound-file.mjs`。回归：`test/applier.test.mjs`、[recovery.test.mjs](../plugins/oneshot-patcher/test/recovery.test.mjs)、`test/regression.test.mjs` 的 `H01`、`H02`、`G01` 及 `per-edit delta_id`。

## 9. Raw 文本协议故意比原生编辑器更窄

- 原生 Hashline 在同一边界先插入再替换，同点插入保序。原生整文件支持顶部插入 `0:00`，不能照搬到可见切片或 Raw。Raw 的 `@@AFTER` **同时占用锚点和后继行**。例如插入在第 10 行后又替换第 11 行，Raw 拒绝是为了避免顺序歧义，不是 off-by-one。
- Raw 同一路径只出现一次 `@@FILE`，正文不回显行前缀；缩进后以 `@@` 开头的源码要转义成 `@@@@`。删除用 `@@DELETE`，替换为空白行要保留真实空行。不要对整份回包做 `trim()` 或自动加 Markdown 围栏。
- `@@BLOCK` 是 Raw 在绑定原文上展开的完整声明替换，不是编辑器字段。声明必须完整落在一个可见段中，包含归属的装饰器或注解。二次解析是边界确认，不要换成数花括号。
- 副本预检在首次异步等待前固定输入字节。源与副本分别校验，只替换初始 `@@BEGIN` 的本地 ID，不全局替换正文。即使可见区相同，隐藏字节变化也能使请求失效。
- `STAGED_ONLY` 仅表示在临时副本预演，副本丢弃；`DONE` 表示受审测试通过，仍未写源码；本地 `flow.mjs apply` 的 `APPLIED` 加批次号才表示该流程已写入。`@@FIX` 只修指定槽位，回复字节变化后要重新审阅，不能沿用旧批准。

回归：`raw/raw.test.mjs` 的 `P25`、`U02`、`U08`，`raw/blocks.test.mjs`、`raw/replica.test.mjs` 的 `R02`–`R04`、`raw/flow.test.mjs`。回执缺少源码片段、绝对路径或文件级失败的具体 `hunk_index` 可能是刻意保密或无法准确归因；真正的索引 `0` 不能被当作空值丢掉，见 `raw/receipt.test.mjs`。

## 10. 宿主与侧栏：能调用不代表已隔离

| 入口 | 实际约定 |
| --- | --- |
| [编辑器](../plugins/oneshot-patcher/server/index.mjs) | `ONESHOT_UI_MODE=disabled` 仍有打包、应用、回滚三个工具。`fixed` 固定项目，不是只读。 |
| [Scout](../plugins/oneshot-patcher/server/scout.mjs) | 单独固定项目，只提供 `discover` / `pack`，会在私有目录建包，不写项目、不清理编辑器历史。不默认全局注册。 |
| [Strict](../plugins/oneshot-patcher/raw/strict.mjs) | 默认仅 `verify_reply`；本地显式 `--share-context` 才增加 `read_context`，只分享既有可编辑段，不分享骨架、导航、只读测试证据或任意路径。 |

**真实宿主踩坑：** 曾把运行时注入的 `call_mcp_tool` 写进持久代理的 `tools`，启动时得到 `unknown component`。临时代理打开全部 MCP 后能打包，但也看见应用和回滚工具。禁用原生写工具没有解决这件事。反过来，配置只写 `send_message`、代理自报或成功回传编号，也不能证明运行时只有消息权限。

`context-curator` 的 `ISOLATION_UNCONFIRMED` 是按约定停止，不是让维护者删掉检查。隔离无法证实时，新任务由主会话自己选材；已经可能出包但指针丢失时停止核实。不要让模型靠猜历史包或开放全部 MCP 解决交接。**安装目录、工具注册、旧进程实际加载的 schema 是三份不同证据。**

侧栏代码中有几处很像可以删掉的重复防护：

- `buildArguments` 必须先校验高级输入，再递增 `packSeq`。本地 JSON 写错没有发请求，不该让正在核验的挂载失效。只重建允许的字段，不能展开任意 JSON。测试要看原始参数，JSON 往返会掩盖对象原型差异。
- `hydrateFromResult` 要区分请求根和宿主解析后的实际根。先拒绝过期响应；同根时较新历史胜出，真切根时不能让旧根的 `historySeq` 吞掉新根的历史。
- `publishPointer` 在恢复后和排队发布时都要检查是否仍然有效。`scanWorkspace` 还要处理 `isError:true` 且正文不是 JSON 的响应，结束忙碌状态并清掉过期提示。晚到的旧失败不能盖掉新结果。
- MCP 行号对用定长数组加校验，不要只看本地解析就换成 tuple。改 schema 后检查真实 `listTools()` 的 JSON Schema 和 stdio 调用。改 UI 时修改源文件并重新生成产物，不手改 `ui/dist/packer.html`。

回归：[packer-client.mjs](../plugins/oneshot-patcher/ui/packer-client.mjs) 对应 `test/host.test.mjs` 的 `UI drops late resume`、`A3:`、`48B:`；另见 `test/scout.test.mjs`、`raw/strict.test.mjs`。模拟侧栏通过不能替代真实宿主权限证明。

## 11. 怎么验证一条可疑结论

在**依赖已就绪的插件副本**根目录运行，不在业务仓或正式安装上试写。按改动选组；下面的短测不是全量验收。Windows PowerShell 如有脚本策略限制可用 `npm.cmd`。

```sh
# 切片、选材、侧栏与代理入口
node --test test/strategy.test.mjs
node --test --test-name-pattern="48B|48C|A3: sidebar slices|A3: strict app" test/host.test.mjs
node --test test/scout.test.mjs

# 排名、语言证据、授权和恢复
node --test test/graph.test.mjs
node --test --test-name-pattern="B2:|Kotlin contracts:|A3:" test/packer.test.mjs
node --test --test-concurrency=1 raw/slices.test.mjs raw/strict.test.mjs test/recovery.test.mjs

# 发布前：先查已提交 UI，不能预先重建来掩盖产物漂移
npm run check:ui
npm run check:runner
npm test
```

- `check:runner` 只检查运行时标志。满足核心 Node 版本不等于能运行受审测试；缺能力应报 `TEST_UNAVAILABLE`，不要退回无限制执行。日志压缩 Hook 故意不返回 `decision`，也跳过复杂串联命令；它不负责授权。
- Windows 曾在创建符号链接或 Junction 夹具时遇到 `EPERM`，Android 曾在 `V05b` 创建硬链接时遇到 `EACCES`。**按原始失败或跳过记录，功能断言未执行就是未验证。** 不要把环境问题计作通过，也不要把插件在真正读写阶段的同名错误一律归咎于环境。
- `ONESHOT_REAL_REPO` 未配置时真实仓用例会跳过。副本、抽样仓、真实宿主、真实业务仓分别报告。PowerShell 读取中文 JSON 要明确 UTF-8；先对比文件字节，再判断是否写坏。

### 建议的审查记录

```text
入口和基线：编辑器 / Scout / Strict / Raw / 侧栏；源码、安装版还是运行中服务？
最小输入：目标、原始行段、模式、预算、缓存冷热、必要的前后状态。
预期与依据：对应函数、测试名，或明确写出尚未覆盖的约束。
实际差异：回包字段、XML 分段、是否发布、项目字节是否改变。不要附私有源码或原始日志。
结论：已复现回归 / 有条件风险 / 已知限制 / 行为变更建议 / 环境未验证。
验证：执行了什么，哪条反例仍应被拒绝，哪些断言没有跑到。
```

不要只凭一个 `if`、一段折叠骨架或一份老报告下结论。反过来，已有测试通过也不能否定新反例。先把反例缩成夹具，再决定改代码、改文档，还是只补测试。
