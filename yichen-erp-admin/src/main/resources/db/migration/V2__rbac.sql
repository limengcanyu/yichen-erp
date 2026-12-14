-- ============================================
-- V2: RBAC 角色权限
-- sys_permission 为全局表（不参与租户隔离）
-- sys_user_role / sys_role_permission 为关联表（按 id 过滤即可）
-- ============================================

-- 权限/菜单表（全局共享）
CREATE TABLE sys_permission (
    id           BIGINT PRIMARY KEY,
    parent_id    BIGINT DEFAULT 0,
    name         VARCHAR(64) NOT NULL,
    code         VARCHAR(128) NOT NULL,
    type         VARCHAR(16) NOT NULL DEFAULT 'MENU',   -- MENU / BUTTON / API
    path         VARCHAR(128),
    sort_no      INT DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sys_permission_code ON sys_permission (code) WHERE deleted = FALSE;
COMMENT ON TABLE sys_permission IS '权限/菜单（全局）';

-- 用户-角色关联表
CREATE TABLE sys_user_role (
    id           BIGINT PRIMARY KEY,
    user_id      BIGINT NOT NULL,
    role_id      BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_user_role_user ON sys_user_role (user_id);
CREATE UNIQUE INDEX uk_user_role ON sys_user_role (user_id, role_id);
COMMENT ON TABLE sys_user_role IS '用户-角色关联';

-- 角色-权限关联表
CREATE TABLE sys_role_permission (
    id            BIGINT PRIMARY KEY,
    role_id       BIGINT NOT NULL,
    permission_id BIGINT NOT NULL,
    created_time  TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_role_perm_role ON sys_role_permission (role_id);
CREATE UNIQUE INDEX uk_role_perm ON sys_role_permission (role_id, permission_id);
COMMENT ON TABLE sys_role_permission IS '角色-权限关联';

-- sys_role 补齐 BaseEntity 的 doc_no 字段
ALTER TABLE sys_role ADD COLUMN doc_no VARCHAR(32);

-- 初始权限树
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no) VALUES
(10, 0,  '系统管理', 'sys:manage',     'MENU', '/system',        1),
(11, 10, '用户管理', 'sys:user',       'MENU', '/system/users',  1),
(12, 10, '角色管理', 'sys:role',       'MENU', '/system/roles',  2),
(13, 10, '组织架构', 'sys:org',        'MENU', '/system/orgs',   3),
(20, 0,  '业务管理', 'biz:manage',     'MENU', '/biz',           2),
(21, 20, '基础资料', 'biz:base',       'MENU', '/biz/base',      1),
(22, 20, '采购管理', 'biz:purchase',   'MENU', '/biz/purchase',  2),
(23, 20, '销售管理', 'biz:sales',      'MENU', '/biz/sales',     3),
(24, 20, '库存管理', 'biz:inventory',  'MENU', '/biz/inventory', 4),
(30, 0,  '财务报表', 'fin:manage',     'MENU', '/finance',       3);

-- 初始化租户 1 的超级管理员角色
INSERT INTO sys_role (id, tenant_id, name, code, status, remark)
VALUES (1, 1, '超级管理员', 'ADMIN', 'ENABLED', '拥有全部权限');

-- 超级管理员绑定全部权限
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT 1000 + p.id, 1, p.id FROM sys_permission p WHERE p.deleted = FALSE;
