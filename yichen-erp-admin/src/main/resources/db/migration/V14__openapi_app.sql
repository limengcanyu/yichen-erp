-- ============================================
-- V14: 开放平台应用凭据（MES 二期）
--      sys_open_app 为全局表（加入租户忽略清单），通过 tenant_id 指定应用归属租户。
--      app_secret 使用 AES-GCM 加密存储，创建/重置时仅返回一次明文。
-- ============================================

CREATE TABLE sys_open_app (
    id                 BIGINT PRIMARY KEY,
    tenant_id          BIGINT NOT NULL,
    doc_no             VARCHAR(32),
    name               VARCHAR(100) NOT NULL,
    app_key            VARCHAR(64) NOT NULL,
    app_secret_cipher  VARCHAR(500) NOT NULL,
    scopes             VARCHAR(500) NOT NULL DEFAULT '',
    last_access_time   TIMESTAMP,
    status             VARCHAR(16) DEFAULT 'ENABLED',   -- ENABLED / DISABLED
    version            INT DEFAULT 0,
    created_by         BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by         BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted            BOOLEAN DEFAULT FALSE,
    remark             VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sys_open_app_key ON sys_open_app (app_key) WHERE deleted = FALSE;
CREATE INDEX idx_sys_open_app_tenant ON sys_open_app (tenant_id, status);

-- 权限 ID 段 111-113，挂在平台管理（10）下
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(111, 10, '开放平台',   'openapi:app',        'MENU',   '/system/open-apps', 4),
(112, 10, '应用管理',   'openapi:app:manage', 'BUTTON', NULL,                1),
(113, 10, '重置应用密钥', 'openapi:app:reset',  'BUTTON', NULL,                2);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 10000 + p.id, 1, p.id
FROM sys_permission p
WHERE p.id BETWEEN 111 AND 113 AND p.deleted = FALSE
  AND NOT EXISTS (
    SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
