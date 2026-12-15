# CLAUDE.md

本项目的 AI 开发完整指南见 [`AGENTS.md`](AGENTS.md)，开发前请完整阅读。

核心约定速览：模块化单体；多租户 `tenant_id` 由拦截器自动处理；金额 `BigDecimal`；表结构变更只走 Flyway 并同步测试 schema；状态迁移以代码白名单为准；跨系统集成走 Outbox。

端口：后端 18081 / PG 15433 / Redis 16380 / 前端 5174。
