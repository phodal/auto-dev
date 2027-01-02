# AutoDev 4 的两层 Harness 演进

使用 `autodev3 harness evolve` 让同一个模型在独立工作区运行参考配置、探测两类候选、合成并重新执行。交付后，满足证据要求的经验才能供下一题的改进者读取。普通 CLI 调用和 ACP 不启动演进。

方法参考 [Harness² 论文](https://arxiv.org/pdf/2610.14224#page=4) 和 [上游实现](https://github.com/google-research/harness2/tree/6868817518876de8fd170c6a8354daca273b6191)。[任务算法](../host/src/commonMain/kotlin/cc/unitmesh/autodev/host/harness/HarnessEvolution.kt) 是 Kotlin 公共代码，[经验库](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/HarnessExperience.kt) 和 [CLI](../cli/src/main/kotlin/cc/unitmesh/autodev/cli/HarnessEvolution.kt) 由 JVM 实现。运行时不依赖上游项目、Python 或独立评测器。

## 运行连续任务

在仓库根目录构建 CLI。准备一份明确允许发给模型的 JSON 文件。每题只接受四个字段。任务名和领域名使用小写字母、数字和连字符，最长 64 个字符。任务名在同一批内唯一，复用领域库时避免复用已入库的任务名。每题提供 1 至 128 个相对路径文本文件，合计不超过 100 KB。不能提供隐藏文件、工作区配置目录或绝对路径。程序不会扫描当前仓库。

```sh
./gradlew :cli:installDist
cli="$PWD/cli/build/install/autodev3/bin/autodev3"
work="$(mktemp -d)"
cat > "$work/tasks.json" <<'JSON'
[
  {"name":"amount","domain":"billing","prompt":"根据注释修正计算。","source":{"src/amount.js":"// 退款为负数，保留符号\nexport const amount = v => Math.abs(v)"}},
  {"name":"refund","domain":"billing","prompt":"核对退款汇总。","source":{"src/refund.js":"// 输入是有符号金额，空列表返回零\nexport const total = a => a.reduce((x,y) => x+y)"}}
]
JSON
```

下面的命令会多次调用[配置的模型](usage.md)，模型会收到任务、指定的源码、相应轨迹和同领域的经验。请勿放入凭据或禁止外发的内容。可以使用环境变量，也可通过 `--env-file` 提供独立配置。输出必须是尚不存在的目录。省略 `--library` 时在输出目录内创建独立的 library，指定已有目录可跨进程复用同领域经验。

```sh
"$cli" harness evolve --tasks "$work/tasks.json" --output "$work/run" \
  --library "$work/library" --mode parallel --k 1 --max-turns 24
```

每题查看 `tasks/<任务名>/delivery.json` 的 `delivered` 和 `execution`。在对应的执行子目录中检查 `workspace/`、`harness/`、`trajectory.txt`、`deliverable.txt` 和 `effective.json`。采纳记录先于反思写出。反思后再次核对工作区、配置、交付物、轨迹和快照的摘要，若发生变更则拒绝入库。未交付时保留执行证据，跳过反思，该批最终退出码为 1。模型或存储故障会中止流程。产物只保存在输出目录，不自动修改用户项目。

`--k` 取 1 到 5。parallel 共享同一证据池，候选互不可见，实际调用按次序运行。sequential 逐步沿用上一次合成配置及证据。两种模式都运行 4k 次执行、3k 次编辑，另计重试、选择和反思。`--max-turns` 限制单次执行的模型请求轮数，默认 24，可设 1 至 100。它不限制整批费用。k 大于 1 时只从已有匿名终稿中盲选，选择器看不到轨迹、配置或经验库。

## 每题重置什么，保留什么

| 对象 | 一题内 | 下一题 |
|---|---|---|
| 执行 Harness H | 从 H₀ 开始，编辑候选，执行候选并合成 H★ | 重新以 H₀ 作为参考执行的配置 |
| 改进 Harness R | 固定阶段指令、决策规则和该题开始时的领域库版本。编辑与合成按需读取库 | 交付后反思，只有执行对照支持的经验才更新库 |
| 执行环境 | 固定模型、可见任务材料、工作树起点、工具能力、授权和目标。每次执行隔离会话与副作用 | 绑定新任务。沿用同版本的基线生成规则 |
| 评测 | 不向执行、提案、合成、选择或反思暴露评分资料 | 事后生成独立报告，不能经领域库影响之后的任务 |

H₀ 指 AutoDev 同版本的默认组件和组装规则。切换仓库时，项目说明、可用工具和受信资源可能不同。应比较**同一任务有库与空库两组的基线**，不能要求不同仓库的完整请求逐字相同。

```mermaid
flowchart TD
    H0[公共执行基线 H₀] --> Base[参考执行]
    Base --> INV[通用提案与独立探测]
    Base --> DOM[领域提案与独立探测]
    R[只读改进库 Rₜ] --> INV
    R --> DOM
    R --> Compose[根据对照合成]
    INV --> Compose
    DOM --> Compose
    Base --> Compose
    Compose --> Final[新副本执行合成配置]
    Final --> Adopt[固定交付物与对应 H★]
    Adopt --> Reflect[反思本题完整改进记录]
    Reflect --> Next[更新库或保持原版本]
    Next --> Editor[下一题的编辑和合成]
    Adopt -.只读副本.-> Judge[事后评测]
```

## 一次 k=1 的具体协议

1. **参考执行**。从相同输入创建独立的 AutoDev 会话，保存任务原文、实际生效的 H₀、事件轨迹与交付物。执行结果只描述发生了什么。
2. **提案**。两名编辑者分别读取任务、参考执行、当前文件树和同一份 Rₜ。通用编辑关注规划、工具顺序、上下文与委派。领域编辑关注专业知识与流程。两者独立提交组件改动、待改善的行为及其证据位置。
3. **探测**。分别从初始工作树执行两个候选。每个执行器只接收当前任务、已挂载的配置和相同的宿主能力，不能读取编辑理由、对方工作区或领域库。
4. **合成并再执行**。对照基线、候选差异、轨迹与交付物。合并、改写、只取一边或保留原配置。每个决定关联具体事件或产物片段，注明潜在反例。即便保持原配置也要重新执行。行为变化可能来自采样波动，单次观察不能证明因果。
5. **固定交付物**。k=1 跳过选择，固定最后一次执行的交付物及其对应的完整 H★。没有交付物时记录失败。不能依据评分回头挑选基线或某次探测结果。采纳只标识本次交付来源，生产发布和人工验收另行决定。
6. **交付后反思**。查看完整改进记录，提炼触发情境、改动、观察、代价或反例及证据引用。证据不足时返回 `NO_ENTRY`。有证据时将完整可再挂载的 H★、`EXPERIENCE.md` 和索引一起提交到该领域的下一版本。后续题可按需改编组件，执行器不会直接收到库中的内容。

一次 k=1 包括四次执行、两次提案、一次合成，另有反思。它们都是会话级预算。论文主表的 k=1 已经包含跨任务更新，仅完成前五步属于去掉库的对照组。见[论文 §2.3 与 §3.1](https://arxiv.org/pdf/2610.14224#page=7)、[递归实现](https://github.com/google-research/harness2/blob/6868817518876de8fd170c6a8354daca273b6191/harness2/core/recursion.py#L354-L579)和[领域库实现](https://github.com/google-research/harness2/blob/6868817518876de8fd170c6a8354daca273b6191/harness2/core/library.py#L106-L153)。

## AutoDev 的挂载边界

[导出和加载](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/Harness.kt) 共用校验器。[LocalCodingAgent](../host/src/jvmMain/kotlin/cc/unitmesh/autodev/host/jvm/LocalCodingAgent.kt) 打开会话时将候选读入内存，随后根据当轮工具与模型动态构造提示。没有改动 Gradle 模块图、AgentLoop、会话树、Pi 事件顺序、授权、租约与回执。插件注册、工具实现和文件操作继续走宿主。

| 组件 | 目录内的文件 | 何时生效 |
|---|---|---|
| C1 系统提示 | `preamble.md`、`addendum.md` | 默认模式保留动态工具及规则。项目已启用自定义提示时保持自定义模式 |
| C2 行为指引 | `guardrails.md` | 非空时生成独立常驻分段。不能新增 Effect 或修改 Authorizer |
| C3 短记忆 | `memory.md` | 候选内的常驻文本。不会写入项目记忆或跳过审核 |
| C4 工具指导 | `tools/<名称>.md` | 默认模式中每行一条，只有已注册的工具生效。工具说明摘要、参数和实现由宿主提供 |
| C5 子代理 | 冻结 | 沿用宿主已有委派能力 |
| C6 技能 | `skills/<名称>/SKILL.md` | 按清单顺序列出可调用技能，通过只读的 `/autodev-harness/skills/…` 按需读取。保留禁用模型调用的设置 |
| C7 脚本 | 冻结 | 演进执行器没有 Shell 权限 |
| C8 插件 | 冻结 | 不允许编辑授权清单、路由或插件代码 |

`manifest.json` 记录版本、提示模式、可选的导出运行时版本和有序技能名。运行时字段用于核对来源，宿主校验配置格式版本。演进只允许替换已有文本文件或新增技能，由适配器扩展清单。没有提及的文件原样保留。宿主拒绝符号链接、额外文件、非 UTF-8 内容、NUL、重复或缺失技能。每个普通组件最多 256 KiB，清单最多 16 KiB，全树最多 4 MiB，技能及工具文件各最多 64 个。演进编辑器将单文件再限制为 64 KiB。

### 手动导出和挂载

以下命令在仓库根目录执行。工作区、输出、状态目录和快照应分开。导出与挂载使用一致的资源、项目上下文和权限选项。导出不读取模型凭据、不加载插件、不产生付费请求。

```sh
./gradlew :cli:installDist
cli="$PWD/cli/build/install/autodev3/bin/autodev3"
trial="$(mktemp -d)"
mkdir "$trial/repo"
"$cli" harness export --workspace "$trial/repo" --output "$trial/h0"
cp -R "$trial/h0" "$trial/candidate"
printf '%s\n' '先核对公开规格，说明未验证的部分。' > "$trial/candidate/guardrails.md"
```

下面这条命令需要[宿主提供模型配置](usage.md)，调用一次普通会话。挂载目录和新快照必须位于工作区外，快照也不能放进挂载目录。快照仅保存模式、已注册工具名、技能名、分段名和摘要等元数据。快照本身不能用于还原配置，要保留候选文件树。

```sh
"$cli" --workspace "$trial/repo" --state-dir "$trial/state" \
  --harness-dir "$trial/candidate" --harness-snapshot "$trial/effective.json" \
  -- '列出工作区内容并说明能检查什么。'
```

`--project-context` 控制项目提示和 AGENTS 文件。导出的系统文本已经包含启用时的 SYSTEM、APPEND_SYSTEM 内容，项目上下文仍由目标工作区提供。挂载技能取代本轮默认技能发现。需要 READ 和资源加载能力，`--no-resources` 会关闭技能。只挂载 SKILL.md，未复制技能旁的其他资源。ACP 和离线插件命令不接受挂载选项。

## 证据与经验

每次执行都使用新的临时工作区、会话和回执目录。可用工具为 read、ls、grep、find、edit 和 write。执行器没有 Shell 权限，编辑阶段使用同一模型的独立无工具请求。工作区副本只隔离文件变更，不提供系统级沙箱。

`decisions.json` 保存各阶段提案、回退和引用。编辑器只能替换允许的文本组件，未提交的文件原样保留。引用如 `base1:L5` 与 `inv1:D9` 分别指向轨迹与交付物的非空行。校验错误会反馈并允许重试一次，两次无效的编辑回退到当前配置。合成非空改动必须引用参考和实际改过配置的探测。

领域库保存采纳的完整 `harness/`、`EXPERIENCE.md`、元数据与引用证据。入库需要参考、相关探测、交付三方的证据，探测与采纳要改过相同组件且有可观察的行为差异。规则只能检查引用和行为变化，不能证明因果性或交付正确性。项目记忆的审核与召回仍独立进行。

如需评分，等整条任务流结束后，独立验收已固定的交付物。不要把隐藏断言、测试报告或评分写进任务输入和经验库。样例及自动化测试只说明协议行为，不构成真实模型质量结论。
