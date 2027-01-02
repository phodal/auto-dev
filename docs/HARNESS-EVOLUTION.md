# AutoDev 4 的两层 Harness 演进

JVM CLI 可以离线导出默认执行配置 H₀，在一次执行中挂载候选目录，并保存实际生效的分段摘要。[实验入口](../examples/harness-evolution/run.py) 在 CLI 外编排提案、探测、合成、交付和跨任务反思。普通 CLI 不会自动演进或启动多次模型调用。

方法参考[论文 §2–3](https://arxiv.org/pdf/2610.14224#page=4) 和 [Harness² 6868817](https://github.com/google-research/harness2/tree/6868817518876de8fd170c6a8354daca273b6191)。本地对照复用上游调度器，编码任务、执行宿主和模型都与论文主表不同。使用方法见[运行实验](#运行实验)。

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
| C7 脚本 | 冻结 | 实验执行器没有 Shell 权限 |
| C8 插件 | 冻结 | 不允许编辑授权清单、路由或插件代码 |

`manifest.json` 记录版本、提示模式、可选的导出运行时版本和有序技能名。运行时字段用于核对来源，宿主校验配置格式版本。实验只允许替换已有文本文件或新增技能，由适配器扩展清单。没有提及的文件原样保留。宿主拒绝符号链接、额外文件、非 UTF-8 内容、NUL、重复或缺失技能。每个普通组件最多 256 KiB，清单最多 16 KiB，全树最多 4 MiB，技能及工具文件各最多 64 个。实验编辑器将单文件再限制为 64 KiB。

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

## 证据与评分如何隔离

[执行器](../examples/harness-evolution/autodev.py) 为每次执行新建临时工作区、CLI 进程、会话和回执目录，只暴露 read、ls、grep、find、edit、write。没有外部进程工具。工作副本隔离文件变更，不提供系统级沙箱。只在适合重复执行的材料上运行。

[编辑器](../examples/harness-evolution/editor.py) 将每阶段可见的证据存成 `materials.json`，再发送一次独立的 JSON 请求。不会传递整个实验目录。原始 JSONL、会话记录和压缩前的完整轨迹保存在本机。对重复读取采用源文件行号引用，保留变化片段。证据键如 `base1:L5` 和 `inv1:D9` 分别引用执行轨迹和交付物的非空行。校验失败时带上原因重试一次，两次无效的提案或合成都保留原配置。通信和计费错误直接中止。

| 可见材料 | 读者 |
|---|---|
| 任务原文、源材料、当前配置、工具可见结果 | 当前执行器 |
| 参考轨迹、交付物、当前配置、领域库快照 | 两个编辑者，另可读任务原文和源材料 |
| 上述材料加候选文件编辑、探测轨迹和提案理由 | 合成器 |
| 任务、源材料、匿名终稿交付物 | k>1 的选择器，只能返回已有 ID |
| 本题改进记录、采纳配置、选择理由 | 反思器 |
| 冻结交付物、独立测试、隐藏断言、评分标准和报告 | 事后评测器 |

实际任务中 Agent 自己调用测试工具得到的 stdout、stderr 和退出状态属于轨迹。评测器额外运行的 `checks`、conformance、隐藏测试、通过率、人工接受结论不能进入改进记录或反思。隔离依据是**来源和可见范围**。工具输出中出现“失败”并不自动构成泄漏。若任务本身要求运行测试，保留该要求。

[订单示例](../examples/order-checks/README.md) 现有流程会回送失败报告并允许边界修复。复用其夹具和独立验证器时，应拆出这条反馈路径。若保留修复，单独报告有验证反馈的实验组。检查与业务验收按[现有协议](CHECKS.md)分别记录。

## 运行实验

离线验证使用 Python 3.12、Node 26、已安装的 JVM CLI 和标准库。可选上游对照需要在相邻目录检出指定提交。没有上游检出时，相应测试会跳过。

```sh
./gradlew :cli:installDist :host:jvmTest :cli:test :context-engine:jvmTest
PYTHONPATH=../harness2 python3.12 -m unittest discover -s examples/harness-evolution -v
```

### 真实模型

显式加 `--live` 才会调用官方 DeepSeek Flash。模型从宿主的 `DEEPSEEK_API_KEY` 或 `--env-file` 读取凭据，CLI 子进程只拿到一次性的本机代理令牌。模型会接收任务、提供的源码和相应执行证据。请勿使用含凭据、私人信息或禁止外发的内容。

以下示例从空库开始运行四个订单任务。需要已有的上游检出时，先用 `git -C ../harness2 rev-parse HEAD` 确认版本为 `6868817518876de8fd170c6a8354daca273b6191`。仅评测本地方法时可以去掉 `--upstream` 和 PYTHONPATH。费用上限在单一账本内生效，后续运行应复用账本，输出目录必须是新目录。

```sh
lab=examples/harness-evolution
work="$(mktemp -d)"
PYTHONPATH=../harness2 python3.12 "$lab/run.py" --live \
  --ledger "$work/budget.sqlite" --budget-usd 5 --out "$work/orders" \
  --upstream --repeat --workers 1 --rounds 2
python3.12 "$lab/judge.py" "$work/orders"
```

[费用控制](../examples/harness-evolution/provider.py) 在发送每次请求前，以官方峰值单价预留整个上下文和最大输出。只有收到合法的用量数据才核销，已确认的缓存命中按缓存价计。未确认的请求保留整笔预留，余额不够时停止。账本上限不能在原文件上更改。并发会增加预留，余额较少时使用 `--workers 1`。计价常量见代码，复跑前请核对[官方价格](https://api-docs.deepseek.com/quick_start/pricing/)。

| 选项 | 含义 |
|---|---|
| 默认 | 同一物理参考执行，带库组 full 与每题清空库的 empty。参考执行本身也是 base 组 |
| `--full-only` | 只运行参考和带库组 |
| `--upstream` | 追加[原版调度器对照](../examples/harness-evolution/upstream.py)，仅 parallel、k=1。沿用上游阶段任务说明，改用 AutoDev 文件面与一次 JSON 编辑 |
| `--repeat` | 追加同样数量的 H₀ 执行，再盲选。执行次数相同，模型请求数与费用会不同 |
| `--mode parallel` 或 `sequential`、`--k 1..5` | 前者共享证据池，后者在题内沿用上一轮合成与证据。逻辑独立的阶段可以串行执行。每种模式均为 4k 次执行和 3k 个编辑会话，另计选择、反思和重试 |
| `--references 既有实验目录` | k=1 复用逐题固定的 H₀ 执行。核对模型、任务、顺序、验收文件、基线与交付摘要。新组的库仍从空开始 |
| `--cases symbol-index declaration-spans` | 使用 Git 历史中的两个 Kotlin 修复任务。需要完整历史、Gradle 本地依赖和 macOS sandbox-exec |
| `--rounds N` | 重复任务流，每轮重新建库。各题按给定顺序处理 |

k>1 的选择器只读匿名的合成终稿，不能修改候选。所有交付物都为空时保留一条失败轨迹，不执行盲选。编码任务必须同时提供工作区补丁和最终回复。到达轮次上限时保留部分工作并标为未交付。订单任务最多 14 轮，context-engine 任务最多 24 轮。

[改进方法](../examples/harness-evolution/evolution.py) 要求非空合成引用当前参考执行和确实改动了配置的候选。反思必须同时引用参考、相关探测和采纳结果。仅当采纳与探测改变过相同组件、二者对照参考都有可观察的行为差异，才允许经验入库。这个规则只能检验引用和行为差异，经验的含义与因果性仍需审查。

### 自己的连续任务

将经过筛选的文本快照存为 JSON 数组。每题只接受下列四个字段。任务名全局唯一，使用小写字母、数字和连字符。按领域隔离经验。每题最多 128 个相对路径文件、合计 100 KB，拒绝隐藏文件。不会递归扫描当前仓库。

```json
[
  {"name":"amount","domain":"billing","prompt":"根据注释修正计算。","source":{"src/amount.js":"// 退款为负数，保留符号\nexport const amount = v => Math.abs(v)"}},
  {"name":"refund","domain":"billing","prompt":"核对退款汇总。","source":{"src/refund.js":"// 输入是有符号金额，空列表返回零\nexport const total = a => a.reduce((x,y) => x+y)"}}
]
```

```sh
python3.12 "$lab/run.py" --live --tasks tasks.json --out "$work/billing" \
  --ledger "$work/budget.sqlite" --budget-usd 5 --workers 1
```

自定义任务默认只运行参考和带库组，没有内置评分。查看 `sealed.json` 中每题的 `results.full.selected`，在对应的 `stream-N/` 下读取 `workspace/`、`deliverable.txt`、`harness/`、`effective.json` 和 `trajectory.txt`。本地库位于 `stream-N/library/full/<domain>/`，只在当前轮次传递。交付不会覆盖用户工作区。

内置任务由[独立验收进程](../examples/harness-evolution/judge.py) 核对整条任务流及交付摘要后评分。结果见 `evaluation/results.json` 和逐任务日志。Node 权限和 JVM 运行限制用于本地夹具，不应用来执行任意不受信任代码。摘要可发现文件变化，不提供第三方防篡改保证。所有运行产物应留在本地。

## 附录　已有证据的边界

上游 [ledger demo](https://github.com/google-research/harness2/blob/6868817518876de8fd170c6a8354daca273b6191/harness2/demo.py#L125-L165) 的编辑器按固定规则修改脚本，选择器直接计算正确总额。第二题可见第一题经验，能证明库传递成功。它不能证明编辑者学会了迁移经验，也不能证明无标签选择有效。

[论文表 3](https://arxiv.org/pdf/2610.14224#page=10) 中 WorkBuddy 去库下降 3.1 分，去分工下降 2.9 分。JobBench 分别下降 1.8 和 3.7 分。图 7 的直接编辑同时去掉了参考执行、探测和经验库，不能据此断言保留探测但没有库就一定低于基线。
