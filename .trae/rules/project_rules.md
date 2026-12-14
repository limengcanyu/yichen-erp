# Trae 项目规则

开始任何开发工作前，**先完整阅读仓库根目录的 `AGENTS.md`**——它包含本项目的全部 AI 开发约定：项目定位、技术栈、模块结构、代码规范、多租户规则、已知踩坑、当前进度与下一步计划。

摘要（详见 AGENTS.md）：
- 易宸 ERP：中小企业开源 ERP（进销存+财务），Spring Boot 3.2.5 + MyBatis-Plus 3.5.5 + PostgreSQL 18 + Vue 3
- 铁律：模块化单体；业务表自动多租户隔离（勿手写 tenant_id）；金额用 BigDecimal 禁用 double；表结构只走 Flyway
- 改完必须验证：后端 `mvn -q clean package`，前端 `npm run build`
- 新表需同步：Flyway 迁移脚本 + `yichen-erp-admin/src/test/resources/schema.sql`（H2 测试库）
