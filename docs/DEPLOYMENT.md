# 易宸 MES 部署指南

> 面向开发者与试用户的本地/单机部署说明。生产部署请另行加固（见文末）。
> 版本：v0.6 · 更新：2026-12-16（M13-C 加了一键部署）

---

## 0. 一键部署（推荐：Docker）

```bash
cp .env.example .env    # 改掉 POSTGRES_PASSWORD / YICHEN_MES_JWT_SECRET / YICHEN_MES_ADMIN_PASSWORD
./deploy.sh up          # 构建镜像 + 起 PG18/Redis/后端/Nginx 前端 + 等健康
```

- 前端（浏览器 / PDA）：http://127.0.0.1:8081 ，后端 API：http://127.0.0.1:18081
- 其它子命令：`down`（停容器留数据）、`ps`、`logs [svc]`、`reset-db`（二次确认后重建库）、`build`
- 生产栈用 compose 项目名 `yichen-mes-prod`、数据卷 `yichen-mes-pgdata-prod`，**不动开发容器 `yichen-mes-postgres`**
- 要连 ERP：`.env` 里 `YICHEN_MES_ERP_ENABLED=true` 并填 app_key/app_secret（默认连宿主 `host.docker.internal:18080`）
- 设计与踩坑：`docs/deploy-design.md`

## 0.1 手工跑起来（开发调试）

```bash
# 1) 基础设施（PostgreSQL 15433 / Redis 16380）
docker compose up -d

# 2) 后端（带 demo 数据，首次启动自动播种一个机加工车间）
mvn clean package -DskipTests
YICHEN_MES_ADMIN_PASSWORD='Your@Pass123' \
  java -jar yichen-mes-admin/target/yichen-mes-admin-0.1.0-SNAPSHOT.jar \
  --yichen.mes.demo.enabled=true

# 3) 前端
cd yichen-mes-ui && npm install && npm run dev
```

打开 `http://localhost:5174`，用 `admin` / 你设置的密码登录，即可看到带 demo 数据的三大闭环。

## 0.2 ERP 集成配置清单（M110）

连 ERP 的连接信息之外，**四个仓库/价格项必须配齐对应动作才能落地**；缺哪一项，对应动作会明确报错并点名配置名（不是静默跳过）。

| 配置项（`yichen.mes.erp.*`） | 环境变量 | 必填场景 | 缺省时的表现 |
|---|---|---|---|
| `enabled` | `YICHEN_MES_ERP_ENABLED` | 连 ERP 时为 `true` | `false`：事件只落库不投递（`dispatched` 报 0/-1） |
| `base-url` | `YICHEN_MES_ERP_BASE_URL` | 连 ERP | 默认 `http://127.0.0.1:18080`（容器内用 `host.docker.internal:18080`） |
| `app-key` / `app-secret` | `YICHEN_MES_ERP_APP_KEY` / `..._APP_SECRET` | 连 ERP | 空 → 调用被 ERP 拒（401） |
| `default-warehouse-id` | `YICHEN_MES_ERP_IN_WAREHOUSE_ID` | 工单完工入库 | 报「未配置 `yichen.mes.erp.default-warehouse-id`，无法入库」 |
| `default-issue-warehouse-id` | `YICHEN_MES_ERP_ISSUE_WAREHOUSE_ID` | 领料出库 | 报「未配置 `...default-issue-warehouse-id`，无法出库」 |
| `default-spare-warehouse-id` | `YICHEN_MES_ERP_SPARE_WAREHOUSE_ID` | 备件出库 | 报对应缺配置提示 |
| `default-inbound-price` | `YICHEN_MES_ERP_INBOUND_PRICE` | ERP 未回传入库单价时兜底 | 空 → 无单价时入库金额为 0（成本缺口会进台账） |
| `issue-batch-fallback` | `YICHEN_MES_ERP_ISSUE_BATCH_FALLBACK` | 领料批次与 ERP 对不上时（M111） | 默认 `true`：ERP 说该批可用 0 就改按 FIFO 跨批出库并回写实际批次。设 `false` = 回到「批次对不上就卡在死信」的老行为，只在强制按批次出库的账套里关 |
| `dispatch-interval-ms` / `batch-size` | `YICHEN_MES_ERP_DISPATCH_INTERVAL_MS` / `..._BATCH_SIZE` | 一般不用改 | 5000ms / 50 条 |
| `max-retry` / `retry-backoff-ms` / `timeout-ms` | `YICHEN_MES_ERP_MAX_RETRY` / `..._RETRY_BACKOFF_MS` / `..._TIMEOUT_MS` | 一般不用改 | 5 次 / 5000ms / 5000ms |

- 旧变量名 `YICHEN_MES_ERP_DEFAULT_WAREHOUSE_ID`、`..._DEFAULT_ISSUE_WAREHOUSE_ID`、`..._DEFAULT_SPARE_WAREHOUSE_ID` 仍可用（嵌套默认值兼容），新部署请用上表的名字。
- 死信排查入口：前端「系统 → 事件投递」（`/system/outbox`）。四卡看四态数量、按主题汇总看「哪个主题、挂了多久」，点「一键重推死信」会重置→立即投递一轮→把仍失败的单号与原因回显在结果条上。
- 一次最多重推 50 条（超过会标 `truncated`，再点一次即可继续）。**没有消费者的主题不会被重置**（重置了也永远推不走），只计入「跳过 N 条」。
- 领料死信如果原因是「该批可用 0（其它批次尚有可用量…请指定批次出库）」，说明 MES 记的批次在 ERP 里没有库存桶（M111）：`issue-batch-fallback` 打开时会自动改按 FIFO 跨批出库，成功后把 ERP 实际批次写回领料行（重推一次即可看到换一批）。仍失败则说明**全仓可用量也不够**，需要补料或作废重开。

---

## 1. 环境要求

| 组件 | 版本 | 说明 |
|------|------|------|
| JDK | 17+ | 本机 Java 25 亦可编译（父 POM 已加 `-parameters` 与 Lombok 兼容处理） |
| Maven | 3.9+ | 项目自带 wrapper 亦可 |
| Node.js | 18+ | 前端 Vite 构建 |
| Docker | 20+ | 仅用于起 PostgreSQL / Redis；无 Docker 可自行装本地实例 |

端口占用（本机多项目共存，易宸 ERP 用 18080/5173/15432/16379，本项目的端口全部错开）：

| 服务 | 端口 |
|------|------|
| PostgreSQL | 15433 |
| Redis | 16380 |
| 后端 API | 18081 |
| 前端 | 5174 |

---

## 2. 数据库与缓存

`docker-compose.yml` 已定义了带健康检查的 PostgreSQL 16 与 Redis 7：

```bash
docker compose up -d          # 启动
docker compose ps            # 查看健康状态
docker compose down          # 停止（保留数据卷）
docker compose down -v       # 停止并清空数据（危险，仅用于重置）
```

连接信息：库 `yichen_mes`、用户 `yichen`、密码 `yichen`。表结构由后端 Flyway 在启动时自动迁移（V1~V8），**不要手工建表或改表**。

---

## 3. 后端

### 3.1 构建与启动

```bash
mvn clean package -DskipTests
java -jar yichen-mes-admin/target/yichen-mes-admin-0.1.0-SNAPSHOT.jar
```

验证：

```bash
curl http://localhost:18081/api/v1/health
# {"code":0,"data":{"status":"UP","service":"yichen-mes",...},...}
```

接口文档（knife4j）：`http://localhost:18081/doc.html`

### 3.2 关键环境变量

配置均可用环境变量或 `--参数` 覆盖，详见 `application.yml`：

| 变量 / 参数 | 默认值 | 说明 |
|-------------|--------|------|
| `YICHEN_MES_ADMIN_PASSWORD` | 空（随机生成并打印） | 初始管理员密码，**生产必设** |
| `YICHEN_MES_ADMIN_USERNAME` | `admin` | 初始管理员账号 |
| `YICHEN_MES_JWT_SECRET` | 内置测试串 | JWT 签名密钥，生产务必替换为 32 位以上随机串 |
| `YICHEN_MES_DEMO_ENABLED` | `false` | 是否播种 demo 数据 |
| `YICHEN_MES_DEMO_TENANT_ID` | `1` | demo 数据归属租户 |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:15433/yichen_mes` | 数据库地址 |
| `SPRING_DATA_REDIS_HOST` / `PORT` | `localhost` / `16380` | Redis |

> 管理员密码不硬编码在仓库里。未设置时启动日志会打印一次随机初始密码，请登录后立即修改。

### 3.3 Demo 数据（M5）

首次演示建议开启。它是一份**高质量的机加工车间示例数据**，通过真实 Service 跑完整闭环生成（不是静态 INSERT）：

- 工厂模型：华兴精密·一号厂区 → 机加工车间 → 传动轴生产线 → 下料/精车/终检 3 工位 → 2 台设备；
- 工艺路线：精密传动轴加工工艺（下料 → 精车[必检] → 磨削）；
- 工单一（`SO-DEMO-2026-001`，已完工）：计划 100 件，来料 40Cr 圆钢投料，精车报废 2 件，最终产出 98 件成品，谱系自动闭合；
- 工单二（`SO-DEMO-2026-002`，在制）：首工序已开工，供 PDA 工位端演示报工；
- 检验计划与一张已确认 PASS 的终检单。

开启方式（二选一）：

```bash
# 环境变量
YICHEN_MES_DEMO_ENABLED=true java -jar ...jar

# 或命令行参数
java -jar ...jar --yichen.mes.demo.enabled=true
```

播种器以厂区编码 `DEMO-F01` 作幂等标记，**重复启动不会重复播种**。默认关闭，避免污染生产库。

---

## 4. 前端

```bash
cd yichen-mes-ui
npm install
npm run dev          # http://localhost:5174
```

生产构建：

```bash
npm run build        # 产物在 yichen-mes-ui/dist/
```

用 Nginx 托管 `dist/` 时，需把 `/api` 反向代理到后端 `http://localhost:18081`，并配置 SPA 回退到 `index.html`。

### PDA 工位端

访问 `http://localhost:5174/pda`（需先登录），移动端友好的单页工位端：

- **扫码追溯**：输入/扫描批次号，查看批次信息与来源/流向谱系链；
- **待办任务**：列出已派工/执行中的工序任务，可开工、报工、完工。

### 报表看板（M6）

左侧菜单「报表分析」下三个入口（需重新登录以刷新权限码）：

| 页面 | 路径 | 内容 |
|------|------|------|
| 车间看板 | `/report/board` | 今日/区间产量、良率、在制、计划达成率、检验合格率、未关 NCR；产量趋势与工单状态分布；30 秒自动刷新 + 全屏 |
| OEE 分析 | `/report/oee` | 可用性 / 性能率 / 质量率 / OEE 分解，计划工时、停机分钟、合格报废明细 |
| SPC 控制图 | `/report/spc` | 按检验项切换的单值控制图（CL/UCL/LCL/USL/LSL）、Cp/Cpk、判异与能力提示 |

对应接口（均需 JWT）：`GET /api/v1/report/overview|output-trend|oee|spc/items|spc/chart?itemName=`。

> 口径提示：产量按末道工序合格数统计；OEE 一期以报工工时与异常停机近似，接口返回的 `note` 字段标注了口径与二期替换点。

---

## 5. 测试（真实 PostgreSQL）

所有集成测试跑在真实 PostgreSQL 18 上：Testcontainers 起 `postgres:18-alpine` 容器，库结构与生产同一套 Flyway 迁移，跑完自动销毁（不再用 H2 内存库）：

```bash
mvn test     # 需要 Docker Desktop 已启动；当前 173 个测试全绿
```

清理残留测试容器（只删 testcontainers 的，不动你自己的库容器）：

```bash
docker rm -f $(docker ps -a --filter "label=org.testcontainers=true" --format "{{.ID}}")
```

---

## 6. 常见问题

**Q：启动时报数据库连接失败？**
确认 `docker compose ps` 中 postgres 为 healthy，且端口 15433 未被占用。

**Q：登录接口返回 401？**
检查是否使用了正确的管理员密码；未配置密码时请从启动日志中找到随机生成的初始密码。

**Q：改了表字段但查询报错？**
表结构变更必须新增 Flyway 迁移脚本（如 `V9__xxx.sql`），不要改历史脚本。

**Q：demo 数据没出现？**
确认启动参数带了 `--yichen.mes.demo.enabled=true`，且 demo 租户下尚无 `DEMO-F01` 厂区（幂等会跳过）。

**Q：本机装了易宸 ERP，端口冲突？**
本项目端口已与 ERP 错开；若仍冲突，通过环境变量覆盖 `server.port`、`SPRING_DATASOURCE_URL` 等。

---

## 7. 生产部署提示

本项目当前为 MVP，生产上线前至少还需：替换 JWT 密钥与管理员密码、关闭 demo 开关、启用 HTTPS、限制数据库/Redis 访问来源、接入日志与监控、评估备份策略。二期规划中的多租户/多工厂验证与 ERP 双向接口见 `docs/开源MES系统规划.md`。
