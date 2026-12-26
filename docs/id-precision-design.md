# MES 前端雪花 id 精度治理（设计）

> 状态：**已落地（M68，2026-12-26）**；方案 A 已由用户确认
> 对标：ERP 侧同名治理已全量收口（`yichen-erp/docs/snowflake-id-precision-design.md`，M95–M100 五批 700+ 处）
> 本文范围：MES 单仓。ERP 仓不动。

## 0 一句话

MES 后端对 `Long` 的序列化是**「小了给数字、大了给字符串」**（`SafeLongSerializer`），于是同一个 `id` 字段在真机上**可能是 `number` 也可能是 `string`**；前端 `api/*.ts` 里 126 处 `id: number` 对这个事实一半对一半错，而错的那一半（雪花 id，19 位）是静默失败。

## 1 现状证据（都是代码事实，不是推测）

### 1.1 后端：`SafeLongSerializer` 是条件序列化

`yichen-mes-framework/.../config/JacksonConfig.java`：

```java
private static final long MAX_SAFE_INTEGER = 9007199254740991L;   // 2^53-1

if (value > MAX_SAFE_INTEGER || value < -MAX_SAFE_INTEGER) {
    gen.writeString(value.toString());   // 雪花 id 走这里 → string
} else {
    gen.writeNumber(value);              // 种子/小 id 走这里 → number
}
```

对比 ERP 同位置：`yichen-erp` 用的是 `ToStringSerializer.instance`，**一律字符串**。

由此产生三种运行时形态：

| 数据 | `id` 值 | 21 位以内的位数 | 下发类型 |
|---|---|---|---|
| 雪花 id（业务单据、物料、工单…） | 2135986319891894300 量级 | 19 位 | **string** |
| Flyway 种子行（角色、车间、部分主数据） | 1、2、3… | 1–3 位 | **number** |

### 1.2 前端：126 处 `id: number` 声明，其中约 120 处是谎话

```
yichen-mes-ui/src/api/execution.ts   39
yichen-mes-ui/src/api/base.ts        22
yichen-mes-ui/src/api/collector.ts   15
yichen-mes-ui/src/api/quality.ts     13
yichen-mes-ui/src/api/issue.ts       12
yichen-mes-ui/src/api/trace.ts        7
yichen-mes-ui/src/api/report.ts       5
yichen-mes-ui/src/api/aps.ts          3
yichen-mes-ui/src/api/outbox.ts       2
```

已经存在的「靠 `String()` 兜」的痕迹说明问题被反复踩过：`MaterialIssue.vue` 里 `String(m.erpMaterialId || m.id) === String(id)`（两处）、`Operation.vue` 里 `String(r.id) === String(routingId.value)`、`Routing.vue` 里 `query: { routingId: String(row.id) }`。

### 1.3 已知的一处真缺陷（和 ERP M95 同款）

`yichen-mes-ui/src/views/system/RoleList.vue:13`

```html
<el-button link type="danger" :disabled="row.id === 1" @click="handleDelete(row)">删除</el-button>
```

- **现状**：ADMIN 角色是 Flyway 种子、`id = 1` → 后端下发 `number 1` → `1 === 1` 成立 → 按钮禁用，**看起来是对的**。
- **一旦按方案 A 把后端改成一律字符串**：下发 `"1"` → `"1" === 1` 恒 false → 内置超管删除按钮亮起（后端仍有守卫删不掉，但用户会一直看到并一直点）。
- 这条说明：**本设计不只是"改前端类型"，它必然牵动这一处判断**。ERP M95 是在前端把判断改成 `String(row.id) === '1'`，MES 照抄即可。

### 1.4 为什么不能只改前端类型（这是本轮最重要的判断）

如果保持后端条件序列化不变，前端诚实的类型只能是 `string | number`——126 处全变联合类型，每个 `.id` 使用点（`===`、`find`、`Map` 键、`router.push` query、`el-select` 的 `value`）都要 union 化，**长期成本远高于一次性把契约统一**。

反过来说，**把后端改成一律字符串是"消灭问题"而不是"标注问题"**：改完之后 `id` 只有一种运行时类型，前端 `string` 就是真话，`vue-tsc` 能替你守住每一站（这是 ERP M96–M100 五批能一次批一次批推进的原因）。

## 2 影响面盘点（决定方案可行性）

| 面 | 现状 | 方案 A 后的变化 | 风险 |
|---|---|---|---|
| MES 前端 | 126 处 `id: number` + 1 处 `=== 1` | 全改 `string`；`RoleList` 判断改 `String(row.id) === '1'` | 中（类型传播，`vue-tsc` 兜底）|
| MES 后端测试 | 无 `jsonPath("$.id")` 数值断言（已 grep） | 无影响 | 低 |
| MES → ERP Outbox | 载荷里的 id 由同一个 `ObjectMapper` 序列化 | 载荷里的小 id 从 number 变 string | **需实测**：ERP 开放接口用 Jackson 反序列化，`Long` 字段接受 `"1"` 与 `1` 都行；但**必须跑一遍已有 Outbox 相关测试 + 真机投递** |
| PDA / 第三方调用方 | 仅本项目前端 | 无 | 低 |
| e2e 脚本 | 已有脚本按 DOM 文本断言为主 | 无 | 低 |
| API 文档（knife4j） | `Long` 仍显示 `integer(int64)` | 不变（只改序列化，不改类型） | 低（需在文档里写明「下发为字符串」）|

## 3 落地方式（**已定：一次改完，不分批**）

原计划分 M68（`base`+`execution`）/ M69（其余 7 文件）两批。实际执行时改为一次改完，原因写在门禁里：

> 本轮门禁新增 R6（`src/api` 里 id 声明成 `number` 直接失败）。R6 拦的是**声明**而不是用法，所以「只改一半文件」的中间态会让 `prebuild` 变红 → `npm run build` 失败 → CI 的 frontend job 直接红。ERP 能拆五批，是因为它的门禁只拦 `Number(x.id)` 这类**用法**。

改完的清单：

| 层 | 文件 | 规模 |
|---|---|---|
| 后端 | `yichen-mes-framework/.../config/JacksonConfig.java` | `SafeLongSerializer` → `ToStringSerializer.instance` |
| 门禁 | `yichen-mes-ui/scripts/check-id-precision.mjs` + `package.json` 的 `prebuild` | R1–R6 六条规则 |
| api 层 | `base / execution / collector / quality / issue / trace / report / aps / outbox` | 126 处 id 声明 → `string` |
| 视图层 | `WorkOrder / Inspection / BatchTrace / CalendarDetail / Equipment / Station / SpareIssue / Andon / pda / report×3` | 19 处（`vue-tsc` 逼出来的连带） |
| 缺陷 | `RoleList.vue` 的 `row.id === 1` | → `String(row.id) === '1'` |
| 分页 | `Demands.vue`、`MaterialIssue.vue` 的 `total.value = data.total` | → `Number(data.total || 0)` |

门禁修前基线 **120 处**（119 条 R6 + 1 条 R3），修后 **0 处**（扫描 61 个文件）。

## 4 方案取舍（**已定：方案 A**）

### 方案 A（采纳）：后端一律字符串，前端全 `string`

- 改 `SafeLongSerializer` → 直接换成 `ToStringSerializer.instance`（与 ERP 完全一致）。
- 好处：`id` 运行时只有一种类型；两个仓的接口契约统一（MES↔ERP 对接、开放平台、未来合并部署都少一层「这字段是数还是串」的猜测）；前端类型能真正被 `tsc` 守住。
- 代价：① 前端 126 处类型改动（分两批）；② 所有「小 id 比较」要改成字符串比较（已找到 1 处）；③ Outbox 载荷里的小 id 变字符串，**必须先跑一遍 Outbox/ERP 联调测试 + 真机投递确认 ERP 接受**；④ 已有的、拿 `typeof id === 'number'` 判断的代码（grep 未发现）会失效。

### 方案 B：前端类型诚实地写成 `string | number`（未采纳）

- 后端不动。126 处变联合类型，每个使用点 union 化。
- 好处：不动契约，零跨系统风险。
- 代价：类型噪音长期存在，`find`/`Map`/`===` 处处要 `String()`；而且**新写的代码几乎一定又会写成 `number`**，问题会持续回流。**不推荐**：这等于把「消灭缺陷」降级成「永久标注缺陷」。

### 方案 C：不动（只补文档说明）

- 只把「id 可能是 number 也可能是字符串」写进 `AGENTS.md`，并把 `RoleList` 那处判断改成 `String(row.id) === '1'`（防将来改序列化）。
- 好处：零成本。
- 代价：雪花 id 的静默失败照旧（例如某处 `Number(row.id)` 拉详情必然 10004；目前 grep 未发现，但只要有人写就会出现，且**没有任何门禁会拦**）。

**我的建议是 A**：MES 与 ERP 是同一套雪花 id、同一种前端栈、未来还要合并部署/走开放平台，**两个仓对"id 下发形态"必须有同一个答案**；而 ERP 的答案已经是「一律字符串」并被 700+ 处代码与 5 批 e2e 验证过。MES 维持条件序列化，等于在一个已经统一的产品矩阵里留一个例外。

## 5 不做清单（明确排除，避免范围膨胀）

- 不改任何 `BigDecimal` / 金额 / 数量字段的序列化（只动 `Long`）。
- 不改后端 DTO 里 `Long` 的类型声明（只改 Jackson 序列化行为）。
- 不引入 `json-bigint` / 自定义 `transformResponse`（ERP 已否决过同款方案）。
- 不改 ERP 仓任何代码。
- 不做「按接口粒度选择字符串/数字」的开关（那会让契约再次分叉）。

## 6 验收记录（2026-12-26 已回填）

| 项 | 结果 |
|---|---|
| 门禁修前基线 | 120 处（R6 119 + R3 1） |
| 门禁修后 | 0 处（扫描 61 个文件） |
| `npx vue-tsc --noEmit` | 0 error（修前连带 39 处，分 9 文件） |
| `npm run build` | 通过（`prebuild` 先跑门禁，`vite build` 14.8s） |
| 真机契约（新） | `system/roles` 返回 `id="1"`、`total="1"`、`current="1"`，`version=0`（`Integer` 不受影响） |
| 真机契约（旧，反向验证） | 临时还原 `SafeLongSerializer` 重打包重启 → `id=1`、`total=1` |
| 反向验证（前端） | 把 `RoleList` 还原成 `row.id === 1` → e2e「内置超管删除按钮禁用」FAIL |
| 浏览器回归 | `e2e/mes68-id-precision.mjs` **19 OK / 0 FAIL** |
| 后端回归 | `HttpE2ETest`(8) + `ReportApiTest`/`CollectorAuthTest`/`OutboxOpsTest`/`InspectionDecidedOutboxTest`/`MaterialIssueFlowTest`(31) = **39 例全绿**（全局序列化只影响 JSON 出口，MES 只有 4 个类用 MockMvc） |
| CI | 新增 `frontend` job（`npm ci` + `npm run build`），门禁在云端真正生效；此前 MES 的 `ci.yml` 只有后端 `build` job |
| 旁证回归 | `e2e/mes41-reliability.mjs` 23 OK / 0 FAIL；`e2e/mes37-oee-trend.mjs` 17 PASS / 0 FAIL |

本轮发现并**已修**的既有告警（同一轮收尾）：`Andon.vue` 把占位符 `—` 传给 `el-statistic` 的 `value`（Element Plus 期望 `Number | Object`），控制台打 `Invalid prop`。修法：MTTA/MTTR 这两张卡改成普通文本块（`.stat-text`：标题 12px 次级色 + 数值 20px，与 `el-statistic` 排版对齐），5 张纯计数卡继续用 `el-statistic`；`e2e/mes68-id-precision.mjs` 的告警过滤同步收紧到 `prop "total" | el-pagination | el-statistic`，`e2e/mes32-andon.mjs` 的两条统计卡断言改为按 `.stats` 子元素个数 + 整体文本断言（不再依赖 `.el-statistic__head`），并新增「MTTA 值是 `—` 或 `x.x 分`」一条。
