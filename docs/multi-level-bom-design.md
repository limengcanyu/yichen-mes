# M10-B 多级 BOM 展开 + 半成品子工单

> 对标基线：SAP 的多层 BOM 展开（BOM Explosion，`CS12/CS13`）与计划订单/生产订单派生（`MD01/MD02` → `CO01`）、
> Oracle 的 `BOM_STRUCTURES` 多层展开与 `WIP_DISCRETE_JOBS` 子装配、用友/金蝶的「多级 BOM 展开 + 半成品生产订单」、
> Odoo MRP 的 `mrp.bom.explode()` 与分级 MO（`mrp.production` + `child_mo`）。
>
> 共同口径：**逐层按累计用量展开**；中间层是「自制件（有 BOM）」就另开一张生产/子工单去生产，采购件不外扩；
> 需求从上层往下传（父子 pegging），不是把整棵树摊平成一张领料单。

## 1. 问题

M8-B1 建 BOM 时环检测已按通用递归写（`BomServiceImpl.dfsForCycle`，深度上限 20），注释里也留了口：
「一期只展开单层，将来放开多级不用重写」。但业务侧仍是单层：

1. **看不到整棵树**：产品下挂半成品，半成品再下挂原料，计划员只能一层一层点开不同 BOM 自己算，无法回答
   「这台整机一共要多少颗 M8 螺丝」。
2. **半成品没人生产**：`WO` 由计划员手工按产品建，组件里只要写了自制半成品，实际生产中就出现
   「父工单要 10 个半成品，但没有任何工单去造它们」，领料时只能去库里拿现成的，缺料就卡住。
3. **子件需求没有归属**：即使人工建了半成品工单，父子之间没有关联字段，无法回答「这张子工单是为哪张父工单服务的」，
   变更父工单数量时也不知道要连带调整谁。

## 2. 边界

**做**
- `GET /api/v1/base/boms/{id}/explode?qty=N`：多级展开（只读），逐层算累计需求，输出 `level / path / demandQty / makeOrBuy`；
- `POST /api/v1/execution/orders/{id}/sub-orders`：对根工单 BOM 中所有「自制件（有 ACTIVE BOM）」递归生成子工单，
  子工单 `planQty` = 逐层累计需求，自动带自己的 ACTIVE BOM 与路线；
- `wo_order` 加 `parent_order_id / root_order_id / bom_level`，形成父子树；同父同件幂等（重复调用返回已有，不重复建）；
- `replan=true` 时按当前父工单数量重算子工单计划数量（仅 `CREATED/SCHEDULED`）；
- 前端：BOM 页「多级展开」抽屉（层级缩进 + 自制/采购标签），工单页「展开子工单」按钮 + 层级/父单列。

**不做（记入待办）**
- 净需求（扣现有库存/在制再下单，SAP 的 `MD04` 净算逻辑）：一期按毛需求全量下单；
- 批量与取整策略（SAP 的 rounding value / minimum lot size）：一期按需求原值（4 位小数）下单；
- 虚拟件（phantom assembly，SAP 的 `SF` 特殊采购类型）：虚拟件不下子工单，直接把它的组件上提；
- 替代料/可选件、按订单 BOM（sales order specific BOM）；
- 半成品工单完工后自动入库到 ERP（沿用现有 `WO_COMPLETED` 回写，产品就是半成品物料，链路天然可用）。

## 3. 数据模型（V24）

```sql
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS parent_order_id BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS root_order_id   BIGINT;
ALTER TABLE wo_order ADD COLUMN IF NOT EXISTS bom_level       INT DEFAULT 0;
COMMENT ON COLUMN wo_order.parent_order_id IS '父工单（BOM 展开生成时写入），手工建单为空';
COMMENT ON COLUMN wo_order.root_order_id   IS '根工单 id：顶层工单=自身，子工单继承父的根';
COMMENT ON COLUMN wo_order.bom_level       IS 'BOM 层级：顶层 0，子工单 1，孙工单 2…';
CREATE INDEX IF NOT EXISTS idx_wo_parent ON wo_order (tenant_id, parent_order_id);
```

测试库 `schema.sql` 同步这三列（`idx_wo_parent` 用普通索引即可）。

## 4. 展开规则

### 4.1 需求传递（唯一公式）

每一层都用 `base.support.BomQty.demand`，不许另写乘法：

```
本层需求 = BomQty.demand(qtyPer, lossRate, 上层需求, 上层 BOM 的 baseQty)
```

顶层「上层需求」= 用户传入的 `qty`（BOM 展开）或根工单 `planQty`（子工单生成）。
所以损耗率是**逐层累乘**的：半成品自身有 3% 损耗、它的组件有 5% 损耗，最终原料需求 = 上层 × 1.03 × 1.05。

### 4.2 自制 / 采购判定

一期没有「采购类型」主数据（`md_material` 没有 make/buy 字段，ERP 侧也没有同步），所以判据是：

- 该组件**存在 ACTIVE BOM** → `MAKE`（自制），继续向下展开；
- 没有 ACTIVE BOM → `BUY`（采购/外协），叶子节点，不再展开。

代价：一个本该自制但还没建 BOM 的半成品会被当采购件处理。为此展开结果额外给 `notes`
统计「按采购处理的自制嫌疑件」（组件编码在 `md_material` 里 `category` 含 `半成品/SUB` 的，仅提示不改判定），
并写入设计文档与页面提示，等 ERP 补 `procurement_type` 字段后再替换判据。

### 4.3 成环与深度

- 用 `path`（物料 id 的 LinkedHashSet）判环，走回路径上已有物料 → `30030 BOM 成环`；
- 层级超过 `MAX_DEPTH=20` → `30030 BOM 层级超过 20 层`；
- 这两个守卫与 M8-B1 的保存期检测同口径，展开期再查一次（存量数据可能被直接改库搞成环）。

### 4.4 自制件缺路线

生成子工单必须有 `routingId`（工单创建要求）。取值顺序：

1. 该自制件的 ACTIVE BOM 上绑定的 `routing_id`；
2. 否则按产品查 `base_routing` 的 ACTIVE 路线（`product_material_id` 匹配，多条取最新一条）。

两者都没有 → **不建子工单**，记入 `skipped`（`reason=NO_ROUTING`），并且**不再向下展开**该分支
（没有工单承接，下层需求无处归属，硬建孙工单会变成孤儿）。展开接口不受影响，照常返回整棵树。

### 4.5 幂等与重算

- 唯一键语义：`(parent_order_id, product_material_id)` 在同租户内只允许一张子工单（`deleted=false`）；
- 重复调用 `sub-orders` → 命中已有 → 放进 `reused`，不动数量；
- `replan=true` → 命中已有的，如果状态是 `CREATED/SCHEDULED` 且数量不同，则更新 `planQty`（并清 `bom_id` 重取），
  已下达（`RELEASED` 及以后）的一律跳过并放进 `skipped`（`reason=ORDER_STARTED`）；
- 归档/取消的子工单不参与复用判断（`CANCELED` 视为不存在，可重新生成一张新的）。

### 4.6 状态守卫

根工单必须是 `CREATED` 或 `SCHEDULED`：已下达的工单再补子工单，会让父子计划脱节（子单来不及生产），
直接 `30002 单据状态不允许`。同理根工单没有 `bomId` 时无法展开（`10004`）。

## 5. 接口与页面

**多级展开（只读）**

```
GET /api/v1/base/boms/{id}/explode?qty=100
→ { bomId, code, bomVersion, rootMaterialId, rootMaterialCode, rootQty,
    maxLevel, lines: [ { level, path, materialId, materialCode, materialName,
                         qtyPer, demandQty, lossRate, makeOrBuy, bomId, routingId, operationSeq } ],
    notes: [ "…" ] }
```

`path` 形如 `MES-E2E-001 > SUB-001 > BOLT-M8`，前端按 `level` 缩进；`makeOrBuy` 只有 `MAKE/BUY` 两个值。

**生成子工单**

```
POST /api/v1/execution/orders/{id}/sub-orders?replan=false
→ { rootOrderId, created: [SubOrderItem], reused: [...], skipped: [ { materialCode, reason, message } ] }
```

**查询子工单**

```
GET /api/v1/execution/orders/{id}/sub-orders
→ List<WorkOrder>（按 bom_level, doc_no 排序）
```

**页面**

- BOM 列表行「多级展开」→ 抽屉：层级缩进树 + 需求数量 + 自制/采购标签 + 根数量输入框（改数量重算）；
- 工单列表行「展开子工单」（`CREATED/SCHEDULED`）→ 确认后弹结果：新建 N 张 / 复用 M 张 / 跳过 K 张（附原因）；
  列表新增「层级」列（`L0/L1/L2`）与「父工单」列，父单可点开对应工单抽屉；
- 工单详情抽屉加「子工单」小节，列出直接下级。

## 6. 测试清单（`MultiLevelBomTest`，号段 `9_910_*`，共 8 例）

1. 两级展开：整机 10 台、半成品 2/台 → 半成品需求 20，其下 M8 螺丝 4/半成品 → 80；
2. 损耗逐层累乘：半成品 10% + 螺丝 5% → 10 台时螺丝 = 10×2×1.1×4×1.05；
3. 三级展开 `level/path` 正确，`makeOrBuy` 判定（有 ACTIVE BOM = MAKE，否则 BUY）；
4. 成环展开抛 `30030`（直接 JDBC 造出环，绕过保存期校验）；
5. 生成子工单：数量、`parent_order_id/root_order_id/bom_level`、`bom_id`、`routing_id` 继承正确；
6. 幂等：同父同件重复展开 → `reused` 有值、`created` 为空、库内只有一张；
7. 自制件无路线 → `skipped(NO_ROUTING)`，该分支不再下探，兄弟节点照常建单；
8. `replan=true` 更新 `CREATED` 子单数量；已 `RELEASED` 的子单 → `skipped(ORDER_STARTED)`；
9. 根工单已下达再展开 → `30002`；无 BOM → `10004`。

## 7. 验收标准

- `mvn -pl yichen-mes-admin -am clean package` 全绿（144 + 8 = 152）；
- `npm run build` 通过；
- 真机：造「整机 → 半成品（自制）→ 原料」两级 BOM，展开 10 台得 20 个半成品、80 颗螺丝；对工单展开子工单，
  库内出现 1 张 `L1` 子工单且带半成品 BOM/路线；重复展开返回 `reused`；浏览器回归覆盖展开抽屉与子工单结果弹窗。

## 8. 风险

| 风险 | 说明 | 缓解 |
|------|------|------|
| 采购类型判据粗糙 | 无 ACTIVE BOM 一律当采购件，可能漏下子工单 | 展开结果给 `notes` 提示 + 待 ERP 同步 `procurement_type` 后替换 |
| 毛需求下单 | 不扣现有库存，可能多下单 | 页面提示「毛需求」，净需求（`MD04` 式）列入待办 |
| 小数计划量 | 单位用量 4 位小数累乘后可能产生 0.0001 级尾差 | 统一 `BomQty` 4 位 HALF_UP，跨层不二次取整 |
| 子工单数量漂移 | 父工单改数量后子单不同步 | `replan=true` 手动重算，已开工的显式跳过并提示 |
| 层级过深导致展开慢 | 递归逐层查 BOM/路线，N+1 查询 | 单租户单次展开限制 `MAX_DEPTH=20`，按产品缓存同一次请求内的 `findActiveByProduct` 结果 |
