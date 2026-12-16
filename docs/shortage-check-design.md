# 物料齐套校验（M8-B3）设计

> 目标：工单下达前按 BOM + ERP 结存算缺料，缺料不许静默下达，主管可强制下达并留痕。
> 对标：SAP 的 availability check（`CO24`/缺料清单）+ 缺料例外消息；Odoo 的 `mrp` 组件可用性提示。只做"下达时点"的一次校验，不做 ATP/预留。

## 1. 为什么现在做

M8-B2 已经能按 BOM 算建议领料量并读 ERP 结存，但工单下达（`release`）仍然是"有工艺路线就放行"——`WorkOrderServiceImpl.release` 里只留了一行注释。结果是缺料工单照样进车间，到报工/领料时才炸；下一步的倒冲领料（M8-C）更依赖"下达时库存是够的"这个前提。

## 2. 口径（与领料建议同源，禁止另写一套）

- 需求量：直接复用 `MaterialSuggestService.suggest`（`qtyPer × planQty ÷ baseQty × (1 + lossRate)`，4 位），只算 `ACTIVE` 行；
- 结存：`MaterialStockPort` 按领料仓查，**未知一律 null**；
- 缺口：`shortage = required − onHand`，只有 `onHand != null` 才算；
- 结论：
  - `ready = true`：没有一行 `shortage > 0`（**库存未知不算缺料**，避免 ERP 抖动卡死下达）；
  - `ready = false`：至少一行 `shortage > 0`，同时给出 `unknownCount` 让人知道还有几行没查到库存；
  - 工单未配 BOM：`ready = true` + `message`，不拦（一期允许无 BOM 工单靠手工领料）。

## 3. 接口

| 方法 | 路径 | 权限 | 说明 |
|---|---|---|---|
| GET | `/api/v1/execution/orders/{id}/shortage-check` | `exe:order` | 只查不算账，给页面「齐套检查」按钮用 |
| POST | `/api/v1/execution/orders/{id}/release?force=false` | `exe:order` | 下达；非齐套且 `force=false` 返回 `30032` |

`shortage-check` 返回：

```json
{
  "workOrderId": "…", "bomCode": "BOM-MES-E2E", "bomVersion": "1.0",
  "ready": false, "unknownCount": 1, "message": null,
  "lines": [
    {"materialId":"…","materialCode":"MAT-001","materialName":"不锈钢螺丝 M8","unit":"个",
     "requiredQty":105.0,"onHandQty":100.0,"shortage":5.0,"isKey":true}
  ]
}
```

## 4. 下达闸门与强制下达

- `release(id)`（老签名）等价 `release(id, false)`，保持既有调用与测试不变；
- 非齐套：抛 `30032 MATERIAL_SHORTAGE`，消息里带前 3 条缺料（`MAT-001 缺 5`），页面可直接展示；
- 强制下达（`force=true`）：允许过闸，但同时开一条 `wo_exception_event`（`type=MATERIAL_SHORTAGE`，`status=OPEN`，描述写缺料清单），把"谁越过了闸门"变成可查记录——与 `hold` 必须挂异常事件是同一套思路；
- 齐套或未配 BOM：不开异常、不拦。

## 5. 错误码与权限

- `30032 MATERIAL_SHORTAGE`（"物料不齐套，缺料时不能下达"）；
- 权限沿用 `exe:order`，不新增菜单/权限种子。

## 6. 前端

工单页操作列加两个入口：

1. 「齐套检查」——弹窗显示缺料表（物料 / 需求 / 结存 / 缺口，未知显示"库存未知"），底部按结论给「直接下达」或「强制下达」；
2. 原「下达」按钮行为不变（后端可能返回 30032，由拦截器提示）。

## 7. 测试计划（`ShortageCheckTest`，4 例）

| 用例 | 断言 |
|---|---|
| 库存充足 | `ready=true`，`release` 成功，无异常事件 |
| 缺料下达 | `release` 抛 30032，状态仍 `SCHEDULED`，无任务生成 |
| 强制下达 | `release(force=true)` 成功 → `RELEASED`，生成 1 条 `MATERIAL_SHORTAGE` OPEN 异常，描述含物料编码与缺口 |
| 库存未知 | ERP 不可用（端口返回 null）→ `ready=true`、`unknownCount=行数`，`release` 正常 |

预计 MES 88 → 92 个 `@Test` / 17 类。

## 8. 验收标准

1. `mvn clean package` 全绿（92 tests），`npm run build` 通过；
2. 真机：给 `BOM-MES-E2E` 的 MAT-001 造结存 50（需求 105）→ 齐套检查 `ready=false`、缺口 55 → 直接下达返回 30032 → 强制下达成功且生成异常事件；补足库存后新工单可正常下达；
3. 浏览器：齐套弹窗数据正确、强制下达弹确认、操作后无 pageerror；
4. AGENTS / README / 本文件同步。

## 9. 不做（差距登记）

- 不做 ATP / 预留 / 按批次拣配：那是"下达即占用"，要配合预留表与过期释放，等出现"料被抢"再上；
- 不做跨仓汇总：当前只查默认领料仓，多仓领料前先把仓库维度加进端口签名；
- 不做定时巡检（批量缺料报表）：先把单工单闸门跑顺。
