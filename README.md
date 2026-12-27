# AI 作业批改独立服务（ai-homework-grader）

独立可部署的 AI 作业批改后台服务，提供试卷原卷结构化分析、答卷/原卷上传拆页、多模态模型批改、人工复核与结果导出能力，**不依赖其他业务服务或中间件**（无 Nacos / Dubbo / Redis / PowerJob / MinIO / MySQL）。唯一外部依赖是大模型 HTTP API（支持 DashScope 原生协议与 OpenAI 兼容协议）。

## 一、功能范围

| # | 功能 | 说明 |
|---|------|------|
| 1 | 上传试卷原卷（可选） | 支持图片（多张）、PDF、zip；上传后后台异步执行两步试卷分析（题目树 → 标准答案与批改建议）；失败不阻塞后续批改 |
| 2 | 设置每份页数 | 任务创建时可设置每份作业页数 N，任务开始前可修改 |
| 3 | 上传答卷并分组 | 支持多张图片、zip 包（按文件名自然顺序排序）、PDF（逐页拆图）；统一拆为有序页后，每 N 页分为一份作业：作业1、作业2…（末尾不足 N 页也作为一份） |
| 4 | 批改与留痕 | 逐题批改（题目/学生答案/标准答案/对错/得分/错因）；按页调用视觉模型定位每题 `q_bbox`（题目区域）、`a_bbox`（作答区域）；渲染整卷标注图（对错标记、得分、错因分析） |
| 5 | 打包导出 ZIP | 按「作业N」分目录，导出原图、标注图、批改明细 JSON + Excel（xlsx）；提供下载 |
| 附加 | 人工复核 | 页面上查看逐题结果，修改学生答案/判定/得分/错因后重新汇总并重绘标注图 |
| 附加 | 进度与任务列表 | 任务列表、任务详情、作业组状态、单组失败重试、服务重启后未完成状态可继续操作 |

## 二、交付形态

- 独立 Maven 工程：Java 17 + Spring Boot 3.4.5，独立 `pom.xml` 与启动类 `com.grader.GraderApplication`。
- 内嵌 H2 文件数据库（`{data-dir}/db`）+ 本地磁盘存储所有文件，无中间件。
- 内置轻量 Web 页面（原生 HTML/JS，无需前端构建）+ REST API。
- 无需登录认证（面向内网/单机使用）。
- 模型配置：`application.yml` 提供默认值；页面「模型配置」可视化修改并持久化到本地 H2，即时生效，apiKey 不回显明文、不写入日志。
- 交付物：`mvn package` 产出 `target/ai-homework-grader.jar` + `Dockerfile`。

## 三、快速开始

### 1. 本地运行

```bash
cd ai-homework-grader
mvn package
java -jar target/ai-homework-grader.jar
```

启动后访问：<http://localhost:8080/>

默认数据目录为当前目录下的 `./data`（可通过环境变量 `GRADER_DATA_DIR` 或 `--grader.data-dir=/data` 指定）。

### 2. 配置模型（必须）

启动后进入「模型配置」页面填写 API Key 并保存，或通过配置文件/环境变量：

```yaml
grader:
  model:
    protocol: DASHSCOPE            # 或 OPENAI
    base-url: https://dashscope.aliyuncs.com/api/v1
    api-key: sk-xxxx
    model: qwen3-vl-plus
    location-model: ""             # 留空表示与批改模型相同
```

常用 Base URL：

- DashScope 原生协议：`https://dashscope.aliyuncs.com/api/v1`（实际请求 `{baseUrl}/multimodal-generation/generation`）
- OpenAI 兼容协议：`https://dashscope.aliyuncs.com/compatible-mode/v1`（实际请求 `{baseUrl}/chat/completions`）

支持环境变量配置，例如 `GRADER_MODEL_PROTOCOL=OPENAI`、`GRADER_MODEL_BASE_URL=...`、`GRADER_MODEL_API_KEY=...`、`GRADER_MODEL_MODEL=qwen3-vl-plus`。

### 3. Docker 部署

```bash
mvn package
docker build -t ai-homework-grader:1.0.0 .
docker run -d --name ai-homework-grader \
  -p 8080:8080 \
  -v /opt/grader-data:/data \
  -e GRADER_DATA_DIR=/data \
  -e GRADER_MODEL_PROTOCOL=DASHSCOPE \
  -e GRADER_MODEL_BASE_URL=https://dashscope.aliyuncs.com/api/v1 \
  -e GRADER_MODEL_API_KEY=sk-xxxx \
  ai-homework-grader:1.0.0
```

## 四、页面使用流程

1. **任务列表**：新建任务（填写名称、每份页数），查看任务进度，进入详情或删除。
2. **任务详情**：
   1. 上传试卷原卷（可选）→ 自动触发异步分析，页面展示分析状态、题目清单（题干/标准答案/批改建议）；
   2. 上传答卷（多图 / zip / PDF）→ 展示拆页数量及页缩略图；
   3. 点击「开始批改」→ 按每份页数分组并逐份批改，页面实时展示进度；
   4. 作业列表查看每份作业状态、得分、题目统计，进入详情；失败作业可单独重新批改；
   5. 点击「导出 ZIP」→ 生成后可下载。
3. **作业详情**：原图与标注图逐页对比；逐题结果卡片可修改标准答案/学生答案/判定/得分/作答分析/错因分析，保存后自动重新汇总并重绘标注图。
4. **模型配置**：切换 DashScope 原生 / OpenAI 兼容协议，配置 baseUrl、apiKey、批改模型、定位模型、温度、maxTokens、思考模式。

## 五、REST API

统一返回：`{"code":0,"message":"ok","data":...}`（`code != 0` 表示失败，`message` 为原因）。

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/tasks` | 创建任务 `{name, perPaperPages}` |
| GET | `/api/tasks?keyword=` | 任务列表 |
| GET | `/api/tasks/{id}` | 任务详情（含状态、作业组列表、导出信息） |
| PUT | `/api/tasks/{id}` | 修改名称 / 每份页数 |
| DELETE | `/api/tasks/{id}` | 删除任务及其文件 |
| POST | `/api/tasks/{id}/paper` | 上传原卷（multipart 字段 `files`，可多个），自动触发异步分析 |
| GET | `/api/tasks/{id}/paper` | 原卷分析状态、摘要与题目清单、原卷页列表 |
| POST | `/api/tasks/{id}/paper/retry` | 重新触发原卷分析 |
| POST | `/api/tasks/{id}/answers` | 上传答卷（multipart 字段 `files`，可多个；可选 `append=true` 追加） |
| GET | `/api/tasks/{id}/pages` | 答卷页列表（含预览图地址） |
| POST | `/api/tasks/{id}/start` | 按每份页数分组并开始异步批改 |
| GET | `/api/tasks/{id}/groups` | 作业组列表与进度 |
| POST | `/api/tasks/{id}/export` | 生成导出 zip |
| GET | `/api/tasks/{id}/export/download` | 下载最近一次导出 zip |
| GET | `/api/groups/{id}` | 作业详情（页原图/标注图地址、逐题结果） |
| POST | `/api/groups/{id}/review` | 人工复核修改 |
| POST | `/api/groups/{id}/retry` | 重新批改该份作业 |
| GET | `/api/settings/model` | 查询模型配置（apiKey 仅返回掩码） |
| POST | `/api/settings/model` | 保存模型配置（apiKey 留空表示不修改） |
| GET | `/api/files?path=` | 读取任务图片/标注图（仅允许 `tasks/` 下文件） |

人工复核请求示例：

```json
{
  "questions": [
    {"id": 12, "verdict": "正确", "answerScore": 10, "studentAnswer": "4", "errorAnalysis": ""}
  ]
}
```

## 六、数据目录结构

```
{grader.data-dir}/
├── db/                               # H2 文件数据库
└── tasks/{taskId}/
    ├── paper/raw/                    # 原始上传的原卷文件
    ├── paper-pages/page-0001.png     # 原卷拆页图
    ├── answers/raw/                  # 原始上传的答卷文件（zip/pdf/图片）
    ├── answer-pages/page-0001.jpg    # 答卷拆页图（统一有序页）
    ├── groups/group-{seq}/
    │   └── annotated-0001.jpg        # 整卷标注图（留痕）
    └── exports/{任务名}-{时间}.zip    # 导出 zip
```

导出 zip 结构：

```
作业1/
├── 原图/第1页.jpg ...
├── 标注图/第1页_标注.jpg ...
├── 批改明细.json
└── 批改明细.xlsx
作业2/...
```

## 七、默认约定与限制

- 每份页数范围 1～50；末尾不足 N 页仍作为一份独立作业。
- 原卷分析最多 20 页；单个 PDF/zip 拆页上限 100 页（`grader.upload.max-pdf-pages`）；单任务答卷总页数上限 1000。
- 单文件上传上限 100MB，单次请求 500MB（`spring.servlet.multipart`）。
- 单组批改默认最多尝试 2 次（`grader.grading.max-attempts`），并发批改组数默认 2（`grader.grading.concurrency`）。
- 模型调用解析失败时追加格式要求自动重试一次；坐标定位或标注图生成失败不阻塞批改结果落库。
- 作业组命名固定为 `作业1`、`作业2`…（不识别学号/姓名，按上传顺序编号）。
- 上传新的原卷或答卷会清空已有作业组、批改结果与导出包，需要重新点击「开始批改」。
- 原卷分析进行中若立即开始批改，则按无原卷模式（单轮合并分析）批改；建议等待原卷分析完成后再开始。

## 八、实现说明

本服务将「AI 批改 / 试卷结构化分析」能力重构为独立工程，主要独立化改造如下：

- 试卷两步结构化分析提示词与解析口径（题目树、标准答案与批改建议、单轮合并分析）。
- 题目树处理与归一化、两步解析与答案回填逻辑。
- PDF 逐页渲染（PDFBox 200 DPI）、图片方向判定与整批规律纠偏。
- 批改提示词与结果字段约定（判定、得分、错因分析）。
- 坐标定位提示词约定（归一化 0~1000、未作答输出 `[0,0,0,0]`）。

独立化替换：

| 原依赖 | 独立服务实现 |
|--------|--------------|
| MySQL + MyBatis-Plus | 内嵌 H2 + Spring Data JPA |
| 对象存储 / 远程上传 | 本地磁盘目录（`FileStorageService`） |
| Redis（缓存、token 计费） | 无缓存；直接读库 |
| 分布式定时调度 | 内置线程池 + 数据库状态驱动 |
| 配置中心 / 提示词表 | 提示词内置常量 + 模型配置页面/yml |
| 厂商 SDK | JDK HttpClient，同时支持 DashScope 原生与 OpenAI 兼容协议 |
| 班级/学生/学号体系 | 移除，作业按顺序编号（作业1、作业2…） |

## 九、测试样例与批改效果

仓库内置两份端到端测试样例，覆盖「答题卡模式」与「同卷模式」两种典型场景，包含输入图片与最新批改结果产物（逐题明细 JSON、标注图）。

| 样例 | 作答类型 | 每份页数 | 原卷 / 答卷页数 | 题目数 | 得分 / 满分 | 模型调用 | 示例目录 |
|---|---|---|---:|---:|---:|---:|---|
| 英语-18 | 答题卡模式（2） | 2 | 15 / 2 | 67 | 117 / 150 | 12 次 | [`samples/english-18/`](samples/english-18/) |
| 数学 | 同卷模式（1） | 4 | 0 / 4 | 27 | 150 / 150 | 5 次 | [`samples/math/`](samples/math/) |

> 批改结果依赖模型配置与模型输出，以下为 `2026-12-27` 本地运行的参考效果，不是固定期望值。样例图片已去除 EXIF；数学首页左上角个人信息已模糊遮挡。

### 英语-18（答题卡模式）

- 批改时间：`2026-12-27 21:45:17`
- 题目统计：67 题，正确 47 / 部分正确 0 / 错误 20 / 未作答 0
- 目录内容：`paper/`（15 页原卷）、`answers/`（2 页答题卡）、`results/grading.json`（逐题明细）、`results/annotated/`（2 页标注图）

| 原卷首页 | 答卷首页 | 批改标注图（第 1 页） |
|:---:|:---:|:---:|
| <img src="samples/english-18/paper/page-01.jpg" width="250"> | <img src="samples/english-18/answers/page-01.jpg" width="250"> | <img src="samples/english-18/results/annotated/page-01.jpg" width="250"> |

- [查看批改明细 JSON](samples/english-18/results/grading.json)
- [查看全部标注图](samples/english-18/results/annotated/)
- [查看样例说明](samples/english-18/README.md)

### 数学（同卷模式）

- 批改时间：`2026-12-27 16:33:49`
- 题目统计：27 题，正确 27 / 部分正确 0 / 错误 0 / 未作答 0
- 目录内容：`answers/`（4 页答卷）、`results/grading.json`（逐题明细）、`results/annotated/`（4 页标注图）

| 答卷首页 | 批改标注图（第 1 页） | 批改标注图（第 4 页） |
|:---:|:---:|:---:|
| <img src="samples/math/answers/page-01.jpg" width="250"> | <img src="samples/math/results/annotated/page-01.jpg" width="250"> | <img src="samples/math/results/annotated/page-04.jpg" width="250"> |

- [查看批改明细 JSON](samples/math/results/grading.json)
- [查看全部标注图](samples/math/results/annotated/)
- [查看样例说明](samples/math/README.md)

### 样例复用方式

1. 按对应样例 README 创建任务（设置任务名称、每份页数、作答类型）。
2. 上传 `paper/`（如有）与 `answers/` 中的图片并开始批改。
3. 将新批改结果与 `results/grading.json`、`results/annotated/` 中的参考结果对照。

## 十、测试与验证

```bash
mvn test
```

覆盖：

- `GradingResultParserTest`（5 个用例）：逐题数组/单轮树形解析、判定归一化、得分计算、代码块与转义修复。
- `FullFlowIntegrationTest`（4 个用例，Mock 大模型调用）：
  - 全链路：创建任务 → 上传原卷 → 异步两步分析 → 上传答卷 → 分组批改 → 坐标定位 → 标注图 → 人工复核（重算统计 + 标注图重绘）→ 导出 zip → 下载并校验 zip 结构与明细内容；
  - 无原卷单轮合并分析批改；
  - zip 包文件名自然排序拆页 + 追加 PDF 拆页；
  - 模型配置读取/保存/掩码与留空保持原 key。

验证结果：`mvn test` 9 个用例全部通过；`mvn compile` 通过。
