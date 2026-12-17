# M19 退料原因分类与差异按原因拆分

> 对标基线：SAP 移动类型 **262（退料）的 reason for movement / reason code**、Oracle EBS WIP 的
> `Return transaction` 搭配 `Reason Code`（退回原因通常配「料废 / 工艺变更 / 超领退回 / 其他」四码）、
> 用友/金蝶退料单的「退料原因」字段（常见字典：料废、报废、多余退回、质量问题）。
> 主流系统里退料单**没有无原因退料**：退了多少必须能解释成哪类损失或哪类余量，否则差异分析只能看到总数。

## 1. 问题

M7-D 加的按行部分退料（`wo_material_return_line`）只记数量与备注，退料单头只有一个自由文本 `remark`。
这导致两件事做不了：

1. **差异报表只能看总数**：`MaterialVarianceView` 每行给出 `returnedQty`，但「退了 5 个到底是料废还是领多了」看不出来。
   料废是该盯的质量问题，超领退回是领料纪律问题，混在一起数字毫无指导意义。
2. **口径漂移风险**：现在原因的写法只能靠 `remark` 自由文本（「料废」「来料报废」「坏了」）。
   M18 之后净额进入倒冲封顶与完工校验，若将来有人按自由文本做统计，必然统计不出来。

## 2. 原因字典（本组件的唯一事实来源）

四个码，够中小企业分辨「损失」与「余量」两类性质：

| 码 | 中文 | 性质 | 典型场景 |
|---|---|---|---|
| `MATERIAL_DEFECT` | 料废 | 损失 | 来料/加工过程中报废，退库不可再用 |
| `PROCESS_CHANGE` | 工艺变更 | 余量 | BOM 或工艺改了，该组件不再需要 |
| `OVER_ISSUE` | 超领退回 | 余量 | 发料发多了，整批退回库房 |
| `OTHER` | 其他 | 未分类 | 兜底，不传时默认落这个 |

判定原则：**能归到前三类就必须归**，`OTHER` 只做兜底。不设第五类「质量不合格」，因为它与「料废」在
库存语义上完全一样（都退回库房、都由质量流程另行处理），多一个码只会让人在两个相近选项间纠结。

原因**落在退料行**，不在单头：一次退料里 A 料是料废、B 料是超领退回是常态，单头放一个原因必然失真。
（SAP 的 reason for movement 也是按行/按移动记的。）

## 3. 边界

- **不做**：原因的量级校验（比如「料废不能超过领料量 10%」）、按原因走不同审批流、原因对应的财务科目映射。
  这些属于成本与质量体系，MES 侧只负责如实记录。
- **不做**：原因字典的数据库配置化。四个固定码由代码枚举提供，接口暴露字典（`GET /execution/return-reasons`）
  给前端下拉，避免前后端各写一份。
- **不改**：退料与整单红冲的互斥、可退量校验、批次回补、Outbox 投递载荷结构（暂不把原因推给 ERP ——
  ERP 的入库流水目前没有原因维度，硬塞进 remark 会让下游靠文本解析，属于倒退；要做等 ERP 侧加列再做）。

## 4. 数据

V26 迁移，只加一列：

```sql
ALTER TABLE wo_material_return_line ADD COLUMN IF NOT EXISTS return_reason VARCHAR(32) DEFAULT 'OTHER';
```

- 默认 `OTHER`：存量数据与不传原因的调用方自动归到兜底，`NOT NULL` 语义由默认值保证。
- 不加索引：原因是报表维度，退料行量级本来就小，按 `return_id` 取行后内存聚合即可。
- 实体 `MaterialReturnLine` 加 `returnReason`，另加 `@TableField(exist = false) String returnReasonLabel`
  供列表/详情直接显示中文（label 只有一处映射，写在枚举里）。

## 5. 写入

`MaterialReturnRequest.Line` 加 `reason`（可选）。`MaterialReturnServiceImpl.post` 里统一归一：

- 空值 → `OTHER`；
- 非空且不在枚举里 → `ErrorCode.PARAM_ERROR`，文案点名该行物料与合法取值（`"退料原因 X 不在可选范围（MATERIAL_DEFECT / PROCESS_CHANGE / OVER_ISSUE / OTHER）"`）；
- 大小写敏感（前端下拉给的就是大写码，不做模糊匹配 —— 模糊匹配会让 `material_defect` 与 `MATERIAL_DEFECT` 落成两种值）。

校验放在「先整体校验」那一段，与数量校验同批执行：任何一行不合法都不落任何副作用。

## 6. 读取与聚合

`MaterialVarianceView` 增加两个层次：

```java
/** 整单退料按原因汇总（只列发生过的原因） */
private List<ReasonQty> returnedByReason = new ArrayList<>();

public static class ReasonQty {
    private String reason;       // 码
    private String reasonLabel;  // 中文
    private BigDecimal qty;
}
```

`MaterialVarianceView.Line` 同样加 `List<ReasonQty> returnedByReason`（该物料的退料按原因拆分）。

实现方式：`MaterialVarianceServiceImpl` 在取已发料行之后，**再查两次**（不是按物料 N 次）：
先按 `wo_material_return.issue_id ∈ 本工单的领料单 id` 取出退料单 id 集合，再 `in` 一次取退料行，
按 `(material_id, return_reason)` 聚合到 `Map<Long, Map<String, BigDecimal>>`，同时喂给行级与整单级汇总。
用 `wrapper` 做 join 需要自定义 SQL，这里两次 `in` 查询更省事，量级也够（一张工单的退料单是个位数）。

排序固定：`MATERIAL_DEFECT → PROCESS_CHANGE → OVER_ISSUE → OTHER`，让「损失」永远排前面，
报表读者不需要每次重新扫一遍才知道哪类大。

退料单列表/详情本身不需要聚合：行上直接带码与中文。

## 7. 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/v1/execution/return-reasons` | 原因字典，返回 `[{value,label}]`，前端下拉直接用 |
| POST | `/api/v1/execution/issues/{id}/returns` | 已有接口，行新增可选 `reason` |
| GET | `/api/v1/execution/orders/{id}/material-variance` | 已有接口，新增 `returnedByReason`（整单 + 行级） |

权限沿用 `exe:material:issue`（退料属于领料发料），字典接口同权限 —— 没有该权限的人不需要看到下拉。

## 8. 前端

1. `MaterialIssue.vue` 退料弹窗：每行加「退料原因」列（`el-select`，四选项，默认「其他」），
   底部原来的「退料原因（可选）」自由文本框改名为「退料备注」——名不副实的输入框是下一轮歧义的源头。
2. 退料单明细弹窗加「退料原因」列（显示 `returnReasonLabel`）。退料记录列表（单头级）**不加**原因列：一张退料单可以多种原因，单头显示哪个都是错的，要看原因点「明细」。
3. `WorkOrder.vue` 用料差异区：表格上方加一行摘要「退料按原因：料废 2 / 超领退回 1」，
   仅当 `returnedByReason` 非空时显示；表格内的「已退」列加 tooltip 展示该物料的按原因拆分。

## 9. 测试计划（新增 `ReturnReasonTest`，4 例）

1. `reasonPersistedOnLine`：带 `MATERIAL_DEFECT` 退 2，查退料行 `return_reason` 与 `returnReasonLabel`；
2. `reasonDefaultsToOther`：不传原因，落 `OTHER`；
3. `invalidReasonRejected`：传 `BAD_CODE`，抛 `10001`，且不落任何退料行（可退量不变）；
4. `varianceSplitsByReason`：同一物料**分两次请求**退料（第一次料废 2、第二次超领退回 1 —— 同一请求里两行打同一条领料行，
   可退量校验都用同一份快照，会互相看不见对方，故必须分两次），差异视图整单汇总为两类 2/1，
   行级 `returnedByReason` 同样两组，且净耗 = 已发 − 3。

回归面：`MaterialReturnTest`（5 例）、`MaterialVarianceTest`（3 例）、`NetConsumptionTest`（6 例，净额口径会读到新的聚合逻辑）。

## 10. 风险与后续

| 风险 | 处理 |
|---|---|
| 存量退料行没有原因（默认 OTHER），报表会出现一大坨「其他」 | 接受：改造前的历史数据本就无法还原原因，硬猜比空着更糟；V26 只在列上给默认值，不回填 |
| 前端默认选「其他」会让人懒得改 | 只能靠提示文案（下拉 tooltip：「能归到料废/工艺变更/超领退回的请归类」）+ 报表可见性倒逼；不强制阻断，退料是现场动作，卡住会让人绕开系统 |
| 下一轮做 ERP 侧原因维度时要改两仓 | 已记入后续：ERP `inv_transaction` 加 `reason_code`，退料载荷带 `reason`；本轮不做 |
| 与质量流程重叠（料废要不要开异常事件？） | 不做自动联动：退料是库存动作，报废是质量动作，是否有报废单由质量流程决定；避免一次退料生成两条互相矛盾的记录 |
