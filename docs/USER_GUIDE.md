# TextDiffJava 使用说明

大规模（千万级行）新旧文本行级比对系统。本文面向使用者，覆盖安装、配置、界面功能、列名映射、AI 归纳分析、任务管理与导出。

> 里程碑与技术演进见 [MILESTONES.md](MILESTONES.md)；REST 契约摘要见本文第九节（响应统一 snake_case）。

## 一、快速开始

环境要求：JDK 21（便携包除外）。

```bash
# 方式一：源码运行
./gradlew bootRun

# 方式二：构建 jar 运行（推荐）
./gradlew bootJar
java -jar build/libs/TextDiffJava-0.1.0.jar

# 方式三：Docker
docker build -t textdiffjava .
docker run -p 8080:8080 -v $PWD/data:/data textdiffjava
```

启动后打开 http://localhost:8080 。

**首次启动**会在运行目录自动生成 `config.ini`（含全部默认值与中文注释），按需修改后重启生效；已有文件不会被覆盖。运行目录还承载 `results/`（结果）、`store/`（任务/映射等记录）、`configs/`（对比配置）。

## 二、config.ini 配置参考

优先级：环境变量 > config.ini > 内置默认。可用环境变量：`TEXTDIFF_HOST / TEXTDIFF_PORT / TEXTDIFF_MAX_THREADS / TEXTDIFF_MAX_IN_MEMORY_BYTES / TEXTDIFF_STORE_ENABLED / TEXTDIFF_AI_ENABLED / TEXTDIFF_AI_BASE_URL / TEXTDIFF_AI_API_KEY / TEXTDIFF_AI_MODEL / TEXTDIFF_AI_TIMEOUT / TEXTDIFF_AI_MAX_PROMPT_CHARS / TEXTDIFF_AI_RETRIES / TEXTDIFF_AI_RETRY_BACKOFF_MS / TEXTDIFF_AI_KNOWLEDGE_ENABLED / TEXTDIFF_AI_KNOWLEDGE_NICKS`。

| 段 | 键 | 默认 | 说明 |
|---|---|---|---|
| [server] | host / port | 0.0.0.0 / 8080 | 监听地址与端口 |
| [engine] | max-threads | max(4, CPU核数) | 后台对比线程池上限 |
| [engine] | in-memory-bytes | 1073741824 | 单作业内存态最大字节数，超出自动落盘（堆外） |
| [store] | enabled | true | H2 双写镜像开关（false = 纯文件模式，功能不受影响） |
| [ai] | enabled | false | AI 归纳分析开关 |
| [ai] | base_url | 空 | OpenAI 兼容地址，如 `https://open.bigmodel.cn/api/paas/v4` |
| [ai] | api_key | 空 | 密钥（保存在服务端，界面不回显） |
| [ai] | model | 空 | 模型名 |
| [ai] | timeout | 60 | 单次请求超时秒数；生成完整报告建议 ≥300 |
| [ai] | max-prompt-chars | 120000 | 提示词字符预算，超限自动压缩重渲（适配 ≤256K 小上下文窗口） |
| [ai] | retries | 3 | 弱网容错：瞬时错误重试次数 |
| [ai] | retry-backoff-ms | 2000 | 重试退避基数（指数退避） |
| [ai] | max-concurrency | 2 | AI 任务并发上限：批量任务并行时同时调用 AI 的最大数（防冲击服务方） |
| [ai] | knowledge-enabled | false | 知识关联分析总开关：开启后白名单内对比的结果页出现「关联知识分析」按钮（原 AI 归纳分析不受影响） |
| [ai] | knowledge-nicks | 空 | 知识关联分析白名单：对比配置裸昵称，逗号分隔；空 = 不对任何对比开启（修改后重启生效） |

## 三、新建对比

1. **单文件作业**：填写 A/B 文件路径（A 必填、B 可选）、昵称、主键列（KEYSEQ）、跳过列（OMITSEQ）、分隔符（默认 `" | "`）、编码（auto 自动检测）。
2. **目录批次**：填 A/B 目录 + 配置文件（configs/ 下的 `.conf/.txt/.ini`，可多选或 use_all），系统按文件通配名自动配对生成多个作业。
3. **内联规则**：直接按 `NICK:GLOB:KEYSEQ=...:OMITSEQ=...` 语法提交单条规则。
4. **上传模式**：直接上传文件对进行对比。

配置行语法（`COLS=` 令牌可显式携带列名，`;` 分隔）：

```ini
INCT0101:01A***0*.v01:KEYSEQ=3/4/5:OMITSEQ=1/2/10:DELIM= | :ENCA=auto:SRCA=A:TRAILER=|||||
```

## 四、界面功能（Vue3，无构建）

- **作业列表**：批次/单文件作业状态徽章（pending/running/done/failed/stopped），主键重复时醒目 ⚠ 提示「配置需重检」；支持改名/星标/锁定/删除/重跑/终止/重试，全文搜索。
- **批次详情**：「⬇ 导出明细 Excel」生成批次汇总工作簿（`GET /api/batches/{id}/export-detail`，可选按归属组过滤）——
  Sheet1「对比总览」：每表的新旧总数、完全匹配、键值匹配有差异、未匹配（仅A/仅B）、**状态情况与总体评判**（数量偏离率 = 数量差 ÷ 两侧总和的一半：≥10% 保持关注 / ≥20% 差异明显 / ≥50% 严重问题，前端结果记录行同步显示同规则评判徽标）与对比配置（主键/跳过栏位的列号+字段名）；
  Sheet2「差异栏位」：所有表存在的差异栏位（表名昵称、列号、列名、备注默认空）；另有打包下载全部表（zip）。
- **结果页**（类 Git 三分区）：
  - 一致区（蓝/绿，默认折叠懒加载）、差异区（红）、未匹配区（灰）；
  - 差异记录按列双栏对照 + **字符级 LCS 高亮**；每列标题显示真实字段名（来自列名映射）；
  - 差异列频次表（定位集中差异）；trailer（文件尾）逐字段对比与 RecNum 校验；
  - 评议 note（对主键标注说明）、全局搜索、锁定、标签、重跑；
  - **AI 分析面板**：查看/重新生成分析、下载 prompt.md、导出；
  - 导出按钮（全量 CSV / 差异 CSV）；导出展示友好：组合主键以 `:` 分隔显示（内部 0x1F 不变），≥16 位纯数字值按 `="…"` 文本公式存储，Excel 打开不再丢精度/变科学计数法。
  - 前端结果记录行与批次详情行显示**总体评判徽标**（正常/保持关注/差异明显/严重问题，悬停显示数量差与偏离率）。
- **报表对比**（基于 header 模板的报表核对，独立页签）：
  - 提交（双模式）：**设置比对路径**——模板路径 + 数据文本路径 A/B；**上传文件对比**——分别上传 A/B 两侧报表文件（可选附 .header 模板），落盘 `uploads/reportcmp/{id}/A|B|tpl` 后自动配对提交；
  - 模板路径可以是**目录**（取 `<文件名去扩展名>.header`，模板目录优先、数据目录旁兜底）或**单个 .header 文件**（按文件名茎与报表匹配）；留空则在数据目录旁查找；两目录按文件名配对非 header 文件，昵称取列名映射（`#BANKNO` 类占位符按通配匹配）；
  - 批次标签：提交时填写，显示在报表对比批次列表与**作业列表**的批次条目上，批次详情页可改；
  - **作业列表可见**：报表对比批次带 🧾 徽标，点击直接进入报表批次视图（不与文件对比批次混淆）；
  - 结构解析：一份报表文件可含多个报表段（每段 = 固定表头 + 业务内容 + 表尾），模板骨架自动划区；表头、表尾作为独立差异分区展示；
  - 排序对比：业务内容无主键——双侧各按「全字段排序键」排序后归并，整行相等即匹配（免疫写入乱序）；归并剩余行按字段级相似度（≥0.6）配对为**部分匹配**（逐差异栏位展示），其余为**单侧不匹配**；
  - 结果页摘要：总条数（程序计数）、报表段数、表头/表尾差异行、完全匹配/部分匹配/仅A/仅B、条数核对（表尾声明条数 vs 实计，不符红色提示）；
  - 导出：批次明细 Excel（`GET /api/report-batches/{id}/export-detail`，Sheet1 对比总览=昵称/文件名/总条数/差异统计/条数核对，Sheet2 差异明细）；单报表差异 CSV（`GET /api/report-jobs/{id}/export`，仅单侧不匹配 + 行部分匹配）；
  - 报表对比不产生 AI 分析与差异导出任务（无需 AI 分析差异栏位）。
  - **主键/跳过配置（与普通文本对比一致）**：提交时可填**对比主键栏位**（KEYSEQ，1-based 列序如 `3/4/5`，留空 = 按整行内容对比）与**跳过栏位**（OMITSEQ，不参与比对的列）；配置持久化到作业 configLine，运行、结果、导出全链路生效：主键模式下按键值配对（免疫乱序、同键超量记单侧），差异行标识输出主键值（多键以 `:` 分隔）；摘要回显配置（keyColumns/omitColumns）。
  - **控制行版式兼容（带折行报表）**：报表文件以控制行（`1@OD@|@T@|BANK-CODE:..|RPT-ID:..|..`）分段的（如 DEPD602U/PYID020U/PYID021U/CRDD019U），**无需模板自动分区**；列头因栏位过多折成多行时（表头 F 行），每条业务记录同样折 F 行，解析与对比均**保持折行原貌**（结果页按物理行逐行对照、差异定位到具体物理行、差异 CSV 栏位名输出「第N行」）；段跨页时页首重复表头自动跳过；表头/表尾块双侧按**段签名**（控制行原文）配对，免疫段序差异；表尾数量核对支持 `CUR PG QTY` / `Total Quantity` 等行内数量标签。
- **自定义格式对比**（非传统结构化文本，独立页签）：
  - 适用：由一段段报文/记录组成的文本（如 MT950 报文 `{1:..}{4:..-}`）；由用户指定段格式完成解析与匹配；
  - 段格式三个**正则**：段起始匹配式（必填，如 `^\{1:`）、段结束匹配式（可选，如 `^-\}`，留空=段延伸到下一段起始行之前）、主键提取式（可选，如 `:20:(\S+)`，取段内首个命中行的捕获组 1 作主键）；提供「MT950 示例」一键填入；
  - 提交（双模式）：**设置比对路径**——文本路径 A/B（目录按文件名配对，也可直接填单文件路径）；**上传文件对比**；
  - 段匹配：有主键段按主键配对（**免疫段序差异**，同主键多段按出现顺序逐一配对）；主键未命中的段按段全文精确多重集匹配；首段之前/末段之后的残行按文件头/文件尾逐行对照；
  - 结果页：段数 A/B、完全一致/有差异/仅A/仅B、主键未命中段数、配置回显；差异段保持段内原始行展示并逐行标注差异行号；差异 CSV（`GET /api/custom-jobs/{id}/export`，仅差异段一条差异行一行 + 单侧段整段一条）；
  - 自定义格式对比批次带 📐 徽标显示在作业列表，点击进入批次视图；不产生 AI 分析任务。
- **普通文本比对**（逐行整字核对，独立页签）：
  - 适用：无分隔符/整行即数据的文本（如定长记录、日志、报文底稿）；不做栏位切分、**不触发 AI 分析**；
  - 提交（双模式）：**设置比对路径**——文本路径 A/B（**目录**：目录下文本按统一方式比对，**单文件**：按指定文件对比）；**上传文件对比**；
  - 配对：不限制具体文件名，两侧按**同名文件**配对；压缩文件（`*.gz` 及 `*.gz.九位数字`）剥 YYYYMMDD+一位增量标识后按**逻辑名**配对并**解压后参与对比**（普通文件优先）；
  - 对比主键：**每行指定字符位置区间**（1-based 行首为 1，如 `3-5`；多区间逗号分隔如 `1-3,8-10`；留空 = 整行作主键）；行按主键配对（同键多行按出现顺序逐一配对），命中两侧**整行逐字符核对**，差异字符逐个高亮；行数不足区间的行按实际长度截取并计入提示；
  - 配置复用：主键区间/文件名筛选/A/B 编码/来源别名可**自定义名称保存、下拉载入**（`store/textline_configs.jsonl`），支持**配置组**（同组配置提交页可整组选择，按各配置的文件名筛选圈定文本自动纳入核对）；文件名筛选支持正则或 `* ?` 通配（如 `01A*0D.sx1.gz.*`、`*ATMP*`），**逻辑名或原始文件名（含日期后缀）任一命中即纳入**（正则与通配双解释，任一解释命中即可）；
  - 结果页：行数 A/B、完全一致/有差异/仅A/仅B、配置回显；行差异分区 + 逐字符高亮；差异 CSV（`GET /api/textline-jobs/{id}/export`，仅差异行与单侧行）；**未纳入核对**清单（两侧各自目录中正则未命中的文本）；
  - 普通文本比对批次带 📄 徽标显示在作业列表，点击进入批次视图；不产生 AI 分析与差异导出任务。
- **文本拆分**：Python 版遗留能力，当前未实现（端点 501）。

## 五、列名映射导入（源系统字段配置）

设置页【列名映射导入】上传两个 CSV（可多选），**纯映射落库，不生成 .conf**：

| CSV（文件名前缀） | 建立映射 | 关键列 |
|---|---|---|
| `bat_report_type_parm*` | 文件昵称 ↔ 文件名 ↔ 文件类型/归属组 | report_id、report_file_name、parm_report_type、ownership_group |
| `bat_report_conf_field*` | 文件昵称 ↔ 字段清单及属性 | report_id、field_index（1-based 列序）、field_name、field_format（类型）、field_length（长度） |

- 落库 H2 表 `report_type_parm` / `report_conf_field`（JSONL 文件为事实来源，H2 镜像可降级/自愈）。
- `report_file_name` 支持通配模式（`01A***0*.v01`，`*`/`***` 任意串、`?` 单字符，大小写不敏感），对比作业运行时按文件名匹配注入列名。
- 导入大文件（数十 MB）无压力（上传上限 100MB）；CSV 引号内换行、GBK/UTF-8 编码自动适配。
- 匹配到的归属组用于 AI 分析导出命名（见第六节）。

## 五A、特殊编码字段映射导入（混合编码转码）

设置页【🔤 特殊编码字段映射导入】上传源系统**下传数据表结构 Excel**（.xlsx）：

- 自动识别全部含表头「数据表英文名 / 表内字段序号 / BOCS字段内部存储字符集」的 sheet（如 BOCS-O / BOCS-O-C64），仅保留**非 E 码**的特殊字符集字段（如 UTF-16），落库 H2 表 `field_charset`（JSONL 事实来源 + 镜像可降级）；序号列支持 `=C42+1` 类公式。
- 对比作业运行时按**文件名匹配表名**（精确/茎/通配/词元包含/字段映射 report_id 兜底）→ 取该表列号→字符集映射，仅当文件解析编码为**主机单字节字符集**（cp037/cp500/cp1047）时启用转码。
- **逐值探测转码**：该列取回原始字节按目标字符集（UTF-16 默认大端）解码，解出含 NUL/替换符/控制符即原样保留——对侧已是正常文本（只有一侧有特殊编码）自动兼容；转码后文本以 UTF-8 参与主键、比对与导出。
- 性能：映射按作业解析一次，逐行仅对配置列做两次短串编解码，未命中映射的对比零开销。

## 六、AI 归纳分析

每个对比作业完成（done）后自动触发（也可在结果页手动触发/重新生成）：

1. **prompt.md**：按模板（内置 `prompts/analysis-template.md`，可放 `configs/analysis-template.md` 覆盖）填充差异特征与**栏位属性表**（字段名/类型/长度）后落盘——可审计、可移植到任何环境手工复跑。
2. **ai_analysis.md**：模型产出（**提示词模板 v3**：内置 `prompts/analysis-template.md` v3，三分类判断式——先判格式/表示差异，再判默认值/占位值差异，均不能确认即归「其他差异」并写「证据不足」；禁业务归因臆测；每个模式给全量统计覆盖率（≥95% 才能用「绝大多数」、<95% 只能说「部分」）；异常模式必须与主模式拆开列示；输出固定四节：总体结论 / 默认值占位值差异 / 格式表示差异 / 其他差异）——
   - v3 输入由系统自动填充：对比固定信息、条数与差异概况、栏位属性、尾部数据、主键检测、逐差异栏位**采样与全量 A→B 模式统计**（每列全部差异行的值对计数与覆盖率，非仅采样）
   - v2.1 原四节结构（结论清单/主键红色突出/差异栏位分析/尾部对比）已被 v3 取代；主键重复提示仍以红色加粗保留在提示词数据段
   - 模板可放 `configs/analysis-template.md` 覆盖
   - 开头为 AI 生成提示（模型名 + 生成时间）；
   - 一级标题 `[归属组]文件昵称_实际文件名`；
   - 正文固定四节：**一、结论（事实清单）**（分点：文本/对照规则（列数+字段名）/条数偏离值/差异栏位分布占比/尾部条数核对）→ **二、主键唯一定位检测**（主键无法唯一定位时红色 🔴 突出提示配置需重检）→ **三、差异栏位分析**（逐栏位：特征事实 + **TOP10 差异明细表**（主键 + A/B 值）+ 克制观察，不做业务臆测）→ **四、文件尾部对比**（纯表格事实）；
   - 文末附栏位属性表。
3. **导出**：任务管理生成的 AI 分析副本与差异 CSV **同目录**，文件名 `[归属组]文件昵称_实际文件名.md`（Windows 非法字符自动替换；归属组为空时省略方括号段）。归属组取列名映射的 `ownership_group`，无映射时退回对比配置组名。
4. **HTML 报告（默认导出）**：AI 分析完成时同步渲染一份自包含单文件 **`.html`**（与 .md 同目录同名）——内联样式、无外部资源、可离线打开/直接打印（@media print 适配）；报头含报告名、A/B 文件、数据事实条（总数/完全匹配/差异/仅A/仅B，tabular-nums 数位对齐）与**总体评判**徽标（与批次导出同规则），正文为 AI 分析 Markdown（GFM 表格转换）。

**健壮性**（弱网 / 小上下文窗口）：

- SSE 流式接收：块间空闲看门狗 + 总时限，链路中断尽早判定转重试；服务端不支持流式自动回退；
- 瞬时错误（超时/连接失败/429/5xx）指数退避重试；参数/鉴权错误快速失败不空转；
- 提示词超 `max-prompt-chars` 预算或模型报上下文超限 → 自动紧凑压缩重渲（top 20 差异列、每列 3 组采样、属性表聚焦差异列）后重试。

### 知识关联分析（独立链路）

在原 AI 归纳分析完全不变的前提下，为「需要结合人工分析经验」的对比提供第二条 AI 链路：

- **知识库管理页（🧠 知识库）**：登记知识条目（新增 / 修改 / 删除，写操作受配置锁闭强校验 423）。条目五要素：适用范围（留空 = 全局 / 填对比配置裸昵称）、特征（值形态描述，如 `yyyyMMddHHmmss` 平移）、判定、处理（建议：归入已知项 / 降级提示 / 仅供参考）、依据（何时如何确认）；ID 自动分配（K-xxx）且删除不复用。存储 `configs/ai-knowledge.json`（页面 CRUD 与手工编辑互通）。登记建议：从 AI 分析报告的已知重复项提炼，AI 起草条目、人工审定入库。
- **开启方式**：config.ini `[ai]` 段 `knowledge-enabled = true` + `knowledge-nicks = 昵称1,昵称2`（对比配置裸昵称，修改后重启生效）；双闸过滤——总开关+白名单决定哪些对比显示按钮，条目「适用范围」决定注入哪些条目（全局条目 + 昵称专属条目）。
- **触发与产物**：白名单内对比的结果页出现「🧠 关联知识分析」按钮（未开启的对比不显示）；点击同步执行（1–4 分钟），报告展示在独立卡片，与原「AI 优化建议」互不影响、不占用 aiStatus。提示词落盘 `results/{jobId}/knowledge-prompt.md`，产物落盘 `results/{jobId}/ai_knowledge_analysis.md`（原 prompt.md / ai_analysis.md 不变）。
- **知识提示词**：独立模板 `prompts/knowledge-analysis-template.md` v1.0（= 分析模板 v3.1 全量规程 + 知识库注入段 + 报告第五节「已知项命中汇总」），可放 `configs/knowledge-analysis-template.md` 覆盖。注入规则写明：命中条目按「处理」归类、不列入二/三/四节正文、改记报告第五节（条目ID 照抄 K-xxx）；背景知识仅用于理解字段含义，禁止据此做业务归因；清单未覆盖的差异不得臆测为已知——宁可新报，不可漏报。

## 七、任务管理

每次对比完成自动登记两条**默认生成任务**（层级：批次 → 作业 → 任务，与对比结果页一致）：

| 任务 | 产物 | 默认路径 |
|---|---|---|
| 差异CSV导出 | `*_全量.csv`（所有记录所有字段）+ `*_差异.csv`（一条字段差异一行） | `results/{批次ID}/export/`（设置页可改导出目录） |
| AI分析（文本模板） | `[归属组]文件昵称_实际文件名.md` + 同名 `.html` | 与差异 CSV 同目录；HTML 为自包含渲染报告（报头数据事实条 + 总体评判），结果目录另存原件 ai_analysis.md |

- 每条任务展示：状态（待开始/进行中/已完成/失败）、产物路径、触发方式（自动/手动/批量）、定时标记（⏰ 到点执行时间）、重新生成、删除。
- 重新生成 = 手动重跑（进行中不可重复触发）；删除仅移除跟踪记录，不动产物文件；删除作业/批次会级联清理任务记录。
- **批量重新生成**：勾选任意任务行（差异 CSV / AI 分析），在页顶选择执行时间后提交——留空立即执行，选未来时间则到点自动执行；定时信息持久化（`task_record.scheduled_at`），服务重启后仍按计划恢复执行。
- **AI 并发控制**：批量任务并行执行时，AI 分析调用受 `[ai] max-concurrency` 信号量限制，避免冲击模型服务方。
- 服务重启自动恢复：中断残留任务重新入队，未来定时任务到点执行，缺失任务补登记。

## 八、数据与存储布局

```
运行目录/
├── config.ini            # 配置（首次启动自动生成）
├── configs/              # 对比配置（{nickname}.conf）+ analysis-template.md / knowledge-analysis-template.md 覆盖 + ai-knowledge.json 知识库
├── results/
│   ├── {jobId}/          # 作业结果：result.jsonl / summary.json / meta.json / prompt.md / ai_analysis.md
│   └── {batchId}/export/ # 自动导出：全量/差异 CSV + AI 分析 Markdown
└── store/                # jobs/tasks.jsonl、H2 镜像（textdiff.mv.db）、字段映射、任务路径设置
```

JSONL 文件层始终是事实来源；H2 仅尽力镜像，损坏自动重建、禁用不影响功能。

## 九、REST API 摘要

| 方法 + 路径 | 说明 |
|---|---|
| POST `/api/compare` `/api/batch-compare` `/api/upload` | 单文件 / 目录批次 / 上传对比 |
| POST `/api/report-compare` `/api/report-compare/upload` | 报表对比批次（路径模式 / 上传模式：files_a+files_b+files_tpl） |
| GET `/api/report-jobs/{id}/summary` `/api/report-jobs/{id}/result` | 报表作业摘要 / 三分区结果分页（section=header\|footer\|data） |
| GET `/api/report-jobs/{id}/export` `/api/report-batches/{id}/export-detail` | 报表差异 CSV / 报表批次明细 Excel |
| POST `/api/custom-compare` `/api/custom-compare/upload` | 自定义格式对比批次（start/end/key 正则 + 文本路径 A/B；上传模式 files_a+files_b） |
| GET `/api/custom-jobs/{id}/summary` `/api/custom-jobs/{id}/result` `/api/custom-jobs/{id}/export` | 段对比摘要 / 段结果分页（section=segment） / 段差异 CSV |
| POST `/api/textline-compare` `/api/textline-compare/upload` | 普通文本比对批次（key_positions + 编码 + 文本路径 A/B；上传模式 files_a+files_b） |
| GET `/api/textline-jobs/{id}/summary` `/api/textline-jobs/{id}/result` `/api/textline-jobs/{id}/export` | 行比对摘要 / 行结果分页（section=line） / 行差异 CSV |
| GET/POST/DELETE `/api/textline-configs`（`get?nickname=`） | 普通文本比对命名配置列表 / 保存 / 删除 / 载入 |
| GET `/api/joblist` `/api/batches/{id}` | 作业列表 / 批次子作业 |
| GET `/api/jobs/{id}/meta` `/api/jobs/{id}/result` | 结果元信息 / 分区分页读取（q + note 过滤） |
| POST `/api/jobs/{id}/rerun` `/cancel` `/retry` `/label` `/lock` `/star` `/notes` | 作业操作 |
| DELETE `/api/jobs` `/api/batches` | 删除（锁定保护，级联清理任务） |
| GET/POST `/api/configs` `/api/configs/raw` `/api/parse-config` | 对比配置 CRUD / 解析预览 |
| POST `/api/configs/import-structure` `/api/configs/import-baseline` | 列名映射导入 / 基线导入 |
| GET `/api/fieldmaps` `/api/fieldmaps/get` | 映射浏览 / 指定报表字段清单（含类型/长度） |
| POST `/api/jobs/{id}/analyze` `/reanalyze` GET `/api/jobs/{id}/prompt` | AI 分析 / 重新分析 / 提示词下载 |
| POST `/api/jobs/{id}/analyze-knowledge` GET `/api/jobs/{id}/knowledge-analysis` | 知识关联分析触发（白名单门禁 403 / AI 未启用 503）/ 已有报告回显 |
| GET/POST `/api/knowledge`，PUT/DELETE `/api/knowledge/{id}` | 知识库条目管理（写操作受配置锁闭强校验 423）+ 注入状态回显（{enabled, nicks, entries}） |
| GET `/api/jobs/{id}/export?zone=` | CSV 导出（全量/差异） |
| GET `/api/tasks` POST `/api/tasks/{id}/regenerate` DELETE `/api/tasks/{id}` | 任务跟踪 |
| GET/POST `/api/settings/tasks`，GET `/api/settings/ai|runtime`，POST `/api/settings/ai/test`，GET `/api/ai/status` | 设置与 AI 状态 |
| GET/POST `/api/config-lock` | 配置锁闭状态查询 / 开启·解除（body：`action=lock\|unlock` + `key` 管理密钥） |
| POST `/api/jobs/{id}/rerun-nicknames` | 修改配置后重跑本批次「同昵称」全部文本（custom/textline 分支按 jobType 自动处理；textline=全批次） |
| POST `/api/textline-jobs/{id}/rerun-nicknames` | 同上（textline 类型入口；body 可带 key_positions/encoding_a/encoding_b） |
| POST `/api/custom-jobs/{id}/rerun-nicknames` | 同上（custom 类型入口；body 可带 start/end/key/scene_sort） |
| GET `/api/ctis-dyn/label?col_seq=&code=` | CTIS 动态栏位子字段名查询（悬停提示用，取自已导入解析配置） |

## 十、常见问题

- **导入 CSV 报 Maximum upload size exceeded**：旧版本限制，现上限 100MB；如仍遇到请升级。
- **AI 任务失败：request timed out**：生成完整报告耗时较长，建议 `timeout = 300` 以上；已内置流式与重试。
- **模型报上下文超限**：调小 `max-prompt-chars`（如 48000），系统会自动压缩提示词重试。
- **对比结果显示「第几列」而非字段名**：请先在设置页完成列名映射导入，映射按文件名自动匹配。
- **状态旁 ⚠ 主键重复**：KEYSEQ 配置与数据不符，请重检配置（结果仍可查看）。
- **改了 config.ini 不生效**：配置重启生效（界面提示 501 的设置项均属此类）。

## 十一、v0.9.19 功能提升

1. **批次概览提示折叠**：批次详情/各类批次页的提示行（无对应规则、解压失败、未能读取文件、未纳入核对等）超过 500 字仅展示前 500 字，点击「展开」查看全部、「收起」折叠。
2. **CTIS 动态栏位子字段跳过**：OMITSEQ 序列支持复合令牌「父列号-子编号」（如 `OMITSEQ=4/107-1B/107-1C`）——命中子字段（按 `~~` 解析出的 1B/1C 等）不参与对比、不进差异概览；同父栏位其余子字段正常比对。配置悬停提示（ⓘ）对复合令牌显示子字段名（取自已导入的 CTIS 动态栏位配置；查询接口 `GET /api/ctis-dyn/label`）。
3. **配置锁闭（🔒）**：设置页顶部「开启锁闭/解除锁闭」，均需输入管理密钥（base64 落盘 `configs/.admin_key`，出厂默认 `330e2dcc7cce4a3da57d7295fb189daf`；状态落盘 `configs/.lock_state.json`，重启保持）。锁闭期间：设置页所有选项模糊不可见、不可操作；所有会写本地配置的接口（config.ini、configs/*.conf、各类配置存储）一律拒绝（HTTP 423），前端提交就地提示「仅驻留本次页面」。
4. **修改配置后重跑同昵称**（需求⑤）：普通结果页配置面板新增「↻ 重跑同昵称」——以修改后配置重跑本批次所有同昵称文本；普通文本对比结果页新增配置卡（主键区间/编码）与「↻ 重跑本批次全部文本」；自定义格式结果页新增配置卡（段起止/主键/场次排序）与「↻ 重跑同昵称」。进行中（RUNNING）的作业自动跳过。
5. **配置管理**（需求⑥⑦⑧）：选择配置文件后仅展示该文件内配置项（含「全部配置」选项）；修改保存按来源文件+行号精准覆盖原行（不再新增一条，另存为除外）；删除按来源文件+行号精准删行（不波及其他文件同名规则；无行号信息时保留旧跨文件删除行为并二次确认）。
6. **段对比场次排序**（需求⑨）：提交/结果页可配置「场次排序」，段内同场次标签（如 `:61:`）的块之间按排序键重排后再对比，其他行相对顺序不变。两种模式：① `行号,起~止`（段内第 N 行 1-based 字符闭区间，如 `1,21~36`；多组用 `;` 分隔）；② `/正则/`（场次块内首个命中，取捕获组 1 或整命中，如 `/[0-9]{9}/`）。取不到键的块保持原位。
