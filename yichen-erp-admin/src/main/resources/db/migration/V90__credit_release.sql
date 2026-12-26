-- ============================================
-- V90: 客户信用放行（M103）
--
-- 见 docs/credit-release-design.md。
-- 形状：一张放行单 = 一个客户 + 一张销售订单（D1/R1），审批通过且未过期才生效，
--       命中后只跳过「额度超限」这一条，逾期阈值仍然生效（R2/D2）。
--
-- 为什么单独建表而不是给客户加「临时额度」列：
--   客户级字段没有对象、没有到期、没有责任人，等于把额度闸改成开关；
--   放行单钉死在一张订单上，过期即失效，审批人可查（设计 §1）。
--
-- 唯一索引刻意是「部分唯一」：同一订单同一时刻只能有一张 SUBMITTED/APPROVED 的放行单
-- （先查后插挡不住并发，坑 25）。DRAFT 不进索引——草稿是私人草稿，不该互相挡。
-- 过期不落 EXPIRED 状态（那要定时任务，且与读时判定必然出现一天的口径差），
-- 所以「过期后重建」由写路径自动关闭旧单解决（设计 Q5 附）。
--
-- 号段：权限不写死 id，逐条 INSERT + (MAX(id)+1) 动态取（坑 48 / 坑 56）。
-- ============================================

CREATE TABLE sal_credit_release (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT        NOT NULL,
    doc_no          VARCHAR(32)   NOT NULL,
    status          VARCHAR(16)   NOT NULL DEFAULT 'DRAFT',
    customer_id     BIGINT        NOT NULL,
    order_id        BIGINT        NOT NULL,
    order_doc_no    VARCHAR(32)   NOT NULL,
    -- 四个金额都是「建单当时的快照」，用于让审批人看清为什么批（设计 §4）
    release_amount  DECIMAL(18, 4) NOT NULL DEFAULT 0,
    order_amount    DECIMAL(18, 4) NOT NULL DEFAULT 0,
    exposure_amount DECIMAL(18, 4) NOT NULL DEFAULT 0,
    limit_amount    DECIMAL(18, 4) NOT NULL DEFAULT 0,
    reason          VARCHAR(200)  NOT NULL,
    valid_until     DATE          NOT NULL,
    approved_at     TIMESTAMP,
    closed_at       TIMESTAMP,
    close_reason    VARCHAR(200),
    -- 通用列（坑 15：继承 BaseEntity 的表必须先对一遍 DDL 列）
    remark          VARCHAR(255),
    version         INTEGER       NOT NULL DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP,
    deleted         BOOLEAN       NOT NULL DEFAULT FALSE
);

COMMENT ON TABLE sal_credit_release IS '客户信用放行单（M103）：一客户 + 一张销售订单，审批通过且未过期时豁免「额度超限」拦截';
COMMENT ON COLUMN sal_credit_release.status IS 'DRAFT 草稿 / SUBMITTED 待审批 / APPROVED 已批准（生效） / REJECTED 已驳回 / CLOSED 已撤销或已被新单替代';
COMMENT ON COLUMN sal_credit_release.release_amount IS '建单时「超出额度」的快照（不实时重算，见设计 §5④）';
COMMENT ON COLUMN sal_credit_release.valid_until IS '生效截止日（含当天）：读时判定，过期不落库状态';
COMMENT ON COLUMN sal_credit_release.order_doc_no IS '来源销售订单号冗余：列表与详情不必回查订单表';

CREATE UNIQUE INDEX uk_sal_credit_release_doc_no ON sal_credit_release (tenant_id, doc_no);
-- 部分唯一：一单一张在途或生效（DRAFT 不占位，过期单由写路径自动关闭）
CREATE UNIQUE INDEX uk_sal_credit_release_active ON sal_credit_release (tenant_id, order_id)
    WHERE deleted = FALSE AND status IN ('SUBMITTED', 'APPROVED');
CREATE INDEX idx_sal_credit_release_order ON sal_credit_release (tenant_id, order_id, valid_until);
CREATE INDEX idx_sal_credit_release_customer ON sal_credit_release (tenant_id, customer_id);

-- 权限：210 / 211 / 212（当前 max(id)=209，动态取号）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '信用放行', 'sales:credit-release', 'MENU', '/sales/credit-release', 71
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:credit-release' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '信用放行建单', 'sales:credit-release:manage', 'BUTTON', NULL, 72
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:credit-release:manage' AND deleted = FALSE);

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 0,
       '信用放行审批', 'sales:credit-release:audit', 'BUTTON', NULL, 73
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:credit-release:audit' AND deleted = FALSE);

INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE
  AND p.code IN ('sales:credit-release', 'sales:credit-release:manage', 'sales:credit-release:audit')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
