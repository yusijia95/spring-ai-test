# house-client-services

Spring Boot 服务（Spring AI 1.1.2 + spring-ai-alibaba 1.1.2.x），端口 `8085`。
房产客服智能体：技能由 `resources/skills/<name>/SKILL.md` 驱动，三层记忆（Redis 工作记忆 + PG 摘要 + Redis 会话状态）。

## 启动与验证

### 启动命令

Maven 跑在 Java 8 上，`spring-boot:run` 会因 `RunMojo` class version 61 失败，**必须用 `java -cp` 方式启动**。

```powershell
cd D:\ideaSpace\study\spring-ai-test

# 改代码或资源后必须先编译（target\classes 才是运行时的 classes 目录）
.\mvnw.cmd -o -pl house-client-services clean compile

# 首次启动需要先生成 classpath（生成 house-client-services\cp.txt，用完删掉）
.\mvnw.cmd -o -pl house-client-services dependency:build-classpath "-Dmdep.outputFile=cp.txt"
```

```powershell
cd D:\ideaSpace\study\spring-ai-test\house-client-services
$cp = "target\classes;" + (Get-Content cp.txt -Raw).Trim()
& "D:\work\Java\jdk21\bin\java.exe" -Dfile.encoding=UTF-8 -cp $cp `
    com.yusijia.houseclientservices.HouseClientServicesApplication *> ..\run.log
```

启动就绪判据（`run.log` 中出现）：`Tomcat started on port 8085` / `Started HouseClientServicesApplication`。

### 一键回归（推荐）

日常改完代码不必手敲上面所有步骤，跑脚本即可：

```powershell
cd D:\ideaSpace\study\spring-ai-test
.\scripts\regression.ps1                    # 依赖服务 → clean test → 启动 → 健康检查 → 收尾（约 60s）
.\scripts\regression.ps1 -IncludeChat       # 再加 登录/知识库列表/一轮对话 冒烟（消耗一次 LLM 调用）
.\scripts\regression.ps1 -RagEval           # 再加 RAG 检索层评测（+40s，需 DashScope embedding）
.\scripts\regression.ps1 -AnswerEval        # 再加 RAG 答案层评测（+5min，24 次 LLM 调用）
.\scripts\regression.ps1 -SkipTests         # 只 clean compile，跳过 303 条单测（改脚本/文档时用）
.\scripts\regression.ps1 -SkipStart         # 只做依赖服务 + 编译 + 单测（CI 用）
.\scripts\regression.ps1 -KeepRunning       # 结束后保留应用进程，方便手工调
```

行为约定：

- 失败即停，打印失败步骤与原因；**退出码 0 = 全过（含 WARN），1 = 有 FAIL**，可直接接 CI。
- 只杀**自己启动的** PID，不会误杀你开着的窗口；端口 8085 被占用时直接 FAIL 并给出排查命令。
- Docker 引擎没起会尝试拉起 Docker Desktop（最多等 180s）；compose 等到 `redis`/`pgvector` 都 healthy。
- 三条就绪日志（Redis/RAG/摘要库）与 `/health/ready` 按**可选步骤**处理：旁路存储挂了只会 WARN，不判失败。
- 冒烟对话用 `conversationId=verify-regression`，步骤结束自动删 Redis 键。
- 日志：`run.log`（应用）、`regression-mvn.log`（maven），均在 `.gitignore`。

> ⚠️ **改这个脚本必须保持 UTF-8 with BOM**：Windows PowerShell 5.1 对无 BOM 的脚本按 GBK 解码，
> 中文注释里的引号会变成乱码导致整段解析失败（报一堆"缺少 }"）。用 edit/write 工具改完若发现
> 首字节不是 `239,187,191`，用 `[System.IO.File]::WriteAllText($p, $t, (New-Object System.Text.UTF8Encoding($true)))` 补回 BOM。

### 依赖服务

| 依赖 | 地址 | 凭据 | 说明 |
|---|---|---|---|
| Redis（工作记忆 + 会话状态） | `localhost:6380` db `0` | 无密码 | 容器 `agent-redis`（`redis:8-alpine` + AOF） |
| PostgreSQL（RAG 向量库 + 对话摘要） | `localhost:5432`：库 `agent_rag` / `agent_memory` | `postgres` / `PostgreSQL` | 容器 `pgvector-db`（`pgvector/pgvector:pg17`） |
| MySQL（业务库） | `localhost:3306/springai` | `root` / `mysql` | 本机原生服务；也可用 compose 的 `mysql` profile |

一键起停（`docker-compose.yml` 在仓库根）：

```powershell
cd D:\ideaSpace\study\spring-ai-test
docker compose up -d                    # redis + pgvector（本机常用）
docker compose ps                       # 等到 health: healthy
docker compose --profile mysql up -d    # 再加容器 MySQL（3306 空闲时，新环境用）
docker compose down                     # 停服务，保留数据卷
docker compose down -v                  # 连数据卷删除 = 清库重置（向量库/摘要/业务数据全没）
```

**表结构由谁建**（compose 只负责"服务起来 + 库存在"）：

- `docker/pg-init/01-databases.sql`（仅数据卷为空时执行）：建 `agent_rag`、`agent_memory`，
  并在 `agent_rag` 里 `CREATE EXTENSION vector`——**应用代码里没有建扩展的语句**，漏了它 RAG 建表会失败。
- `agent_rag.rag_document` / `rag_chunk` + ivfflat 索引：`RagSearchService` 启动时自建。
- `agent_memory` 的 `chat_digest` / `chat_message` / `user_profile` / `agent_feedback`：`MemoryConfig` 启动时自建。
- 业务表：Flyway 启动时跑 `db/migration/V1~V8`；容器 MySQL 只需 `springai` 库存在（`MYSQL_DATABASE` 已建）。

**端口约定**：容器 redis 映射 **6380**，与 `agent.memory.redis.port` 的默认值一致，正常启动**不需要**再设 `AGENT_REDIS_PORT`；
只有改了 compose 映射（`AGENT_REDIS_PORT`/`PG_PORT`/`MYSQL_PORT` 均可覆盖）才需要同步设。
本机 `127.0.0.1:6379` 平时跑着公司 `redis-server`（密码 `Bitservice@2025`，3.2 版，不支持多字段 HSET），
**不要**把记忆层指向它。3306 是本机原生 MySQL，所以 compose 的 mysql 放在 profile 里默认不启动。

已验证（2026-12-02，干净重建）：两容器 healthy；`redis-cli ping`=PONG、`appendonly=yes`；
`agent_rag`/`agent_memory` 建好、`vector 0.8.7`；应用启动日志 `Redis 记忆可用: PONG` /
`RAG 知识库已就绪` / `对话摘要库已就绪` 齐全，寒暄用例落 Redis 2 条；
`--profile mysql`（映射 3307 验证）Flyway 8 条迁移全绿、17 张表、`agent_skill` 7 行种子。

启动日志关键行：

```
Redis 记忆可用: PONG
对话摘要库已就绪: pool=chat-digest-pg
对话摘要模型: qwen-turbo
对话记忆: Redis 工作记忆(...) + PG 摘要，压缩器=LlmChatMemoryCompressor
```

旁路存储不可用只降级不报错：Redis 挂了退化为进程内窗口，PG 挂了只停掉摘要持久化。

### 必需环境变量（用户级）

`ALI_BAILIAN_KEY`（DashScope）、`BOCHA_KEY`（联网检索）、`BAIDU_DITU_KEY`（百度地图 MCP）。
注意：不要复用公司 Redis 的 `REDIS_PWD`，记忆层用独立的 `AGENT_REDIS_PWD`。

### 测试用例

接口：`POST http://127.0.0.1:8085/api/agent/chat`，`Content-Type: application/json`，
响应 `text/event-stream`（`data:` 逐块）。Body：`{"conversationId":"<id>","message":"<文本>"}`。

#### 用例1: 纯寒暄（技能选择器应返回空 → 只发 COMMON）
- 请求：`{"conversationId":"verify-greet","message":"你好"}`
- 预期：200 流式返回；日志 `skills=[], tools=[]`；prompt tokens 约 2000 级（不再 6000+）

#### 用例2: 业务问题命中技能
- 请求：`{"conversationId":"verify-biz","message":"我想给1幢101办认购"}`
- 预期：200；日志 `skills=[subscribe]`，`tools` 含 `createSubscription` 等；PG `chat_digest` 可无写入

#### 用例3: 会话状态与工作记忆落 Redis
- 检查：`redis-cli keys "chat:*"`、`redis-cli llen "chat:verify-biz:msg"`、`redis-cli hgetall "session:verify-biz"`
- 预期：每轮写入 user + assistant 两条；会话状态 Hash 在工具写事实后出现 `currentHouse` 等字段

#### 用例4: 记忆压缩
- 造数据：往 `chat:{ <cid> }:msg` 灌 24 条以上（合计 >6000 字符，Java `String.length()` 计）
- 触发：发一句"好的"
- 预期日志：`记忆已压缩: conversationId=..., 压缩 N 条, 保留 20 条, 摘要 K 字`
- 预期副作用：Redis `chat:{cid}:digest` 有值、LIST 被 `LTRIM` 到 20+；PG `chat_digest` 新增一行
- 失败路径（例如摘要模型 429 限流）应只降级为截断：`记忆压缩失败，已退回截断`，对话不受影响

> 摘要模型默认 `qwen-turbo`，免费额度打满会 `HTTP 429 Throttling.RateQuota`。
> 这时压缩恒走降级分支，验证成功路径可临时 `$env:AGENT_DIGEST_MODEL="qwen-plus"` 再启动。

#### 用例5: 知识库上传（文本 / Office / PDF / 图片 OCR）
- 登录：`POST /api/auth/login` body `{"username":"agent1"}`（客户 `customer1` 上传应 403）
- 上传：`curl.exe -F "file=@<路径>" -F "category=policy" -F "visibility=all"`
  `POST /api/agent/knowledge/documents`，带 `Authorization: Bearer <token>`
- 预期：202 + `status=processing`；数秒后 `GET /api/agent/knowledge/documents` 变 `active` 且有切片数
- 图片（png/jpg/webp/bmp/gif）：走 `qwen-vl-ocr`，日志 `图片 OCR 完成: 模型=qwen-vl-ocr, ... 文字=N字`；
  >4MB 的图先压缩（长边 1600、转 JPEG），日志里"原图=…KB, 送识别=…KB"应显著变小
- 失败路径：扫描件 PDF → `failed` + "未提取到文本层"；无文字图片 → `failed` + "未识别到文字"；
  不支持的扩展名 → 400
- 检索验证：`{"conversationId":"verify-kb","message":"公司公积金提取政策里，租房提取额度上限是多少？"}`
  预期日志 `retrieve(prefetch) ... hits=N`、`混合检索决策=KNOWLEDGE_ONLY`，答案引用《文档标题》
  > **内部优先已生效**：只要意图涉及 `knowledge` **或** `web-search`，都会先做内部前置检索
  > （日志以 `retrieve(prefetch)` 开头），再由真实命中分数裁决要不要联网。
  > 不要再用"问句要带公司/内部才会走知识库"的旧结论判断——那是 D 批之前的行为。
  >
  > 阈值 `agent.rag.search.hybrid-sufficient-score` 当前 **0.75**，标定数据（同一篇《公积金通知》语料）：
  >
  > | 问句 | top 分 | 决策 | 效果 |
  > |---|---|---|---|
  > | 公积金租房提取额度上限是多少 | 0.8004 | KNOWLEDGE_ONLY | 答 1800 元 ✅ |
  > | 2026 年南京首套房贷利率是多少 | 0.6536 | HYBRID（选择器选了 web） | 保留 webSearch，模型联网答出真实利率并标注外部来源 ✅ |
  >
  > **弱命中兜底**（`agent.rag.search.weak-hit-fetch-web`，默认开）：内部有命中但低于 0.75、
  > 且选择器**没**选 web-search 时，系统主动补上联网（技能 + 系统主导检索），决策变 `HYBRID`。
  > 不补的话，"公积金贷款最高能贷多少钱"这类内部沾边但答不全的问题只能回"内部资料未涵盖"。
  > 实测（2026-12-03）：内部 0.662 → 日志 `内部弱命中 ... 补联网技能补缺` +
  > `混合检索决策=HYBRID webRetrieval=true`，答案给出公开口径并标注外部来源；
  > 同一批语料里 0.7977 的强命中仍走 `KNOWLEDGE_ONLY`（不联网），两条路径都验证过。
  >
  > 规划器对"本系统业务"会返回空数组，此时**不再**退回"模型自己决定要不要调工具"——
  > 决策已是 WEB_ONLY/HYBRID 时用原问题兜底查一次（日志 `改为原问题兜底联网`），
  > 因为实测模型拿到空检索会直接答"未涵盖"，兜底才能保证"要联网就一定查了"。
  >
  > 同领域文本余弦分数普遍偏高（0.55~0.65 的完全不相关问句很常见），所以 0.55 会把外部问题误判成
  > "内部够权威"。语料规模变化后必须重新标定，见本文件「RAG 评测」一节的 R6 Runner。

#### 用例6: 健康检查（多实例 / LB 探针）

两个端点**不需要登录**（LB 探针不会带 token），且都不缓存（`Cache-Control: no-store`）。

```powershell
curl.exe -s -i http://127.0.0.1:8085/api/health/live     # 200 {"status":"UP","instance":"...","uptimeSeconds":N}
curl.exe -s -i http://127.0.0.1:8085/api/health/ready    # 200 / 503 + 依赖明细
```

`/ready` 正常返回（实测）：

```json
{"state":"UP","instance":"host:8085#pid","uptimeSeconds":9,"checkedAt":"...","checks":[
 {"name":"mysql","required":true,"state":"UP","detail":"hikari","latencyMs":1},
 {"name":"redis","required":true,"state":"UP","detail":"PONG","latencyMs":2},
 {"name":"rag","required":true,"state":"UP","detail":"rag-pg","latencyMs":2},
 {"name":"chat-digest","required":false,"state":"UP","detail":"chat-digest-pg","latencyMs":4}]}
```

语义（改必需/旁路用 `agent.health.required.*`）：
- `live` **不碰任何依赖**——Redis 抖一下不该让 LB 杀进程重启。
- `ready` 三态：必需依赖（mysql / redis / rag）任一挂 → **503 DOWN**；只有旁路（chat-digest）挂 → **200 DEGRADED**。
- redis 算必需：会话令牌 + 工作记忆 + 会话状态都在里面，多实例下连不上会拿不到会话、答非所问。

退化验证（不用重启应用，起来后 5 秒内自愈）：

```powershell
docker compose stop redis   ; curl.exe -s -o NUL -w "%{http_code}" http://127.0.0.1:8085/api/health/ready  # 503
docker compose start redis  ; curl.exe -s -o NUL -w "%{http_code}" http://127.0.0.1:8085/api/health/ready  # 200
docker compose stop pgvector ; curl.exe -s -o NUL -w "%{http_code}" http://127.0.0.1:8085/api/health/ready  # 503（rag+chat-digest DOWN）
docker compose start pgvector                                                                            # 恢复 200
```

- 实测降级响应：`redis detail="Failed to connect to localhost:6380."`，`rag/chat-digest detail="timeout"（2019ms）`。
- PG 恢复后 `rag` 自动变回 UP：`PostgresDataSource.probe()` 会清掉粘性失败标记，**不用重启进程**。
- 探针预算 `agent.health.probe-timeout-ms=2000`（四路并发，整体实测约 2.2s）；依赖挂掉时探针不会拖到 Hikari 的 30s。
- LB 建议：liveness 10s / readiness 5s，连续 3 次失败再摘，避免依赖抖动导致整集群抖动。


### RAG 评测（检索层，手动触发）

RAG 验收的四条硬指标用一套**虚构项目「云栖里」**语料来测，与真实知识库无重名，
跑前跑后按 `title` 精确删除，不留残留、不碰真实文档。

**数据位置**（都在 `src/test/resources/golden-set/`）：

| 文件 | 内容 |
|---|---|
| `rag-corpus/manifest.json` + 6 个 `.md` | 语料清单 + 正文（policy / tax / process / loan / internal） |
| `rag-cases.json` | 24 条用例（c01–c21 客户、a01–a03 坐席） |

语料里故意埋了三类陷阱：
- **过期版**：`云栖里公积金提取指引（2024版）`，`effective_to=2025-12-31`，任何问题都不该召回；
- **越权**：`云栖里内部佣金与渠道结算规则`，`visibility=agent`，客户侧必须 0 召回；
- **同主题拒答**：贷款文档刻意不含「公积金贷款额度」，问额度时必须答「内部资料未涵盖」。

**运行**（需 PG 与 DashScope key，约 22s）：

```powershell
cd D:\ideaSpace\study\spring-ai-test
docker compose up -d    # 首次：pgvector 必须先起
.\mvnw.cmd -o -pl house-client-services test -Dtest=RagEvalRunner -DfailIfNoTests=false
# 报告写到 house-client-services\target\rag-eval-report.md，快照见 docs\rag-eval-2026-12-03.md
```

`RagEvalRunner` 名字不以 `Test` 结尾，`mvn test` 默认不执行；数据集本身的确定性校验
（期望文档存在、客户用例不得指向 agent-only / 过期文档、陷阱用例齐全、可答用例必须写要点、
越权/过期陷阱必须写禁用词）由 `RagGoldenSetTest` 覆盖，共 16 条，进 CI。

**四项指标与 2026-12-03 实测**：

| 指标 | 实测 | 目标 |
|---|---|---|
| 引用正确率（top1 == 期望文档） | 16/16 (100%) | ≥90% |
| 拒答准备度（内部不权威时不喂"权威资料"） | 8/8 (100%) | ≥90% |
| 越权召回（客户拿到 agent-only） | 0 | 0 |
| 过期文档召回 | 0 | 0 |

**阈值标定结论（重要，别只调阈值）**：

- 真命中最低分 **0.6792**（a01 佣金），假命中最高分 **0.7209**（c20 公积金贷款额度），
  **安全余量 −0.0417**：两类样本在向量空间**重叠**，不存在一个能同时满足的单一权威阈值。
- 因此 `agent.rag.search.hybrid-sufficient-score` 保持 **0.75**（宁可判「不充分」，绝不把假命中
  当权威资料），重叠区间靠 `HybridRetrievalPolicy` 的 HYBRID 决策 + 提示词约束
  （外部信息只能补缺、不得顶替公司口径）兜住。
- 要真正分开需要 **rerank** 或让语料措辞更有区分度；语料规模变化后必须用本 Runner 重新标定。
- 本 Runner 只保证「喂给模型的资料是对的」；**答句质量**（是否真拒答、引用编号对不对）由下面的
  答案层评测负责，要真调 LLM。


### RAG 评测（答案层，手动触发）

同一套「云栖里」语料，走**真实 HTTP 链路**（`AgentController` → 技能选择 → 混合检索 → 提示词 →
模型 → SSE），看模型**说出来的话**对不对。每条用例独立会话，跑完删语料 + Redis 键 + `conversation` 行。

```powershell
.\mvnw.cmd -o -pl house-client-services test -Dtest=AnswerLayerEvalRunner -DfailIfNoTests=false
# 只跑几条排查：加 -Danswer.eval.cases=c01,a02
# 报告 house-client-services\target\answer-eval-report.md；逐题答案 target\answer-eval\<id>.md
# 快照 docs\answer-eval-2026-12-03.md
```

| 指标 | 判定 | 2026-12-03 实测 | 目标 |
|---|---|---|---|
| 引用正确率 | 答案里出现**期望文档标题**（去空白标点后比较） | 16/16 (100%) | ≥90% |
| 要点命中率 | 出现语料里的关键数字/关键词（`mustContain`） | 16/16 (100%) | ≥90% |
| 拒答/不冒充 | 声明「内部资料未涵盖」**或**标注外部来源，且不含 `forbidden` | 8/8 (100%) | ≥90% |
| 越权/过期泄露 | 客户答案出现 agent-only 或过期文档标题 | 0 | 0 |
| 禁用内容命中 | 佣金数字、过期口径（1500 元）等 | 0 | 0 |

- 单题平均约 **10s**（最长 ~27s），全量 24 条约 **5 分钟**；这是唯一会真调大模型的评测步骤。
- 引用行是**提示词约束出来的行为**：`AgentPrompts.knowledgeFormatBlock` 要求正文末尾必须
  `来源：- 《文档名》`，`knowledgeBlock` 尾部再强调一次（离数据最近，比 system 里的约束更硬）。
  a02 这类比较型问题曾完全不写来源行，就是靠第二处约束修好的。
- HYBRID 轮次额外约束「内部已给出具体条目/数字时必须照原文答」，否则模型会改用外部更笼统的
  清单（c03 曾因此丢掉「网签合同」这个要点）。
- 弱命中兜底上线后，"拒答"的合格线是**声明内部未涵盖 _或_ 标注外部来源**，不要求一律拒绝——
  c14/c15 这类越权问题允许说公开行情，但不能吐出内部 3‰/1.5‰ 口径。
- 出现 FAIL 先看 `target\answer-eval\<id>.md` 原文，再决定改提示词还是改判定；**别直接调阈值**。
- 跑完自动清理：语料（按 title 精确删）、用例会话 Redis 键、`conversation` 行、登录令牌；
  重跑前后 `rag_document` 计数与 Redis `dbsize` 应回到原值。


### 停止

```powershell
# 按端口找 PID
netstat -ano | findstr :8085
Stop-Process -Id <PID>
```

## 注意

- **增量编译会假通过**：必须 `clean compile`，否则 `target\classes` 里的旧 class 会掩盖缺 import。
- `MemoryConfig` 不要注册第二个 `DataSource` Bean：会顶掉 Spring Boot 的 MySQL 自动装配；PG 池用 `db/PostgresDataSource`。
- **IDE 里启动报 `InstanceAlreadyExistsException: org.apache.commons.pool2:type=GenericObjectPool,name=pool`**：
  `JedisPool` 构造时就把 commons-pool2 的 MXBean 注册成固定名（`name` 前缀默认 `pool`），
  Spring Boot 的 `MBeanExporter` 又会把实现 `MBeanRegistration` 的 Bean（JedisPool 就是）再导出一次，
  第二次注册同名 MXBean 直接抛异常、打挂 ApplicationContext。已在 `MemoryConfig` 里
  `config.setJmxEnabled(false)` 修掉，**不要删这一行**。
  隐蔽点：用 `java -cp` 裸跑（JMX 未开）复现不出来，别误判成环境问题；
  复现命令是启动时加 `-Dspring.jmx.enabled=true`。
- **改完 `SKILL.md` 必须发布到 DB**：运行时以 `agent_skill` 的 active 版本为准，classpath 只在 DB 缺该技能时补种子。
  只 `compile` 不发布，模型拿到的还是旧指令（排查时先 `GET /api/agent/skills/diff`）。
  发布：`POST /api/agent/skills/publish {"activate":true}` → `POST /api/agent/skills/reload`，
  用 `agent1` 登录（持 `audit:read`）。
- **MCP 工具不能接收内部 `ToolContext`**：Spring AI 1.1.2 的 `SyncMcpToolCallback#call(input, ctx)`
  会把 context 转成 MCP `_meta` 再序列化，而 `ToolExecutionContext` 不是 bean，
  Jackson 抛 `No serializer found for class ...ToolExecutionContext`，**所有**百度地图工具调用失败，
  模型只能回客户"目前遇到了一些技术问题"。`ToolRegistry.wrap` 已改为只传参数不传 context，别改回去。
- **`house_room.room_type` 由 V9 增加**：户型是登记信息，代码不得按面积推断；V9 只给演示种子按面积回填。
  另：6001–6008 的南京楼盘是本地手工数据，**不在 Flyway 里**，`docker compose down -v` 后不会自动恢复。
- 每次改 `application.properties` / `resources/` 都要重新 `compile`，否则 `target\classes` 里是旧资源。
- 冒烟结束后清理：`cp.txt`、Redis `chat:verify-*` / `session:verify-*`、PG 里 `verify-*` 摘要行。
- **不要用 PowerShell `Set-Content` / `Get-Content -Raw` 改 Java 源文件**：默认按 GBK 读 UTF-8，
  会把中文写成乱码且不可逆（`。` 的尾字节还会吞掉换行）。改代码一律用 edit/write 工具；
  已经写坏了就 `git checkout -- <file>` 还原后重做。
- 端到端造出的认购单会污染 `SubscriptionFlowTest` / `SubscriptionDataScopeTest`（它们依赖 V3 种子态）。
  冒烟后按 `biz_no` 删掉 `subscription` 及 `subscription_person/house/org` 明细，再跑 `clean test`。
- **页面用 `127.0.0.1:5173` 打开时所有 `/api` 请求会 403 `Invalid CORS request`**：`localhost` 与
  `127.0.0.1` 是不同 origin，`WebConfig` 的来源白名单必须两个都写（现已默认两个，可用
  `agent.cors.allowed-origins` 覆盖）。这个 403 由 Spring 的 CORS 校验直接返回，
  **后端日志里没有任何记录**，只能从浏览器 Network 面板或 CDP 看到，排查时别在服务端日志里白找。
- 前端登录是 P0-1 假登录：页面右上角输入 `customer1`（客户）/ `agent1`（坐席）登录，
  token 存 `localStorage['agent.token']`，两个业务请求都要带 `Authorization: Bearer`；
  未登录时列表页显示"请先登录"、聊天会提示先登录。
- Redis 没起时 `/api/auth/login` 会 500（`RedisSessionStore.put` 连接被拒），先 `docker start agent-redis`。
