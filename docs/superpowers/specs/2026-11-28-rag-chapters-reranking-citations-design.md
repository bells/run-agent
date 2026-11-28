# RunAgent 章节切分、重排与引用溯源

## 目标与范围

让用户在 RunAgent 的书籍问答中看到哪条建议依据哪本书、哪个章节。用同一批人工标注的问题分别验证章节切分和重排的收益。

首版在 RunAgent 仓库内交付。线上验证入口为 `/api/v1/chat` 与复用该链路的站主续聊。赛事备赛分支中的书籍建议复用引用规则，确定性生成的赛历、成绩和天气继续走各自的证据链。训练统计建议、单次跑步复盘和旧版开发入口可使用改进后的书籍索引，逐条引用仅在上述 v1 聊天分支启用。维持 `SimpleVectorStore`、现有 Embedding 模型和 MCP 边界。

## 架构选择

| 方案 | 取舍 |
| --- | --- |
| **章节切分、本地词面重排、结构化引用** | 推荐。复用向量召回与一次回答生成，优先验证训练术语、缩写和章节名的排序收益。对同义改写的排序仍主要依赖向量召回。 |
| 章节切分、本地交叉编码器重排、结构化引用 | 语义相关性更适合由专用重排模型判断。需要额外部署模型、准备推理资源并测量延迟，适合作为后续实验。 |

```mermaid
flowchart LR
    Books[EPUB / Markdown / TXT] --> Chapters[提取章节与定位信息]
    Chapters --> Chunks[章内切块并登记片段 ID]
    Chunks --> Index[SimpleVectorStore]
    Query[用户问题] --> Search[向量候选]
    Index --> Search
    Search --> Rank[可选本地重排]
    Rank --> Evidence[取最多三条书籍证据]
    Evidence --> Answer[一次模型调用生成带证据编号的回答]
    Answer --> Validate[Java 校验编号并生成来源]
    Validate --> Chat[聊天响应与站主会话回放]
```

## 1. 按文档结构切分

- `KnowledgeDocumentLoader` 保留现有每本书选一个格式的逻辑。EPUB 按 OPF 的 spine 阅读顺序读取 XHTML，用目录指向的文档和锚点识别章节，兼容 EPUB 3 导航目录和 EPUB 2 NCX。没有可用目录时取正文标题。目录或标题缺失的有效正文按对应阅读单元切分，章节名可空。移除导航等非正文内容，保留列表与段落顺序。
- Markdown 按标题层级切段，代码围栏里的标题标记视为正文。TXT 沿用现有纯文本切分，对无章节结构的文本保留书名级来源。任何格式都使用实际提取到的章节名，不生成 EPUB 页码。
- `KnowledgeIndexService` 对每个结构单元复用 `TokenTextSplitter`。片段不得跨章节边界。保留全库切块上限和过长尾块检查。EPUB 解析只读归档内受限条目，禁用 DTD、外部实体与外部资源解析，并限制解压读取量。解析无有效正文时沿用当前索引初始化失败路径。
- 索引记录 `sourceId`、`sourceTitle`、可空 `chapter`、内部 `sectionId` 和 `chunkIndex`。`Document.id` 由来源 ID、文件内容摘要、章节定位符、切分参数及版本和章内序号确定。同一源文件和切分配置重建时 ID 一致。源文件或切分策略变化可产生新 ID。内部章节定位符可对应 EPUB 的 spine 条目及锚点，公开响应只给书名、章节和片段 ID。
- 索引模式支持 `FLAT` 和 `SECTION`，默认 `FLAT` 并保留原指纹。`SECTION` 将解析与切分方案版本纳入 manifest fingerprint。重建使用并行的索引文件路径，复用原有保存和校验流程。保留旧索引及 manifest 供回滚，重建验证成功后再切换配置。

## 2. 在向量候选内重排

- 在 `KnowledgeSearchService` 增加一个明确的书籍证据检索入口，供 `RunningEvidenceService` 与评估入口调用。重排启用时以 `candidateK=12`、最终 `K=min(3, RAG_TOP_K)` 为起点，沿用原相似度阈值。候选集为空时保留 `NO_MATCH`。旧版 QA Advisor、Workflow 和多 Agent 继续使用原 `retrieveDocuments` 语义。
- 本地重排先对问题、章节标题和片段文本做 Unicode 归一化及大小写折叠，汉字采用相邻双字，英文和数字采用完整词项，保留 `VDOT`、`T`、`I` 等跑步用语。按命中问题词项的比例计算词面相关性，章节内的同一命中权重更高。零命中的候选只保留向量排名贡献。
- 采用加权 RRF 合并两种排名。起始得分为 `2 / (10 + vectorRank) + 1 / (10 + lexicalRank)`，排名从 1 开始，词面零命中时第二项为零。同分保留原向量顺序。无词面信号、开关关闭或重排失败时直接返回向量前 3 条。向量分数与重排顺序独立记录，避免对外把融合得分当成向量相似度。
- 重排只在 Java 进程内对小候选集执行，使用现有检索超时和上下文上限。只观测耗时、候选数量和降级原因，运营日志不记录问题、书籍标题、正文或向量。

## 3. 把回答与来源绑定

`RunningEvidenceService` 对实际传进提示词的最多三段正文分配本轮编号 `E1` 至 `E3`，每个编号指向一条带元数据的索引片段。`RunAgentService` 通过 Spring AI 的类型化输出接收回答段落，每段包含 `text` 和 `sourceRefs`。书籍观点与训练结论需关联本轮证据，一般建议可使用空引用。会话历史只用于理解上下文，其中的来源编号不参与本轮校验。

Java 校验输出结构、段落长度和引用编号。只允许引用当轮实际送入模型的片段，去掉重复引用。引用不存在、正文含模型自行插入的引用标记或超过输出限制的段落不发布。结构解析失败或没有可发布的内容时，返回固定的依据不足提示，避免为了补引用再发起一次模型调用。模型调用故障沿用现有错误路径，赛事建议仍可独立降级。最终文本继续经过现有逐字复述检测。

### v1 响应契约

保留 `content` 和 `evidence.knowledge.sources`。服务器在已校验的段落后添加 `[1]` 等编号，首版在 `content` 末尾附上对应书名和可用章节，现有 Watson Running 页面无需改解析器就能展示来源。`evidence.knowledge.citations` 提供相同的结构化结果，供后续实现按编号展示来源时使用。

```ts
interface KnowledgeCitation {
  number: number;
  chunkId: string;
  title: string;
  chapter?: string;
}

interface KnowledgeEvidenceWithCitations {
  status: 'READY' | 'NOT_REQUESTED' | 'UNAVAILABLE' | 'NO_MATCH';
  sources: { title: string; chapter?: string }[];
  citations?: KnowledgeCitation[];
}
```

后端使用同字段 Java record。`sources` 保留已有的检索来源含义，`citations` 只包含最终回答实际使用的来源。编号按首次出现顺序分配，从 1 开始。公开响应和会话 JSON 只保存来源元数据及最终回答，正文证据留在请求内。站主续聊沿用 SQLite 的 `evidence` JSON 列，旧会话缺少 `citations` 也能读取。重放使用回答生成时保存的来源信息，从而支持索引重建后的旧记录。

## 实施顺序与验收

| 顺序 | 代码入口与交付 | 验收 |
| --- | --- | --- |
| 1. 建基线并实现章节索引 | `KnowledgeDocumentLoader`、`KnowledgeIndexService`、现有评估入口 | 合成样本覆盖 EPUB 2/3、标题缺失、同名章节、长章节、跨章节边界、坏归档与 ID 重建一致。取得旧切分和新切分的可比召回结果。 |
| 2. 实现本地重排 | `KnowledgeSearchService`、`RunningEvidenceService`、评估入口 | 在同一候选集验证精确术语提位、零信号与异常回退。用实际服务入口跑评估，并记录候选 Recall@12、最终 MRR@3 和 Precision@3。 |
| 3. 串联逐条引用 | `RunAgentService`、`RunningEvidenceService`、`PrivateChatController` 与现有会话读写测试 | 验证有效引用、伪造及历史编号、空检索、超长复述、坏模型输出、老会话读取、新会话回放和旧客户端渲染。确认公开响应没有片段正文、EPUB 内部路径或本地文件路径。 |
| 4. 客观比较后启用 | 本地检索评估及部署配置 | 先生成旁路新索引并 smoke test，再切换索引。重排和引用独立开关，先在测试环境验证。启用引用前验证回滚版本可读取带 `citations` 的会话 JSON，或先部署兼容读取版本。 |

建议首轮收集 30 条人工标注问题，覆盖训练缩写、同义改写、书籍观点对照和无答案问题。用相同的书籍、Embedding 模型、问题、阈值与最终 K 比较三组，A 为现有切分和向量排序，B 为章节切分和向量排序，C 为章节切分和重排。按人工标注的原书段落核对三组结果，必要时在本机把旧片段映射到原段落，避免用不同索引的片段 ID 直接比较。

建议把重排上线门槛定为 C 的总体 MRR@3、Precision@3 与同义改写子集的 MRR@3 均不低于 B，精确术语子集的 MRR@3 提升，且重排自身 p95 新增耗时不超过 50 ms。达不到门槛时保持重排关闭，保留测量结果。所有对外引用必须通过 ID 校验。另人工核对引用片段是否实际支撑相应结论，并在样本中核对无依据回答的表现。私有评估问题和正文只在本机使用，涉及真实生成质量的验证使用合成或可公开材料，单独报告结果。

实现后执行 `./gradlew test`、`./gradlew evaluation` 和 `./gradlew build`。分开记录合成契约测试、人工标注的本机检索结果和指定模型的真实问答验证，按各自的证据报告效果。
