-- ============================================
-- V19: 操作审计日志（写操作留痕）
-- 日志表不继承 BaseEntity：无更新、无逻辑删除、无乐观锁
-- ============================================

CREATE TABLE sys_oper_log (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    user_id BIGINT,
    username VARCHAR(64),
    module VARCHAR(32),
    action VARCHAR(16),
    http_method VARCHAR(8),
    uri VARCHAR(255),
    handler VARCHAR(128),
    request_params TEXT,
    result_code INT,
    success BOOLEAN DEFAULT TRUE,
    error_msg VARCHAR(1000),
    client_ip VARCHAR(64),
    user_agent VARCHAR(255),
    duration_ms INT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_oper_log_time ON sys_oper_log (tenant_id, created_time DESC);
CREATE INDEX idx_oper_log_user ON sys_oper_log (tenant_id, username);
CREATE INDEX idx_oper_log_module ON sys_oper_log (tenant_id, module);

COMMENT ON TABLE sys_oper_log IS '操作审计日志：控制器层切面自动记录写操作，密码类参数脱敏';
COMMENT ON COLUMN sys_oper_log.module IS 'URI 去掉 /api/v1 后的第一段；auth 归入 system';
COMMENT ON COLUMN sys_oper_log.handler IS 'Controller#method，精确定位入口';
COMMENT ON COLUMN sys_oper_log.request_params IS '请求参数 JSON，已脱敏 password/appSecret/secret/token/authorization，截断 2000 字符';

-- 系统管理下的「操作日志」菜单（115：V14 用到 111~113，V15 占用了 114）
-- 用 WHERE NOT EXISTS 保护：id / 权限码任一已存在都不再插入，避免重复迁移时主键冲突
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 115, 10, '操作日志', 'sys:operlog', 'MENU', '/system/oper-logs', 5
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 115 OR code = 'sys:operlog');

-- 角色-权限绑定主键在真实库里是雪花 ID，这里取当前最大值 +1，不假设号段
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_role_permission), 1, p.id
FROM sys_permission p
WHERE p.code = 'sys:operlog'
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id
  );
