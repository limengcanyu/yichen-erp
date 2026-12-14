-- ============================================
-- V16: 开放平台写接口（MES 二期）幂等支撑
--      sys_open_idempotency 记录每次写请求的幂等键与结果，
--      与业务库存变动同事务，保证「重试不重复入库/出库」。
--      严格逐列对齐 BaseEntity 全套字段，避免乐观锁/审计字段遗漏。
--      scope 是应用数据（sys_open_app.scopes），无需新增 RBAC 权限码。
-- ============================================

CREATE TABLE sys_open_idempotency (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT NOT NULL,
    doc_no             VARCHAR(64),
    status             VARCHAR(16) DEFAULT 'PROCESSING',  -- PROCESSING / SUCCESS / FAILED
    version            INT DEFAULT 0,
    created_by         BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by         BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted            BOOLEAN DEFAULT FALSE,
    remark             VARCHAR(500),
    -- 业务字段
    app_key            VARCHAR(64)  NOT NULL,
    idem_key           VARCHAR(128) NOT NULL,
    api                VARCHAR(64)  NOT NULL,
    request_hash       VARCHAR(64)  NOT NULL,
    response_json      VARCHAR(2000)
);
-- 幂等唯一键：同一应用 + 同一业务幂等键只允许一条；软删除行不占唯一位
CREATE UNIQUE INDEX uk_open_idem ON sys_open_idempotency (app_key, idem_key) WHERE deleted = FALSE;
CREATE INDEX idx_open_idem_created ON sys_open_idempotency (tenant_id, created_time);
