# 阅读画像报告

把微信读书的书架、阅读时长、时段分布和划线，整理成一份七章深度阅读报告：你偏爱什么、什么时候读、哪些书一直没打开，以及接下来该读哪几本。

![报告封面](docs/screenshots/report-cover.png)

## 演示视频

[▶ 观看 2 分钟演示视频](docs/demo.mp4)

从绑定 Key、生成七章报告，到逐章浏览与分享卡片的完整流程。

## 功能

- **偏好画像**：从视角、主题、基调、长度、母题、作者六个维度归纳阅读口味，并给出一句可解释的母题结论。
- **偏好时间线**：按加入批次、读完时间、换版黏性、重复作者四条证据链，还原口味怎么变。
- **阅读时间点**：用纯 CSS 柱状图呈现一天中的阅读分布与峰值窗口，不推断作息习惯。
- **书架的两层**：长期停留（理想自我）与近期加入（当下入口），推荐优先从后者里选。
- **精细推荐**：书架内按六因子打分，站外检索补充候选，每条理由都能回指具体数据。
- **七章长文**：模型按大纲逐章生成，每段必须携带 `factRef`；后端逐段回查，字段不存在或数值对不上就丢弃该段。
- **分享卡片**：服务端渲染的竖版卡片，浏览器截图即可分享；短链为随机码，默认 30 天过期，支持随时停止分享。

## 截图

| 书架总览 | 阅读偏好画像 | 偏好时间线 | 阅读时间点 |
| --- | --- | --- | --- |
| ![总览](docs/screenshots/report-overview.png) | ![偏好](docs/screenshots/report-preference.png) | ![时间线](docs/screenshots/report-timeline.png) | ![时间点](docs/screenshots/report-clock.png) |

| 书架的两层 | 精细推荐 | 结语 | 移动端 |
| --- | --- | --- | --- |
| ![书架](docs/screenshots/report-shelf.png) | ![推荐](docs/screenshots/report-recommend.png) | ![结语](docs/screenshots/report-closing.png) | ![移动端](docs/screenshots/report-mobile.png) |

分享卡片只暴露昵称、统计、母题与三本推荐，不包含笔记和完整正文：

![分享卡片](docs/screenshots/share-card.png)

<details>
<summary>展开完整长页截图</summary>

![完整报告](docs/screenshots/report-desktop.png)

</details>

## 架构

```
微信读书 API
   │
   ├─ 行为同步 ──► shelf_item / read_stat / prefer_time
   └─ 内容同步 ──► book_meta（简介、章节结构）
                        │
                        ▼
             DeepSeek 特征抽取 ──► book_feature（视角/主题/基调/长度/母题）
                        │
                        ▼
   偏好向量 + 母题挖掘 + 时间线 + 书架分层 + 六因子推荐 + 站外检索
                        │
          ┌─────────────┴─────────────┐
          ▼                           ▼
  report(type=full)          report(type=longform)
  结构化 JSON，供页面渲染      report_outline / report_chapter / ai_call_log
          │                           │
          └─────────────┬─────────────┘
                        ▼
        Thymeleaf 页面：首页 / 绑定 / 报告 / 分享卡片
                        │
                        ▼
                 /s/{code} 短链 302
```

## 技术栈

- Java 21 + Spring Boot 3.3
- MyBatis-Plus 3.5 + MySQL 8
- Thymeleaf 服务端渲染，无前端框架
- DeepSeek Chat 生成七章长文
- 微信读书 Agent API 提供书架、统计、时段与书籍内容

## 目录结构

```
reading-report/
├─ server/                 Spring Boot 服务
│  └─ src/main/
│     ├─ java/com/readingreport/
│     │  ├─ client/        微信读书 / DeepSeek 客户端
│     │  ├─ controller/    页面与 API
│     │  ├─ service/       同步、偏好、推荐、长文、分享
│     │  ├─ entity/        实体
│     │  └─ mapper/        MyBatis-Plus Mapper
│     └─ resources/
│        ├─ templates/     index / bind / report / share / share-card
│        ├─ static/        site.css
│        └─ application.yml
├─ sql/schema.sql          建库建表脚本
├─ scripts/                数据导出与特征抽取脚本
├─ deploy/                 部署物料（Nginx / systemd / env / 启停脚本）
└─ docs/                   页面截图与演示视频
```

## 本地运行

### 1. 环境要求

- JDK 21
- MySQL 8
- Maven 3.9+
- 微信读书 API Key、DeepSeek API Key

### 2. 建库

```bash
mysql -uroot -p < sql/schema.sql
```

默认库名 `reading_report`，连接信息可在 `server/src/main/resources/application.yml` 里用环境变量覆盖：`DB_URL`、`DB_USERNAME`、`DB_PASSWORD`。

### 3. 配置 Key

只走环境变量，不要写进配置文件：

```powershell
$env:WEREAD_API_KEY="wrk-..."
$env:DEEPSEEK_API_KEY="sk-..."
```

可选：`AUTH_JWT_SECRET`、`AUTH_AES_KEY`。不配置时启动会随机生成，重启后旧 token 与旧密文失效。

### 4. 启动

```bash
mvn -f server/pom.xml spring-boot:run
```

打开 <http://localhost:8080>，输入 API Key 后即可生成报告。

### 5. 首次数据准备

首次使用需要先同步一次数据并抽取书籍特征：

```bash
curl -X POST http://localhost:8080/debug/sync
curl -X POST http://localhost:8080/debug/sync-content
```

书籍特征由 `scripts/feature_extract_all.py` 调用模型写入 `book_feature`。开发期调试接口在 `DEBUG_ENABLED=false` 时整体关闭。

## 主要接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/auth/login` | 用微信读书 Key 换 JWT |
| GET | `/api/auth/me` | 当前用户 |
| POST | `/api/report/generate` | 结构化报告（六维、时间线、分层、推荐） |
| GET | `/api/report/{id}` | 按 ID 取结构化报告 |
| POST | `/api/report/longform/generate` | 七章长文，支持 `?force=true` 强制重生成 |
| GET | `/api/report/longform/{id}` | 取长文正文与章节状态 |
| PUT | `/api/report/longform/{id}/outline` | 人工修改大纲 |
| POST | `/api/share/link` | 生成或复用分享短链 |
| DELETE | `/api/share/link/{code}` | 停止分享（仅本人） |
| GET | `/s/{code}` | 短链 302 到分享卡片 |
| GET | `/share/{code}` | 公开只读分享卡片 |
| GET | `/health`、`/health/db` | 健康检查 |

## 报告生成链路

1. **事实包**：把书架、统计、时段、时间线、分层汇成 A–E 五段事实文本。
2. **大纲**：模型输出七章标题、要点与承接关系，解析失败回落默认大纲，落 `report_outline`。
3. **逐章生成**：每章 500–800 字，带上大纲与上一章结论，生成后立即写 `report_chapter`。
4. **事实回查**：每段必须带 `factRef`，后端核对字段存在性与数值一致性，不通过整段丢弃。
5. **降级**：单章 20 秒超时回落规则模板；七章全失败则整篇标记 `degraded`，输出纯统计短版。
6. **缓存**：按 `userId + reportType + dataHash` 缓存 24 小时，内存 + `report` 表两层兜底。
7. **调用日志**：每次大纲/单章调用的 token、耗时、成功与否写入 `ai_call_log`。

## 隐私与安全

- API Key 只在环境变量中配置，服务端以 AES-GCM 加密存储，不落明文日志。
- 所有报告读写都校验 `userId` 归属，越权返回 403。
- 分享卡片只暴露昵称、统计、母题句和三本推荐，不包含笔记与完整正文。
- 分享短码为 8 位安全随机串，默认 30 天过期，可随时撤销，不能靠枚举翻到别人的报告。
- 调试接口默认关闭；即使误开 `DEBUG_ENABLED=true`，只要 `APP_ENV` 不是 `local`，服务会直接拒绝启动。
- 部署检查清单见 [deploy/README.md](deploy/README.md)。

## 已知限制

- 本机未装 Redis，报告缓存与限流先用「内存 + 数据库」兜底；分享短码已改为随机串，不依赖 Redis 发号。
- 站外检索结果来自微信读书书城，打开前仍需二次确认库存。
- 书籍特征依赖模型抽取，模型对短篇集与长篇的边界偶尔会判错，已用 `length_type` 作为权威字段回填。

## 部署

已上线：2 核 2G ECS（Ubuntu 22.04），Nginx 反向代理 + systemd 常驻。

部署步骤与检查清单见 [deploy/README.md](deploy/README.md)。
