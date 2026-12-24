-- M65 序列号管理：物料追踪方式 + 序列号档案
-- 语义（docs/serial-number-design.md）：
--   1) 序列号 = 「数量恒为 1 的批次桶」：base_serial.serial_no 就是 inv_stock / inv_transaction 的 batch_no，
--      所以库存、成本、FIFO/FEFO、盘点、调拨、日结、估值、账龄、开放接口一行代码都不用改。
--   2) base_serial 只存固有属性；「在哪、在不在库、卖给谁」一律从 inv_stock + inv_transaction 派生（坑 63）。
--   3) 物料 tracking：NONE 不追踪 / LOT 按批次（既有 base_batch）/ SERIAL 按序列号。

ALTER TABLE base_material ADD COLUMN IF NOT EXISTS tracking VARCHAR(8) NOT NULL DEFAULT 'NONE';
COMMENT ON COLUMN base_material.tracking IS 'NONE 不追踪 / LOT 按批次 / SERIAL 按序列号（单件，对标 SAP MARC-XCHPF、Odoo product.template.tracking）';

CREATE TABLE IF NOT EXISTS base_serial (
    id                BIGINT       PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    doc_no            VARCHAR(64),
    material_id       BIGINT       NOT NULL,
    serial_no         VARCHAR(64)  NOT NULL,
    batch_no          VARCHAR(64),                  -- 父批次（一期只读，留给二期装配/批次归组）
    production_date   DATE,
    warranty_end      DATE,
    inspection_status VARCHAR(16)  DEFAULT 'NONE',  -- NONE / PENDING / PASSED / FAILED
    source_type       VARCHAR(16),                  -- PURCHASE / PRODUCTION / ADJUST / MANUAL
    source_doc_no     VARCHAR(64),
    status            VARCHAR(16)  DEFAULT 'ACTIVE',-- ACTIVE / FROZEN（人为冻结；EXPIRED 等事实不落库）
    version           INTEGER      DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN      DEFAULT FALSE,
    remark            VARCHAR(500)
);

COMMENT ON TABLE base_serial IS '序列号档案（对标 SAP 序列号 / Odoo stock.lot 的 serial 用法）：只存固有属性，数量事实在 inv_stock';
COMMENT ON COLUMN base_serial.serial_no IS '序列号，同时作为该件在 inv_stock / inv_transaction 里的 batch_no';
COMMENT ON COLUMN base_serial.batch_no IS '父批次（可空，一期不由单据写入）';
COMMENT ON COLUMN base_serial.warranty_end IS '保修到期（一期只存不建流程）';
COMMENT ON COLUMN base_serial.status IS 'ACTIVE 可用 / FROZEN 冻结（人为决定；在库/已出货由流水派生）';

CREATE UNIQUE INDEX IF NOT EXISTS uk_base_serial
    ON base_serial (tenant_id, material_id, serial_no) WHERE deleted = false;
CREATE INDEX IF NOT EXISTS idx_base_serial_batch
    ON base_serial (tenant_id, material_id, batch_no) WHERE deleted = false;

-- 单据行的序列号清单（逗号分隔；TEXT 而非 VARCHAR(500)：100 台整机约 1200+ 字符）
-- 只有「一行多件、需要逐件指定」的入口加列；期初/盘点/调拨/状态转移的行本身就有 batch_no（=序列号）
ALTER TABLE purchase_receive_item   ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE purchase_return_item    ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE sales_delivery_item     ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE sales_return_item       ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE pur_subcontract_issue_item    ADD COLUMN IF NOT EXISTS serial_nos TEXT;
ALTER TABLE pur_subcontract_receipt_item  ADD COLUMN IF NOT EXISTS serial_nos TEXT;

COMMENT ON COLUMN purchase_receive_item.serial_nos IS '序列号清单（逗号分隔），仅 tracking=SERIAL 的物料使用；数量=个数';

-- 权限：序列号档案（菜单 / 编辑 / 删除）。父节点 biz:base（真机 id 21）
-- 坑 48/56：不写死 id、一行一条 INSERT（同一条语句里多次 MAX(id)+1 会算出同一个号）
INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission), 21, '序列号档案', 'base:serial', 'MENU', '/base/serials', 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:serial');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'base:serial'), '新增/修改序列号', 'base:serial:edit', 'BUTTON', NULL, 1
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:serial:edit');

INSERT INTO sys_permission (id, parent_id, name, code, type, path, sort_no)
SELECT (SELECT COALESCE(MAX(id), 0) + 1 FROM sys_permission),
       (SELECT id FROM sys_permission WHERE code = 'base:serial'), '删除序列号', 'base:serial:delete', 'BUTTON', NULL, 2
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE code = 'base:serial:delete');

-- ADMIN 授权（role_id=1，幂等）
-- 注意：基准号必须来自 CROSS JOIN 的独立子查询，不能把 MAX(id) 与 ROW_NUMBER() 写在同一个 SELECT 列表里——
-- 那样 PG 会先做整表聚合、窗口函数只剩一行，三条授权算出同一个 id（坑 106）。
INSERT INTO sys_role_permission (id, role_id, permission_id)
SELECT b.base_id + ROW_NUMBER() OVER (ORDER BY p.id), 1, p.id
FROM sys_permission p
CROSS JOIN (SELECT COALESCE(MAX(id), 0) AS base_id FROM sys_role_permission) b
WHERE p.code IN ('base:serial', 'base:serial:edit', 'base:serial:delete')
  AND NOT EXISTS (SELECT 1 FROM sys_role_permission rp WHERE rp.role_id = 1 AND rp.permission_id = p.id);
