# 阅读画像报告

把自己的微信读书数据拉下来，生成一份七章阅读报告。书架、阅读时长、时段分布和划线都会进到报告里，但每一段结论都要能回查到原始数据。

## 为什么做

微信读书的年度报告会告诉我读了多少本、多少小时，但不会解释这些数字意味着什么。我想知道的是：为什么有些书加入很久却没打开，为什么某段时间读得特别集中，下一本到底该读什么。

这个项目一开始是给自己用的。后来把生成流程拆成“事实包 → 大纲 → 逐章生成 → 数字回查 → 兜底”，才觉得可以拿出来讲。

## 现在能做什么

- 七章长文：偏好、时间线、阅读时段、书架分层、推荐、结语，每章 500–800 字。
- 每段带 `factRef`，后端回查字段和数值；对不上就丢弃重写，不让模型编数字。
- 报告页服务端渲染，手机和桌面都能看；分享卡只带昵称、统计、母题和三本推荐，不含笔记和正文。
- 部署在 2 核 2G 的 ECS 上，Nginx 反代 + systemd，JVM 堆 256–512MB。

## 生成链路

1. 同步书架、阅读时长、时段和书籍内容，按来源拆成 12 张表；三个接口全量拉取后，以 `(user_id, book_id)` 唯一键 upsert，重复同步不会产生重复数据。
2. 整理事实包：书龄、完读间隔、阅读速度、时段集中度这些时间特征，加上视角、主题、母题、基调的内容摘要，一起拼进提示词。
3. 先出七章大纲，再逐章生成；每章带上上一章的结论，生成后立即落库。
4. 每段必须带 `factRef`。后端用正则把正文里的数字抽出来，和库里的值比对；字段不存在或数值对不上，整段丢弃重生成。数字匹配带前后边界，19 不会匹配到 190。
5. 单章最多重试 6 次；还不过就走段落级复核或规则模板兜底。整篇都失败时标记 `degraded`，输出纯统计短版。
6. 同一 `dataHash` 24 小时内复用结果；相同数据的并发请求用 `putIfAbsent` 合并成一次模型调用，后到的请求 `join` 同一个 `CompletableFuture`，在途任务数用 `AtomicInteger` 限制在 2。

## 验证

本地批量跑了 41 份报告：41 × 7 = 287 章，最终通过 245 章，通过率 85.4%。没过的 42 章里，大部分走段落复核，2 份报告用到模板兜底；41 份都产出了完整报告。单份约 10 万 token，7 章分次调用，单章约 1.4 万。

批量脚本目前是本地跑的，还没整理成一条命令放进仓库；结果在 `report_chapter` 表里。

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

## 技术栈

Java 21 + Spring Boot 3.3，MyBatis-Plus 3.5 + MySQL 8，Thymeleaf 服务端渲染，DeepSeek Chat 生成正文，微信读书 Agent API 提供书架、统计、时段和书籍内容。

## 本地运行

需要 JDK 21、MySQL 8、Maven 3.9+，以及微信读书和 DeepSeek 的 API Key。

```bash
mysql -uroot -p < sql/schema.sql
```

Key 只走环境变量：

```powershell
$env:WEREAD_API_KEY="wrk-..."
$env:DEEPSEEK_API_KEY="sk-..."
```

启动：

```bash
mvn -f server/pom.xml spring-boot:run
```

打开 <http://localhost:8080>，绑定 Key 后先生成结构化报告，再生成七章长文。首次使用需要先跑一次数据同步和书籍特征抽取，具体命令在 `scripts/` 和 `deploy/README.md` 里。

## 部署

2 核 2G ECS（Ubuntu 22.04），Nginx 反代 + systemd。Nginx 和 systemd 的超时都调到 300s，因为一份报告要分七章调用，默认 60s 不够。JVM 堆 256–512MB，给系统和 MySQL 留空间。部署清单在 `deploy/README.md`。

## 踩过的坑

- **手机微信里字体不生效**：一开始整包中文字体 18.4MB，微信里加载超时，页面一直回退到系统字体。后来按字符频率把字体拆成 15 个 `unicode-range` 子集，首屏只加载 80KB 左右，常用字集中在前三个分片。
- **数字校验误判**：早期用简单的字符串包含，19 会匹配到 190。改成带边界的正则后，先确认数字前后不是字母或数字，再回查库里的值。
- **并发合并的删除**：一开始用 `remove(key)`，可能把别人刚放进去的任务删掉；改成 `remove(key, value)`，只删自己那一份。

## 还没做好的

- 同步三张表（书架、统计、笔记）时没有包在一个事务里，中途失败会留下部分数据；目前靠唯一键重跑补齐。要彻底解决，需要用 `TransactionTemplate` 把三张表的写入包起来，或者加补偿任务。
- `CompletableFuture` 没有单独传线程池，跑在 commonPool 上；2 核机器默认并行度只有 1，所以另外用 `AtomicInteger` 限制在途任务数。线程池这块还没单独配。
- 站外检索结果来自微信读书书城，打开前还需要确认库存。
- 书籍特征依赖模型抽取，短篇集和长篇的边界偶尔会判错，已经用 `length_type` 回填。

## 开发方式

这个项目大量用 Trae 辅助编码：需求拆解、生成骨架、补测试、查报错。架构、数据口径和 `factRef` 的校验规则是我自己定的；AI 生成的代码我会逐段看，跑不通就回退重写。上面这些坑，基本都是改 AI 代码时踩出来的。

## 目录

```
reading-report/
├─ server/          Spring Boot 服务
├─ sql/             建库建表
├─ scripts/         数据导出、特征抽取、字体子集
└─ deploy/          Nginx / systemd / 环境变量
```

## 主要接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/auth/login` | 用微信读书 Key 换 JWT |
| POST | `/api/report/generate` | 结构化报告（偏好、时间线、分层、推荐） |
| POST | `/api/report/longform/generate` | 七章长文，支持 `?force=true` 强制重生成 |
| GET | `/api/report/longform/{id}` | 取长文正文与章节状态 |
| PUT | `/api/report/longform/{id}/outline` | 人工修改大纲 |
| POST | `/api/share/link` | 生成或复用分享短链 |
| GET | `/s/{code}` | 短链 302 到分享卡片 |
| GET | `/health`、`/health/db` | 健康检查 |

## 安全

API Key 只走环境变量，服务端以 AES-GCM 加密存储，不落明文日志。报告读写都校验 `userId` 归属，越权返回 403。分享卡不含笔记和完整正文，短码默认 30 天过期，可随时撤销。
