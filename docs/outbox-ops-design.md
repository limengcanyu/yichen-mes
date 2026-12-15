# Outbox 运维页设计（M8-A）

## 1. 问题

`sys_outbox` 是 MES 唯一的跨系统出口，投递失败只能 `psql` 改库重投：DBA 之外没人能看，DEAD 事件也没人知道。MES 二期把「失败事件可见 + 可手动重投」补上，之后再把 BOM 拉进来。

## 2. 范围

只做**查询 + 手动重投**。不做：编辑载荷、删除事件、改退避曲线、告警推送（这些要么危险要么需要额外通道，留到有真实诉求再说）。

## 3. 接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/v1/execution/outbox` | 分页查询，参数 `status` / `topic` / `keyword` / `pageNum` / `pageSize` |
| GET | `/api/v1/execution/outbox/{id}` | 详情（含完整 payload） |
| POST | `/api/v1/execution/outbox/{id}/retry` | 单条重投 |
| POST | `/api/v1/execution/outbox/retry` | 批量重投，body `{"ids":[...]}`，单次上限 50 |

`keyword` 同时匹配 `doc_no` 与 `payload`（事件表没有业务单号列，工单号/领料单号都在 JSON 里，用 `payload LIKE` 兜住即可，量级在十万级以内够用）。

列表不返回 `payload`（可能几十 KB，一页 20 条会撑爆响应），详情单独取。

## 4. 重投规则

| 当前状态 | 允许重投 | 处理 |
|---|---|---|
| `FAILED`（退避中/已耗尽次数） | 是 | `sendStatus=NEW`、`retryCount=0`、`nextRetryAt=null` |
| `DEAD`（不可恢复，已终止） | 是 | 同上——人工判断已修复（如 ERP 侧数据补齐）后强制重来 |
| `NEW`（还没投过） | 否 | `30028`：投递器下一轮自然会捡，重复重投只会打乱节奏 |
| `SENT` | 否 | `30028`：重投会重复推送，虽然 ERP 端幂等能挡，但没有业务理由 |

- 重投只重置投递状态，**不动 payload、不动 lastError**：原来的失败原因保留到下一次投递覆盖，方便对照「改了环境之后是否还报同样的错」；
- 重投不直接调用 ERP，仍然交给 `OutboxDispatcher` 下一轮（默认 5 秒）捡起——保持"运维只改状态、投递只有一条路径"；
- 批量重投逐条判定，返回 `{retried, skipped}`，不因其中一条不可重投而整体失败。

## 5. 权限与入口

- 新增菜单权限 `sys:outbox`（id=14，父 10 系统管理，path `/system/outbox`，sort 4），绑到 ADMIN 角色；
- MES 目前没有接口级 `@PreAuthorize`（只有登录态 + 前端菜单过滤），本页沿用同一约定，不单独引入接口鉴权，避免出现"页面上能点、接口却不认"的半套权限。

## 6. 前端

`/system/outbox`「事件投递」：

- 筛选：状态下拉（全部 / NEW / FAILED / DEAD / SENT）+ 主题下拉 + 关键词；
- 列表列：主题、状态（tag：SENT 绿 / FAILED 橙 / DEAD 红 / NEW 灰）、重试次数、最近结果、下次重试、创建时间、操作（详情 / 重投）；
- 多选 + 「批量重投」，成功后提示 `已重投 n 条，跳过 m 条`；
- 详情抽屉：完整 payload 格式化展示 + 投递元信息。

## 7. 测试与验收

服务层用例（`OutboxOpsTest`）：

1. 分页筛选：按状态、主题、关键词分别命中，且列表不带 payload；
2. 详情返回完整 payload；
3. `FAILED` 重投 → `NEW`、`retryCount=0`、`nextRetryAt=null`、`lastError` 保留；
4. `DEAD` 重投同上；`SENT` / `NEW` 重投 → `30028`；
5. 批量重投混合状态：`retried=1, skipped=1`，且不可重投那条未被改动。

真机验收：库里把一条 `SENT` 改 `FAILED` → 页面筛选 FAILED 能看到 → 点重投 → 变 NEW → 等一轮投递变 SENT（ERP 幂等命中）；浏览器逐项点筛选/详情/批量重投，断言无 pageerror。

## 8. 实现与验收（2026-12-15）

- 后端：`OutboxOpsController`（`/api/v1/execution/outbox` 列表/详情/单条重投/批量重投）+ `OutboxOpsServiceImpl`；列表复用 `OutboxEventView` 不带 payload，详情才带；`30028 OUTBOX_RETRY_REJECTED`
- 迁移：`V15__outbox_permission.sql`（`sys:outbox` 权限 id=14 + ADMIN 绑定 70064）
- 前端：`src/api/outbox.ts` + `src/views/system/Outbox.vue`，路由 `/system/outbox`，系统管理菜单加「事件投递」
- 测试：`OutboxOpsTest` 5 用例（筛选/详情载荷/FAILED 重投/DEAD 与拒绝规则/批量跳过），MES 全量 77 个 `@Test` 全绿
- 真机：把最新 `MATERIAL_RETURNED` 改成 FAILED（退避 +2h）→ 页面筛选能看到 → 批量重投提示「已重投 1 条」→ 5 秒内投递器捡起，状态 SENT、`retryCount=0`、命中 ERP 幂等；对已 SENT 事件再点重投返回 30028
- 浏览器：Playwright 12 条断言全绿（菜单、筛选、详情载荷、批量重投、状态流转、无 pageerror），脚本 `/tmp/pw/browser-m13.cjs`
- 过程中踩到并修掉：`updateById` 跳过 null 导致退避时间没清（补 `lambdaUpdate().set(...,null)`）
