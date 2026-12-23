# M34 OPC-UA 适配（第二个采集协议）设计

> 状态：设计待确认（2026-12-23）
> 前置：M33 采集通道与点位（`dev_channel` / `dev_point` / `CollectorProtocolClient` SPI / 轮询调度 / 健康度 / 幂等键）
> 目标：在 M33 的协议 SPI 上再加一个 `OPC_UA` 客户端，让车间里已经跑 OPC-UA Server 的设备（西门子 S7-1500、汇川、KEPServerEX、机器人/机床网关）能被 MES 直接读，不必让现场改 Modbus 或写私有驱动。

## 1. 现状与缺口

### 1.1 已有什么（M33 打好的底子）

- `CollectorProtocolClient` SPI：`probe(ChannelConfig, List<PointConfig>) → List<PointReading>`、`read(...) → Map<pointId, 原始值>`；**返回值里缺席的点 = 本次没读到**，上层据此跳过，绝不把缺席当 0。
- `ProtocolRegistry` 按 `protocol()` 动态注册，新增协议只加一个 Bean，调度/健康度/幂等一行不用改。
- `dev_channel.config_enc`（AES-GCM，`SecretCipher`）+ `ChannelRequest.config` + `ChannelView.hasConfig` 已就位，注释原话就是「OPC-UA 证书/口令走 configEnc，M34 再用」——**用户名口令直接复用，不加列、不改表、不写迁移**。
- 轮询调度（`CollectorPollJob` 单任务扫全通道、按通道自己的 `poll_interval_ms` 判到点）、健康度（`ACTIVE/PAUSED/FAULT`）、三条不变量（读不到不写 0 / DELTA 首轮只记基线 / 状态连续两次才落信号）、幂等键生成，全部与协议无关。

### 1.2 缺口（本轮要补的）

1. **没有 `OPC_UA` 客户端**：`ProtocolRegistry` 现在只注册了 `MODBUS_TCP` 与 `SIM`。
2. **OPC-UA 是长会话协议**：TCP 握手 → Hello → OpenSecureChannel → CreateSession → ActivateSession，每次轮询都建一遍会把设备连接数打满。Modbus 是「一次 poll 一个短连接」，M33 没有连接复用问题，这里有。
3. **地址体系不同**：Modbus 是 `HOLDING:100`，OPC-UA 是 NodeId（`ns=2;s=Device1.Tag`、`ns=2;i=1001`）。
4. **类型体系不同**：Modbus 要用户填 `INT16/UINT32` 再按功能码解码；OPC-UA 的 `Variant` **自带类型**，不该再让用户猜。
5. **「读到了但质量差」**：OPC-UA 常见「节点存在、StatusCode 不是 Good」。这种必须与「读不到」同样处理——缺席，不落值。

### 1.3 明确不对标（不把 MES 做成 OPC-UA 网关）

- 不做节点浏览（Browse）与节点树 UI——那是 KEPServerEX / UaExpert 的活。
- 不做订阅（Subscription/MonitoredItem）与事件（Alarm & Condition）——MES 要的是「周期取数」，毫秒级变化用不上。
- 不做证书/安全策略管理（信任链、Basic256Sha256）——理由见 D10。

## 2. 设计决策

### D1 引 Eclipse Milo，不自写协议栈

OPC-UA 是二进制 + SecureChannel + Session 的规范，上千页，自写不现实（对比 Modbus：7 字节头 + 数据，200 行可自写）。

- `org.eclipse.milo:sdk-client:0.6.14`（compile，仅 `yichen-mes-collector`）
- `org.eclipse.milo:sdk-server:0.6.14`（test，起嵌入式 Server）
- 版本在父 POM `dependencyManagement` 统一，模块只写 `groupId/artifactId`

**离线构建风险已排除**：本机 Maven 长期用 `-o`，已执行 `dependency:get` 把两个 jar 及其传递依赖拉进本地仓库并验证成功（`~/.m2/repository/org/eclipse/milo/` 下已有 `sdk-client`、`sdk-core`、`stack-client`、`stack-core`、`opc-ua-sdk`、`opc-ua-stack`）。`sdk-server` 在实现第一步同样先 `dependency:get` 验证。

### D2 连接按「通道」复用，不按「点位」

新增 `OpcUaConnectionPool`：

```
entry(channelId) = { OpcUaClient client, configKey, lastUsedAt }
```

- **acquire**：`configKey`（endpoint + 凭据摘要 + timeout）没变 → 复用；变了 → 关旧建新。
- **invalidate**：整通道读失败时关闭并移除，下次 poll 自动重建（自愈）。
- **空闲回收**：poll 时顺手清掉 `lastUsedAt` 超过 10 分钟且本轮没扫到的连接（通道被停用/删除后不长期占设备会话）。
- `@PreDestroy` 关闭全部；通道删除（`removeChannel`）、改为 `PAUSED`（`changeStatus`）时立即 invalidate。

为什么按通道：一个 endpoint 下几十个点位，**一次 `readValues` 批量读完全部点位**，一次往返；按点位建会话会把 PLC 的 session 数打满（西门子 S7-1500 默认最大 32 个）。

### D3 会话超时与「本 poll 内一次自愈重试」

- `sessionTimeout = max(60000, pollIntervalMs × 3)` 毫秒（默认 5s 轮询即 60s）。
- read 抛 `BadSessionClosed / BadNotConnected / IOException / TimeoutException` 时：invalidate → 重建 → **本 poll 内重试一次**；再失败才 `markChannel` 失败。
- 理由：现场交换机抖动踢会话很常见，重试一次能消掉绝大部分抖动，不必让运维看到 FAULT 就去重启。

### D4 地址就是 NodeId，保存前 `NodeId.parse` 校验

支持三种写法：`ns=2;s=Channel1.Device1.Tag`、`ns=2;i=1001`、`i=85`（ns=0）。

保存点位时 `NodeId.parse(address)`，抛异常 → `10001 OPC-UA 节点地址无效：<address>`。前端 placeholder 随协议切换，Modbus 保持 `HOLDING:100` 原样。

**地址归一化必须按协议分支**：M33 的 `applyPoint` 把地址 `toUpperCase().replace(" ","")`——Modbus 寄存器地址无所谓，但 OPC-UA 的 NodeId **大小写敏感**（`s=Device1.Tag` ≠ `s=device1.tag`），跟着大写化会直接读不到。规则：`MODBUS_TCP` 保留原归一化；`OPC_UA` 只 `trim()`，一处不改大小写。

### D5 类型以 Variant 为准，`dataType` 在 OPC-UA 下不参与解码

| Variant 类型 | 转换 |
|---|---|
| Boolean | 1 / 0（配合 `stateMap`，如 `1=RUNNING,0=DOWN` 或 `0=RUNNING,1=DOWN`，**由用户按现场语义配，不猜**） |
| SByte/Byte/Int16/UInt16/Int32/UInt32/Int64/UInt64 | BigDecimal |
| Float/Double | `BigDecimal.valueOf`；NaN/Infinity → 该点缺席并记 `last_error` |
| String | 尝试 `new BigDecimal(trim())`，失败记 `last_error`（部分老 PLC 用字符串点位） |
| LocalizedText/DateTime/ByteString/数组/ExtensionObject | 不支持，记 `last_error` |

理由：让运维在页面填一次「数据类型」再和 PLC 侧类型对齐，是最常见的配错点；Variant 自带类型就不该再让人填。`data_type` 字段在 OPC-UA 下不校验、不参与解码（前端显示「自动识别」）。

### D6 质量位不是 Good 就当「没读到」

`DataValue.getStatusCode().isGood()` 为假 → 不进返回值 Map，逐点 `PointReading.fail(statusCode)`。
与 M33 三条不变量一致：**读不到不写 0**；状态类点位读失败不改设备状态（M33 D11）。

### D7 单点失败不升通道失败，通道失败才升

- 单点坏 NodeId / 类型不支持 → `dev_point.last_error`，通道仍 `ACTIVE`。
- 连接/握手/整批读抛异常（重试后仍失败）→ `markChannel` `fail_count+1`，到 `max_fail` 置 `FAULT`，成功一次清零 + `last_ok_at`。

与 Modbus 客户端同一口径，前端「健康度」列不需要新增语义。

### D8 凭据走既有 `config_enc`（零迁移）

- `ChannelRequest.config` = 可选 JSON 明文：`{"user":"ops","password":"******"}`；留空 = 匿名访问。
- 保存：`SecretCipher.encrypt(json)` → `dev_channel.config_enc`；`ChannelView.hasConfig` 只回「配了没有」，**任何接口都不回显凭据**。
- 编辑时 `config` 留空 = **不改**（与 M33 写入逻辑一致）。
- `ChannelConfig` record 增加 `secret` 字段（解密后的 JSON；Modbus/SIM 忽略）。

### D9 端口、endpoint 与 host 写法

- `host` 必填，且**不得含 `://`**（含则 `10001`，提示只填 IP/域名）。
- `port` 默认 **4840**（Modbus 仍 502），范围 1..65535。
- endpoint = `opc.tcp://{host}:{port}`，host 里允许带一段 path（`10.0.0.5/plant1` → `opc.tcp://10.0.0.5:4840/plant1`），现场偶见；不为此单独加字段。
- `unitId` 对 OPC-UA 无意义：前端在 OPC_UA 下隐藏该输入，后端忽略。

### D10 只做 `None` 安全策略 + 可选用户名

- `SecurityPolicy.None` + `MessageSecurityMode.None`，`Anonymous` 或 `UserName` 身份。
- 不做证书信任链、不做 `Basic256Sha256/Basic256/Aes*`、不做 ECC。
- 理由：中小制造现场 PLC 在车间 VLAN 内，None 是绝大多数现网配置；上安全策略要配套证书分发、轮换、吊销，是网关产品的职责。
- 文档与页面都要写明：**跨网段/公网必须走 VPN，不要用 None 直连**（与 M33「SIM 协议要双重标记」同一原则：能力边界要写在用户看得见的地方）。

### D11 前端只加「协议 = OPC_UA」一条分支

- 通道弹窗：协议选 `OPC_UA` → 端口默认 4840、host placeholder `10.0.0.5`、显示「访问凭据（JSON，可选）」textarea（编辑时 `hasConfig` 显示「已配置，留空不改」）、隐藏「从站号」；协议为 `OPC_UA` 时在弹窗底部显示一行灰字提示「仅支持 SecurityPolicy.None，跨网段请走 VPN」。
- 点位弹窗：`OPC_UA` 下地址 placeholder `ns=2;s=Device1.Tag`、数据类型下拉显示「自动识别（按 Variant）」且不参与校验、隐藏「低字在前」与寄存器类型提示。
- 「测试连接」「立即采集」原样复用（`probe` 已逐点返回结果）。

### D12 测试用嵌入式 OPC-UA Server，不用假客户端

`sdk-server` 起一个真 Server（`127.0.0.1` + 系统分配端口），预置节点：`ns=2;s=Count`（UInt32 累计）、`ns=2;s=Scrap`（UInt32）、`ns=2;s=Run`（Boolean）、`ns=2;s=Temp`（Float）。

测试走「真 Server → 真客户端 → 通道/点位 → poll → 库内信号」整链路，与 M33「自写最小 Modbus 从站」同一口径：**不 mock 协议层**。

- 证书：Server 用 Milo 自签证书，证书目录落 `target/opcua-test-certs`，测试结束不清理（在 target 内，不污染仓库）。
- 端口：`bindPort=0` 由系统分配，启动后读实际端口。
- **退路**：若 0.6.14 的证书管理 API 在嵌入式场景不可用（实现第一步验证），改为测试里连「手工起的本地 Server」并在交付记录写明；不因此放弃自动化用例。

### D13 轮询、语义、幂等一行不改

`CollectorPollServiceImpl`（`nextQty` / `mapState` / `signalId`）、`CollectorPollJob`、`CollectorChannelServiceImpl` 的语义部分**不动**：协议客户端只负责「读到原始值」，DELTA 基线、LEVEL 边沿、状态两次确认全在 M33 的服务层，已经与协议解耦。本轮对它们的改动只有两处：`ChannelConfig` 加 `secret`、通道校验按协议分支。

### D14 不做「点位级采样周期」

点位级周期属于网关功能。MES 只需要「按通道一个间隔」；真要分组，就建两条通道指向同一 Server。

## 3. 迁移

原计划「零迁移」，实测需要两个（都不新增表、不新增权限种子）：

| 版本 | 内容 | 为什么非改不可 |
|---|---|---|
| V43 | `dev_point.address` 64 → `VARCHAR(255)` | OPC-UA 地址是 NodeId（`ns=2;s=Line1.Cell3.Tag0101`），40~80 字符很常见，V42 的 64 位装不下；`uk_dev_point_addr` 随类型自动重建 |
| V44 | `dev_channel.unit_id` **去掉 `DEFAULT 1`** | 服务层对 OPC-UA 显式写 `NULL`，但列默认值会把 NULL 悄悄覆盖成 1（真机验收抓到：界面显示「无站号」、库里是 1）。去掉默认值后 Modbus/SIM 由服务层显式写 1，OPC-UA 才真正存 NULL |

## 4. 接口

无新增端点，沿用 M33：

| 端点 | 本轮变化 |
|---|---|
| `GET /api/v1/collector/channels` | 无（`hasConfig` 已能表达「配了凭据」） |
| `POST/PUT /channels` | `protocol` 接受 `OPC_UA`；`config` 存凭据 JSON；`unitId` 忽略 |
| `POST /channels/{id}/test` | 返回逐点结果，OPC-UA 走同一 `probe` |
| `POST /channels/{id}/poll` | 无 |
| `POST/PUT /points` | `address` 按 `NodeId.parse` 校验；`dataType/littleWord` 忽略 |

## 5. 前端

| 文件 | 改动 |
|---|---|
| `yichen-mes-ui/src/views/collector/ChannelPanel.vue` | 协议下拉加 `OPC_UA`；按协议切换端口默认值、host placeholder、隐藏从站号、凭据 textarea、None 策略提示；点位弹窗按协议切地址提示、数据类型「自动识别」、隐藏低字在前 |

`api/collector.ts` 不改（`config` 字段已透传）。

## 6. 测试（`OpcUaPollTest`，预计 10 例）

| # | 用例 | 断言 |
|---|---|---|
| 1 | `readUInt32AndFloat` | 直连协议层：`ns=2;s=Count`=42、`Temp`=12.5 |
| 2 | `readBooleanAsOneZero` | Boolean `true` → 1、`false` → 0 |
| 3 | `badNodeMissingNotZero` | 坏 NodeId 不在返回 Map 内（不是 0），点位 `last_error` 有值 |
| 4 | `badQualityMissing` | 写入 Bad 质量值 → 该点缺席 |
| 5 | `fullChainCountsToSignal` | 通道+点位 → poll → `dev_signal` 落 COUNT 信号、`dev_counter` 累加 |
| 6 | `stateBooleanMapsToRunning` | STATE 点位 Boolean + `stateMap` → `base_equipment.status` 与 `dev_state_span` 正确 |
| 7 | `serverDownMarksChannelFault` | 停 Server → 两次 poll → `fail_count` 累加；到 `max_fail` → `FAULT` |
| 8 | `reconnectAfterServerRestart` | Server 重启 → 下次 poll 成功、`fail_count` 清零（连接池自愈） |
| 9 | `secondPollReusesSession` | 连续两次 poll 同一通道，clients 只创建一次（池 size=1） |
| 10 | `rejectsInvalidConfig` | 保存 `address=HOLDING:0`、host 带 `opc.tcp://`、凭据不是 JSON、用户名口令不成对 → 全 `10001`；合法请求端口默认 4840、`unitId=null`、`hasConfig=false` |
| 11 | `opcUaUnitIdIsNullInDatabase` | 直接查库断言 `unit_id IS NULL`（V44 前后差别的守卫）；Modbus 通道仍是 1 |
| 12 | `clearCredentialsWithEmptyJson` | 配凭据 → `hasConfig=true`；`config="{}"` → `hasConfig=false` 且 `config_enc` 为空 |

测试基类沿用 M33（Testcontainers PostgreSQL 18 + Flyway），`application-test.yml` 的 `poll-*` 已是 1 小时，不会被定时任务干扰。

## 7. 自审

**Q1 连接池以 `channelId` 为 key，通道参数改了怎么办？**
`configKey`（endpoint + 凭据摘要 + timeout）参与比较，变了就关旧建新，不会拿旧连接读新地址。

**Q2 两个 MES 实例同时轮询同一通道？**
当前部署是单实例（`deploy.sh` 单后端容器）。多实例需要分布式锁，M33 的轮询本身也没有，属既有边界，本轮不引入；在「已知限制」记录：**多实例部署前必须先给轮询加锁**。

**Q3 凭据明文要过 HTTP？**
与 M33 的 `device secret` 同路径：仅保存时在请求体里传一次、后端立即加密存库，接口不回显。传输安全由部署层负责（HTTPS/内网），与既有约定一致。

**Q4 连接池并发（定时任务 + 「立即采集」同时触发）？**
`OpcUaClient` 线程安全；池用 `ConcurrentHashMap.compute` 原子地取/建/换；`invalidate` 用 `compute` 摘除后 close，重复 close 是幂等的。

**Q5 部分点成功、部分点失败时 `read` 返回什么？**
Map 只含成功点；失败点逐条写 `PointReading.fail` 的路径（`probe`）或 `dev_point.last_error`（轮询）。通道不升级失败（D7）。

**Q6 通道删除/停用时连接会漏吗？**
`removeChannel`、`changeStatus` 里显式 `invalidate(channelId)`；另有空闲 10 分钟回收与 `@PreDestroy` 兜底。

**Q7 OPC-UA 客户端「连上了但读超时」算通道失败吗？**
算。重试一次仍超时 → 通道失败。理由：超时通常是网络/设备负载问题，与「点位不存在」性质不同。

**Q8 `probe` 在 OPC-UA 下要区分「连不上」与「连上但点位错」吗？**
要。连不上 → 所有点 `fail(连接失败: …)`；连上但某点错 → 该点 `fail(原因)`，其它点 `ok(值)`。与 Modbus `probe` 完全同构，前端结果弹窗不用改。

**Q9 UInt64 超 `BigDecimal` 精度？**
`BigDecimal` 任意精度，`UInteger`/`ULong` 用 `BigInteger` 转 `BigDecimal` 直接构造，不经过 `double`。

**Q10 `dataType` 传了但协议是 OPC_UA，校验会拒吗？**
不会。OPC-UA 下跳过 `dataType` 必填校验与 `littleWord` 校验；Modbus 保持原校验。

**Q11 增加 OPC-UA 会不会让 `collector` 模块变重、启动变慢？**
Milo 只在首次建连接时初始化其 Stack（Netty），Spring 启动不碰；`OpcUaProtocolClient` 是懒加载的普通 Bean。启动时间影响在毫秒级。

**Q12 现场 Server 只给匿名、但用户填了用户名？**
按填的走；认证失败 → `last_error` 带 `BadUserAccessDenied` 原文，前端「测试连接」能直接看到。不做自动降级（降级会掩盖配置错误）。

**Q13 会话超时设 60s，但通道 `poll_interval=300s`？**
`sessionTimeout = max(60000, pollInterval×3)`，300s 通道 → 900s，够覆盖 2 个周期；若设备强制更短，仍会因为 `BadSessionClosed` 触发「重建 + 重试一次」，不影响出数。

**Q14 前端「健康度」列会不会因为 OPC-UA 增加新状态？**
不会，仍是 `ACTIVE/PAUSED/FAULT` 三态，语义不变。

## 8. 明确不做（M34）

- 订阅/事件驱动（`Subscription`、`MonitoredItem`、`EventFilter`）
- 节点浏览（`Browse`）与节点树 UI、节点搜索
- 写节点（`Write`）、方法调用（`CallMethod`）
- 安全策略 `Basic256Sha256` 等与证书信任链管理、证书轮换
- 历史数据读取（`HistoryRead`）
- 单通道多 endpoint 故障转移
- 点位级采样周期、相位/批量分组
- OPC-UA Server 模式（MES 对外提供 UA 服务）
- MQTT/OPC-DA/S7/MC/FINS 等其它协议（后续按现场需要再加 `CollectorProtocolClient` Bean）

## 9. 交付记录

### 9.1 落地清单

| 层 | 文件 | 说明 |
|---|---|---|
| 依赖 | 父 `pom.xml`、`yichen-mes-collector/pom.xml`、`yichen-mes-admin/pom.xml` | `milo.version=0.6.14`；collector 引 `sdk-client`（compile），admin 引 `sdk-server` + `jaxb-api`（test） |
| 迁移 | `V43__opcua_point_address.sql`、`V44__channel_unit_id_no_default.sql` | 见 §3 |
| 协议层 | `poll/OpcUaConnectionPool.java`（新） | 按 `channelId` 复用 `OpcUaClient`；配置变/失败即重建；空闲 10 分钟回收；`@PreDestroy` 全关 |
| 协议层 | `poll/OpcUaProtocolClient.java`（新） | `Read` 批量读、`probe` 逐点单读；首次失败 `invalidate` 后本 poll 内重试一次；Variant→BigDecimal |
| 协议层 | `poll/ChannelConfig.java` | record 加 `channelId`、`secret`（凭据解密后传入） |
| 服务 | `service/impl/CollectorChannelServiceImpl.java` | 按协议分支（host/port/unitId/凭据校验）；`OPC_UA` 地址只 trim 不大写；`littleWord` 强制 false；`"{}"` 清凭据 |
| 服务 | `service/impl/CollectorPollServiceImpl.java` | 解密 `config_enc` 构造 `ChannelConfig`（失败记 warn 用匿名） |
| 任务 | `job/CollectorPollJob.java` | 每轮结束回收空闲连接 |
| 前端 | `views/collector/ChannelPanel.vue` | 协议下拉、端口默认、隐藏站号、None 策略提示、凭据「已配置/清空」、NodeId 地址提示、隐藏字序 |
| 测试 | `support/OpcUaTestServer.java`（新） | 真 Milo `OpcUaServer` + 自签证书 + `UaNodeManager` + `AddressSpaceFragment`（带 filter） |
| 测试 | `OpcUaPollTest.java`（新，12 例） | 见 §6 |

### 9.2 测试结果

`OpcUaPollTest` **12 例全绿**（`Tests run: 12, Failures: 0, Errors: 0`）；全量回归 **483 例**，首轮只有 `CollectorPollTest` 8 例因上述端口 NPE 报错，修复后 `CollectorPollTest 11 + OpcUaPollTest 12 = 23` 复跑全绿。

### 9.3 真机验收（独立 Milo Server + 真实客户端）

用 `OpcUaTestServerMain`（独立进程，`opc.tcp://127.0.0.1:4841`，`ns=2`，节点 `MES.Count`(UInt32 每秒+3) / `MES.Scrap`(UInt32) / `MES.Run`(Boolean) / `MES.Temp`(Float)）跑通 32 项断言：

| # | 验的什么 | 结果 |
|---|---|---|
| 1 | 建 OPC-UA 通道：`hasConfig=false`、`pointCount=0` | 通过 |
| 2 | host 带 `opc.tcp://` → `10001` | 通过 |
| 3 | 建 3 个点位（COUNT/SCRAP/STATE） | 通过 |
| 4 | 测试连接：Count≥1000、Run=1、Scrap 有值、无错误 | 通过 |
| 5 | 坏地址 `ns=2;s=NoSuchTag` 只坏自己，同批其它点照常读到 | 通过 |
| 6 | 两次采集（间隔 14s）→ 工序任务 `qualified_qty`、`scrap_qty` 都涨（批量 2 立即冲账） | 通过 |
| 7 | `dev_signal` 落 COUNT、`dev_state_span` 最新态 RUNNING、通道行 `OPC_UA\|4841\|ACTIVE\|NULL` 站号 | 通过 |
| 8 | 凭据加密存储：`config_enc` 非空且不含明文、列表 `hasConfig=true` | 通过 |
| 9 | 凭据不成对（只有 user）→ `10001` | 通过 |
| 10 | `config="{}"` → `config_enc` 清空、`hasConfig=false`、probe 恢复 ok | 通过 |
| 11 | 停 Server → poll 失败、`fail_count=1`（未到 `max_fail` 仍 ACTIVE） | 通过 |
| 12 | 重启 Server → poll 成功、`fail_count` 归零（连接池自愈） | 通过 |

**真机额外观察**：Server 重启后计数器从 1000 重新计时（值回退），DELTA 语义按「清零按当前值计」处理，**没有产生负数或巨额报工**（M33 `cur<last` 规则在 OPC-UA 上同样成立，因为轮询层一行没改）。

### 9.4 浏览器回归（`yichen-drama/e2e/mes34-opcua.mjs`，26 项）

覆盖：侧栏入口、通道页 OPC-UA 说明、协议下拉、**端口自动 4840**、隐藏站号、SecurityPolicy.None 提示、host 提示「不要带 opc.tcp://」、地址列 `opc.tcp://127.0.0.1:4841`、点位抽屉 NodeId 提示、地址 placeholder `ns=2;s=…`、数据类型 Variant 说明、隐藏「字序」、绑定设备、测试连接读到真 Server（`读取成功（1 个点位）`）、立即采集写入信号、凭据「已配置」标记 → 「当前已配置」+「清空凭据」→ 清空后标记消失、删点位/删通道。**26 通过 / 0 失败**，无 JS 报错、无接口 code≠0。

### 9.5 真机抓到的缺口与修正

1. **`unit_id` 被列默认值改成 1**（§3 V44）：视图显示 null、库里是 1，`updateById` 看不出来。→ 新增 `opcUaUnitIdIsNullInDatabase` 直接查库断言。
2. **凭据无法清除**：`config` 留空只表示「不修改」，配错的凭据改不回匿名。→ 约定 `"{}"` 表示清除（`updateById` 跳 null，用 `lambdaUpdate().set(config_enc, null)` 显式落地，同时补 `updated_time`），前端加「清空凭据」按钮。
3. **Java 17 缺 JAXB**：Milo 生成自签证书走 `javax.xml.bind.DatatypeConverter`，测试 9/10 例 `NoClassDefFound`。→ admin 加 `javax.xml.bind:jaxb-api:2.3.1`（test）。生产客户端连 None 端点不生成证书，不需要。
4. **嵌套三元把 SIM 的端口算成 NPE**（全量回归才抓到）：`modbus ? 502 : (opcUa ? 4840 : null)` 在 SIM 下内层为 `null`，外层 `int : Integer` 拆箱直接 `NullPointerException`——`OpcUaPollTest` 12 例全绿完全覆盖不到这条分支，`CollectorPollTest` 8 例集体挂。改成两句 `if (port == null && modbus/opcUa)` 赋值。**教训：新增协议分支时，要回头跑「另外两个协议」的既有测试类**
5. **裸 `NodeManager` 不参与读路由**：`AddressSpaceManager.register(NodeManager)` 只登记、不分发，服务端对所有读返回 `Bad_NodeIdUnknown`。→ 测试 Server 改用 `UaNodeManager` + `ManagedAddressSpaceFragment`（`SimpleAddressSpaceFilter.create(nm::containsNode)`）：**读请求按 fragment 的 filter 路由，不给 filter 就永远读不到**。

### 9.6 已知限制（本轮不做）

订阅/事件、Browse 节点树、写节点、证书与 `Basic256Sha256`、`HistoryRead`、多 endpoint 冗余、点位级采样周期、UA Server 模式（MES 当服务端），以及 MQTT/OPC-DA/S7/MC/FINS 协议。
