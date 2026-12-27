# e2e — MES 前端浏览器回归

每个里程碑一个 `mesXX-*.mjs`，用 Playwright-core 驱动本机 Microsoft Edge 逐页点真实页面，
断言接口 `code === 0`、页面上没有 `.el-message--error`、浏览器没有 `pageerror` / `console.error`。
`mesXX-*.png` 是运行时的截图，被对应的设计文档（`docs/*-design.md`）引用，不要删。

## 先决条件

| 服务 | 端口 | 起法 |
|------|------|------|
| PostgreSQL 18（MES 库） | 15433 | `docker compose up -d postgres` |
| 后端 | 18081 | 见 `AGENTS.md`「如何运行」；走 ERP 集成时要带 `YICHEN_MES_ERP_*` 环境变量 |
| 前端 | 5174 | `cd yichen-mes-ui && npm run dev` |

当前真机 `admin` 口令是 `admin123`。早期脚本（如 `mes32-andon.mjs`）默认值写的是旧口令
`MesAndon@2026`，跑的时候要带上 `MES_PASS=admin123 node e2e/mes32-andon.mjs`，否则登录直接报 `20002 密码错误`。

浏览器固定用系统 Edge：`/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge`（headless + `--no-sandbox`）。
**BASE 一律写 `http://localhost:5174`**：Vite dev server 只监听 localhost（IPv6），用 `127.0.0.1` 会 `ERR_CONNECTION_REFUSED`。

## 跑法

```bash
cd e2e && npm install     # 只需一次，装 playwright-core 1.66.0
cd ..                     # 必须回到仓库根再跑，部分脚本截图路径是相对的 e2e/xxx.png
node e2e/mes42-maint-autogen.mjs
```

## 脚本清单

| 里程碑 | 脚本 | 覆盖 |
|--------|------|------|
| M32 | `mes32-andon` | 安灯呼叫 |
| M33 | `mes33-collector` | 数采接入 |
| M34 | `mes34-opcua` | OPC UA 适配器 |
| M35 | `mes35-loss` | 停机原因与损失瀑布 |
| M36-A | `mes36-calendar` | 工作日历多班次与日期例外 |
| M36-B | `mes36b-equipment-calendar` | 设备日历绑定与 OEE/TEEP 班次口径 |
| M37 | `mes37-oee-trend` | OEE 目标与趋势 |
| M38 | `mes38-maint` | 设备保养计划与任务 |
| M39 | `mes39-pointcheck` | 设备点检 |
| M40 | `mes40-spare` | 备件领用 |
| M41 | `mes41-reliability` | 设备可靠性（MTBF/MTTR/维修成本） |
| M42 | `mes42-maint-autogen` | 保养任务自动生成 |
| M67 | `mes43-serial-issue` | 领料按序列号指定（原料号 → 成品号闭环，含追溯页） |
| M68 | `mes68-id-precision` | 雪花 id 精度治理（种子 id 也下发字符串、内置角色删除按钮、带 id 的各页请求） |
| M106 | `m106-erp-reconcile` | MES ↔ ERP 出入库对账看板（侧栏入口、默认只看差异、汇总与差异分布、关掉只看差异见「一致」行与 ERP 凭证号） |
| M107 | `m107-cost-gap` | 领料成本缺口台账与一键补齐（侧栏入口、三张口径卡、事件状态标签、按单号筛选、一键补齐后缺口收敛） |
| M108 | `m108-cost-gap-repush` | 缺口一键重推死信（按钮可用性跟死信走、幂等确认弹窗、悬停死信标签看 ERP 拒绝原因、结果条剩余行数与表格一致、投递失败提示） |

跨仓脚本：ERP 侧的浏览器回归在 `yichen-erp/e2e/`（如 `m66-check.mjs` 覆盖工单完工采号）。

新增里程碑脚本：命名 `mes<N>-<主题>.mjs`，跑通后在这里登记一行。
