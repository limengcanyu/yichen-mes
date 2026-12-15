# ADR 0001：技术栈与家族对齐

- 状态：已接受
- 日期：2026-12-04

## 背景

易宸家族已有 `yichen-erp`（Java 17 / Spring Boot 3.2.5 / MyBatis-Plus 3.5.5 / PostgreSQL / Redis 7 / Vue 3 + TS）与 `yichen-pay`。新项目 MES 需要选择技术栈。

## 决策

MES 与家族技术栈对齐：Java 17 + Spring Boot 3.2.x + MyBatis-Plus 3.5.5 + PostgreSQL 16 + Redis 7 + Vue 3 + TS。模块化单体，不做微服务。

## 理由

1. 开发者的认知成本最低，经验可直接复用；
2. 与 ERP 对接时，表结构、字段类型、分页/租户约定天然一致；
3. PostgreSQL 与 ERP 统一，便于未来可能的部署运维复用（虽不共享数据库）。

## 后果

- 正面：家族项目间切换成本低；踩坑经验可共享（如 MyBatis-Plus 3.5.5 不升级、Lombok 1.18.38+）；
- 负面：若未来家族统一改栈，MES 需跟随迁移。
