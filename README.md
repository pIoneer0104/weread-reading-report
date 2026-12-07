# 阅读画像报告

基于微信读书数据生成七章阅读报告的服务。同步书架、阅读时长、时段分布和划线数据，按章节生成带数据引用的长文报告。

## 功能

- 七章长文：阅读偏好、偏好时间线、阅读时段、书架分层、书籍推荐、结语，每章 500–800 字。
- 数据引用校验：每段携带 `factRef`，服务端校验字段存在性与数值一致性，不通过则丢弃该段并重新生成。
- 报告页面：Thymeleaf 服务端渲染，支持桌面端与移动端。
- 分享卡片：仅包含昵称、统计数据、母题结论和三本推荐，不包含笔记与正文；短链默认 30 天过期，可撤销。

## 技术栈

- Java 21 + Spring Boot 3.3
- MyBatis-Plus 3.5 + MySQL 8
- Thymeleaf 服务端渲染
- DeepSeek Chat API
- 微信读书 Agent API

## 架构

```
微信读书 API
   ├─ 行为同步 → shelf_item / read_stat / prefer_time
   └─ 内容同步 → book_meta
                        │
                        ▼
              DeepSeek 特征抽取 → book_feature
                        │
                        ▼
        事实包（时间特征 + 内容摘要 + 时间线 + 分层）
                        │
                        ▼
              大纲 → 逐章生成 → factRef 回查 → 兜底
                        │
                        ▼
   report / report_outline / report_chapter / ai_call_log
                        │
                        ▼
        Thymeleaf 页面：首页 / 绑定 / 报告 / 分享卡
```

## 报告生成流程

1. **数据同步**：书架、阅读时长、时段和书籍内容按来源拆分为 12 张表；三个接口全量拉取后，以 `(user_id, book_id)` 唯一键 upsert，避免重复数据。
2. **事实包**：汇总书龄、完读间隔、阅读速度、时段集中度等时间特征，以及视角、主题、母题、基调等内容摘要，作为提示词输入。
3. **大纲**：模型生成七章标题、要点与承接关系；解析失败时回落默认大纲，结果写入 `report_outline`。
4. **逐章生成**：每章 500–800 字，携带大纲与上一章结论，生成后立即写入 `report_chapter`。
5. **引用校验**：每段必须携带 `factRef`；服务端提取正文数值并与数据库值比对，字段不存在或数值不一致时丢弃该段并重新生成。数字匹配带前后边界，避免 19 匹配到 190。
6. **降级**：单章最多重试 6 次；仍不通过时走段落级复核或规则模板兜底。整篇失败时标记 `degraded`，输出纯统计短版。
7. **缓存与并发**：同一 `dataHash` 24 小时内复用结果；相同数据的并发请求通过 `putIfAbsent` 合并为一次模型调用，后到请求 `join` 同一个 `CompletableFuture`，在途任务数由 `AtomicInteger` 限制为 2。

## 验证

本地批量生成 41 份报告，共 287 章，通过 245 章，章节通过率 85.4%；未通过章节经段落复核或模板兜底后，41 份报告均完整生成。单份报告约 10 万 token，按 7 章分次调用，单章约 1.4 万。

## 本地运行

环境要求：JDK 21、MySQL 8、Maven 3.9+，以及微信读书和 DeepSeek 的 API Key。

```bash
mysql -uroot -p < sql/schema.sql
```

API Key 通过环境变量配置：

```powershell
$env:WEREAD_API_KEY="wrk-..."
$env:DEEPSEEK_API_KEY="sk-..."
```

启动服务：

```bash
mvn -f server/pom.xml spring-boot:run
```

访问 <http://localhost:8080>，绑定 Key 后先生成结构化报告，再生成七章长文。首次使用需执行一次数据同步与书籍特征抽取，命令见 `scripts/` 与 `deploy/README.md`。

## 主要接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/auth/login` | 用微信读书 Key 换取 JWT |
| POST | `/api/report/generate` | 生成结构化报告（偏好、时间线、分层、推荐） |
| POST | `/api/report/longform/generate` | 生成七章长文，支持 `?force=true` 强制重生成 |
| GET | `/api/report/longform/{id}` | 获取长文正文与章节状态 |
| PUT | `/api/report/longform/{id}/outline` | 修改大纲 |
| POST | `/api/share/link` | 生成或复用分享短链 |
| GET | `/s/{code}` | 短链 302 跳转到分享卡片 |
| GET | `/health`、`/health/db` | 健康检查 |

## 部署

2 核 2G ECS（Ubuntu 22.04），Nginx 反向代理 + systemd。Nginx 与 systemd 超时均设置为 300s，以满足七章分次调用的生成时长；JVM 堆设置为 256–512MB。部署清单见 `deploy/README.md`。

## 安全

- API Key 仅通过环境变量配置，服务端使用 AES-GCM 加密存储，不写入明文日志。
- 报告读写校验 `userId` 归属，越权返回 403。
- 分享卡片不包含笔记与完整正文；短码默认 30 天过期，可随时撤销。

## 已知限制

- 数据同步涉及的书架、统计、笔记三张表未放在同一事务中，失败时可能产生部分数据，当前依赖唯一键重跑补齐。
- `CompletableFuture` 使用 commonPool，2 核环境下并行度有限；在途任务数通过 `AtomicInteger` 限制。
- 站外检索结果来自微信读书书城，使用前需确认库存。
- 书籍特征由模型抽取，短篇集与长篇的边界可能存在误判，已通过 `length_type` 回填。

## 目录结构

```
reading-report/
├─ server/          Spring Boot 服务
├─ sql/             建库建表脚本
├─ scripts/         数据导出、特征抽取、字体子集
└─ deploy/          Nginx / systemd / 环境变量
```
