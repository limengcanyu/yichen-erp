# Copilot 项目指令

开始任何开发前，先完整阅读并遵守仓库根目录的 `AGENTS.md`——它是本项目的 AI 开发指南，包含：项目定位（易宸 ERP）、技术栈（Spring Boot 3.2.5 / MyBatis-Plus 3.5.5 / PostgreSQL 18 / Vue 3）、模块结构与依赖方向、代码规范（Result 统一响应、ErrorCode 分段、BaseEntity 约定）、多租户规则、已知踩坑（Lombok 1.18.38、-parameters、POSTGRE_SQL 枚举等）、当前进度与下一步计划。

铁律：模块化单体不做微服务；业务表多租户自动隔离勿手写 tenant_id；金额一律 BigDecimal 禁用 double；表结构变更只走 Flyway；改完代码必须运行 `mvn -q clean package` 和 `npm run build` 验证。
