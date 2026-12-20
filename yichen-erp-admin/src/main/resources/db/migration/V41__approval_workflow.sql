-- ============================================
-- V41: 单据审批流（Flowable 执行引擎 + 自建规则层）
-- 设计见 docs/approval-workflow-design.md
--
-- 三张自建表分工：
--   sys_approval_rule  审批规则（单据类型 + 金额区间 + 优先级）
--   sys_approval_step  规则的步骤链（第几步由哪个角色审）
--   sys_approval_link  单据 ↔ Flowable 流程实例的桥（含提交时快照）
-- 实例、任务、历史、意见全部由 Flowable 的 ACT_* 表承载，不在这里建。
-- ============================================

-- ---------- 审批规则 ----------
CREATE TABLE sys_approval_rule (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',      -- ENABLED / DISABLED
    name         VARCHAR(64) NOT NULL,               -- 规则名，如「采购订单 ≥5 万」
    biz_type     VARCHAR(32) NOT NULL,               -- 见设计文档 §5.1
    source       VARCHAR(16) NOT NULL DEFAULT 'ALL', -- ALL / MANUAL / EXTERNAL
    min_amount   DECIMAL(18,4) NOT NULL DEFAULT 0,   -- 区间左闭
    max_amount   DECIMAL(18,4),                      -- 区间右开，NULL = 无上限
    priority     INT NOT NULL DEFAULT 100,           -- 数字小的优先
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
-- 唯一性必须用表达式索引：PG 里 NULL 互不相等，直接索引 max_amount 会让两条「无上限」规则同时存在，
-- 应用层的区间重叠校验形同虚设（设计文档 §4.1）。
CREATE UNIQUE INDEX uk_sys_approval_rule_scope
    ON sys_approval_rule (tenant_id, biz_type, source, min_amount,
                          COALESCE(max_amount, 999999999999.9999), priority)
    WHERE deleted = FALSE;
CREATE INDEX idx_sys_approval_rule_biz ON sys_approval_rule (tenant_id, biz_type, status);
COMMENT ON TABLE sys_approval_rule IS '审批规则：单据类型 + 来源 + 金额区间 → 步骤链';
COMMENT ON COLUMN sys_approval_rule.source IS 'ALL 全部 / MANUAL 仅人工建单 / EXTERNAL 仅 MES 推送单';
COMMENT ON COLUMN sys_approval_rule.max_amount IS '区间右开；NULL 表示无上限';

-- ---------- 规则步骤 ----------
CREATE TABLE sys_approval_step (
    id           BIGINT PRIMARY KEY,
    tenant_id    BIGINT NOT NULL DEFAULT 0,
    doc_no       VARCHAR(32),
    version      INT DEFAULT 0,
    status       VARCHAR(16) DEFAULT 'ENABLED',
    rule_id      BIGINT NOT NULL,
    step_no      INT NOT NULL,                       -- 1..5
    step_name    VARCHAR(64) NOT NULL,               -- 如「部门主管审批」
    role_id      BIGINT NOT NULL,                    -- sys_role.id
    created_by   BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by   BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted      BOOLEAN DEFAULT FALSE,
    remark       VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sys_approval_step_no ON sys_approval_step (rule_id, step_no) WHERE deleted = FALSE;
CREATE INDEX idx_sys_approval_step_rule ON sys_approval_step (rule_id);
COMMENT ON TABLE sys_approval_step IS '审批规则的步骤链（线性，最多 5 步）';

-- ---------- 单据 ↔ 流程实例 ----------
CREATE TABLE sys_approval_link (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT NOT NULL DEFAULT 0,
    doc_no              VARCHAR(32),                 -- 被审单据号（待办列表免回查单据表）
    version             INT DEFAULT 0,
    status              VARCHAR(16) DEFAULT 'RUNNING', -- RUNNING / APPROVED / REJECTED / CANCELLED
    biz_type            VARCHAR(32) NOT NULL,
    biz_id              BIGINT NOT NULL,
    process_instance_id VARCHAR(64) NOT NULL,        -- Flowable ACT_RU_EXECUTION.PROC_INST_ID_
    definition_key      VARCHAR(128) NOT NULL,       -- 部署时用的流程定义 key（含步骤链签名）
    rule_id             BIGINT,
    rule_name           VARCHAR(64),                 -- 规则名快照（规则改名/删除后历史仍可读）
    total_steps         INT NOT NULL DEFAULT 1,
    current_step        INT NOT NULL DEFAULT 1,      -- 冗余：列表页一次查 50 行不必逐行查 Flowable
    amount              DECIMAL(18,4) DEFAULT 0,     -- 提交时金额快照
    source              VARCHAR(16),                 -- MANUAL / EXTERNAL
    submitter_id        BIGINT,
    submitter_name      VARCHAR(64),                 -- 名称快照（用户改名后仍可读）
    end_time            TIMESTAMP,
    created_by          BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN DEFAULT FALSE,
    remark              VARCHAR(500)
);
-- 一张单同时只能有一个在途流程。Flowable 保证不了这条（它不知道哪个业务单已开始审批，
-- businessKey 上的查询在并发下两个请求会同时通过检查），落成唯一索引兜住（设计文档 §4.1）。
CREATE UNIQUE INDEX uk_sys_approval_link_running
    ON sys_approval_link (tenant_id, biz_type, biz_id)
    WHERE status = 'RUNNING' AND deleted = FALSE;
CREATE INDEX idx_sys_approval_link_biz ON sys_approval_link (tenant_id, biz_type, biz_id);
CREATE INDEX idx_sys_approval_link_pi ON sys_approval_link (process_instance_id);
COMMENT ON TABLE sys_approval_link IS '单据与 Flowable 流程实例的关联（含提交时快照）';
COMMENT ON COLUMN sys_approval_link.current_step IS '冗余的当前步号，列表页批量展示用';

-- ---------- 权限与菜单 ----------
-- id 129：写迁移前已查真库 select max(id) from sys_permission = 128（踩坑：V19 曾撞重复主键）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT 129, 10, '审批规则', 'sys:approval', 'MENU', '/system/approval-rules', 6
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE id = 129 OR code = 'sys:approval');

-- 内置 ADMIN 角色自动获得新权限（sys_role_permission.id 是雪花量级，按现有 max 递增）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + p.id, 1, p.id
FROM sys_permission p
WHERE p.code = 'sys:approval'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
