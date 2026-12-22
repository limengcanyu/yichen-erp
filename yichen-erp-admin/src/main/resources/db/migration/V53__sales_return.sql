-- M44 销售退货单：单据、退回批次成本来源、权限
-- 设计见 docs/sales-return-design.md

-- 1. 销售退货单头（表名对齐既有 sales_* 前缀）
CREATE TABLE sales_return (
    id               BIGINT PRIMARY KEY,
    tenant_id        BIGINT NOT NULL DEFAULT 0,
    doc_no           VARCHAR(32),
    status           VARCHAR(16) DEFAULT 'DRAFT',  -- DRAFT / SUBMITTED / APPROVED / REJECTED / CLOSED
    customer_id      BIGINT NOT NULL,              -- 一张退货单只有一个客户
    warehouse_id     BIGINT NOT NULL,              -- 必须等于来源出库单的仓（审核时校验）
    delivery_id      BIGINT NOT NULL,              -- 来源销售出库单（一张退货单只挂一张出库单）
    delivery_doc_no  VARCHAR(32),                  -- 冗余单号，列表不 join
    return_date      DATE NOT NULL,
    return_reason    VARCHAR(32),                  -- QUALITY / WRONG_ITEM / OVER_DELIVERY / PRICE / OTHER
    total_qty        DECIMAL(18,4) DEFAULT 0,
    total_amount     DECIMAL(18,4) DEFAULT 0,      -- 售价口径（冲应收/冲收入）
    total_cost       DECIMAL(18,4) DEFAULT 0,      -- 成本口径（回冲 6401），与售价分开记
    auditor_id       BIGINT,
    audit_time       TIMESTAMP,
    reject_reason    VARCHAR(500),
    version          INT DEFAULT 0,
    created_by       BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by       BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted          BOOLEAN DEFAULT FALSE,
    remark           VARCHAR(500)
);
CREATE UNIQUE INDEX uk_sales_return_doc_no ON sales_return (tenant_id, doc_no) WHERE deleted = FALSE;
CREATE INDEX idx_sales_return_customer ON sales_return (customer_id);
CREATE INDEX idx_sales_return_delivery ON sales_return (delivery_id);
CREATE INDEX idx_sales_return_status ON sales_return (tenant_id, status);
COMMENT ON TABLE sales_return IS '销售退货单头（M44）：引用原出库行、按原售价冲应收、按原成本回冲存货';

-- 2. 销售退货单行：必须引用原出库行
CREATE TABLE sales_return_item (
    id               BIGINT PRIMARY KEY,
    tenant_id        BIGINT NOT NULL DEFAULT 0,
    doc_no           VARCHAR(32),
    version          INT DEFAULT 0,
    return_id        BIGINT NOT NULL,
    delivery_item_id BIGINT NOT NULL,              -- 来源出库行（必填，售价与批次从它继承）
    delivery_id      BIGINT NOT NULL,              -- 来源出库单（冗余：应收冲减要用）
    order_item_id    BIGINT,                       -- 可空：无订单的直接出库
    material_id      BIGINT NOT NULL,
    batch_no         VARCHAR(64),                  -- 出库行批次（跨批拼接串时按流水摊分）
    quantity         DECIMAL(18,4) NOT NULL,
    price            DECIMAL(18,4) NOT NULL,       -- 原出库售价，服务端强制取
    amount           DECIMAL(18,4) NOT NULL,       -- quantity * price
    unit_cost        DECIMAL(18,4) DEFAULT 0,      -- 审核时按原出库成本摊出，仅供展示
    cost_amount      DECIMAL(18,4) DEFAULT 0,      -- 本次退货的成本金额（回冲 6401）
    row_status       VARCHAR(16) DEFAULT 'NORMAL',
    status           VARCHAR(16) DEFAULT 'ENABLED',
    created_by       BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by       BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted          BOOLEAN DEFAULT FALSE,
    remark           VARCHAR(500)
);
CREATE INDEX idx_sales_return_item_head ON sales_return_item (return_id);
CREATE INDEX idx_sales_return_item_delivery_item ON sales_return_item (delivery_item_id);
COMMENT ON TABLE sales_return_item IS '销售退货单行（M44）';

-- 3. 出库行补两列：已退数量 + 该行实际出库成本（M44 起审核时回写，退货按原成本回冲）
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS returned_qty DECIMAL(18,4) NOT NULL DEFAULT 0;
ALTER TABLE sales_delivery_item ADD COLUMN IF NOT EXISTS cost_amount  DECIMAL(18,4);
COMMENT ON COLUMN sales_delivery_item.cost_amount IS '该行实际出库成本（M44 起回写；历史行为 NULL，退货时按流水兜底）';

-- 4. 权限（挂 biz:sales 销售管理；id 动态取，坑 48：绝不写死号段）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'biz:sales' AND deleted = FALSE LIMIT 1),
       '销售退货', 'sales:return', 'MENU', '/sales/returns', 9
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:return');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:return' AND deleted = FALSE LIMIT 1),
       '新增/修改退货', 'sales:return:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:return:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:return' AND deleted = FALSE LIMIT 1),
       '删除退货', 'sales:return:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:return:delete');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_permission) + 1,
       (SELECT id FROM sys_permission WHERE code = 'sales:return' AND deleted = FALSE LIMIT 1),
       '审核退货', 'sales:return:audit', 'BUTTON', NULL, 3
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'sales:return:audit');

-- 5. ADMIN 角色获得新权限（幂等；role_permission id 取当前最大值 + 行号）
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT (SELECT COALESCE(MAX(id), 0) FROM sys_role_permission) + ROW_NUMBER() OVER (ORDER BY p.id),
       1, p.id
FROM sys_permission p
WHERE p.deleted = FALSE AND p.code LIKE 'sales:return%'
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp
                  WHERE rp.role_id = 1 AND rp.permission_id = p.id);
