-- ============================================
-- M59-B 制造费用归集与期末分配（V64）
--
-- 四张表，全部属 inventory 模块（生产成本归集是库存成本的一部分），
-- 记账出口走 common 的 SPI（OverheadVoucherPort），由 finance 实现，
-- 与 M54 库存期初（inv_* 表 + StockOpeningGlPort）同一范式。
--
-- 口径见 docs/production-cost-accounting-design.md §3 D4–D18。
-- 不新增权限码（D13）：归集/分配沿用 fin:period，报表沿用 report:analysis。
-- ============================================

-- 1) 归集单：一个期间一张（保存 = 全量替换明细）
CREATE TABLE inv_overhead_period (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT       NOT NULL,
    doc_no          VARCHAR(32)  NOT NULL,
    period          VARCHAR(7)   NOT NULL,
    status          VARCHAR(16)  NOT NULL DEFAULT 'DRAFT',
    total_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,
    voucher_no      VARCHAR(32),
    voucher_id      BIGINT,
    remark          VARCHAR(500),
    version         INTEGER      DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN      DEFAULT FALSE
);
COMMENT ON TABLE inv_overhead_period IS '制造费用归集单（M59-B）：一期间一张，过账 借5101/贷明细科目';
COMMENT ON COLUMN inv_overhead_period.status IS 'DRAFT 草稿 / POSTED 已过账 / REVERSED 已红冲';
CREATE UNIQUE INDEX uk_inv_overhead_period ON inv_overhead_period (tenant_id, period) WHERE deleted = FALSE;
CREATE UNIQUE INDEX uk_inv_overhead_period_doc ON inv_overhead_period (doc_no);

-- 2) 归集明细：费用科目 + 金额（科目必须 6 开头，D15）
CREATE TABLE inv_overhead_item (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT       NOT NULL,
    period_id       BIGINT       NOT NULL,
    line_no         INTEGER      NOT NULL,
    doc_no          VARCHAR(32),               -- BaseEntity 映射列（子表冗余单号，与 purchase_receive_item 同惯例）
    status          VARCHAR(16)  DEFAULT 'NORMAL',
    subject_code    VARCHAR(32)  NOT NULL,
    subject_name    VARCHAR(100) NOT NULL,
    amount          DECIMAL(18,4) NOT NULL,
    summary         VARCHAR(200),
    remark          VARCHAR(500),              -- BaseEntity 映射列
    version         INTEGER      DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN      DEFAULT FALSE
);
COMMENT ON TABLE inv_overhead_item IS '制造费用归集明细（M59-B）：车间水电/折旧/管理等，科目 6 开头';
CREATE INDEX idx_inv_overhead_item_period ON inv_overhead_item (period_id);

-- 3) 分配批次：一期间只允许一次 APPLIED（D18），再分必须先反分配
CREATE TABLE inv_overhead_allocation (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT       NOT NULL,
    doc_no          VARCHAR(32)  NOT NULL,
    period          VARCHAR(7)   NOT NULL,
    collect_id      BIGINT       NOT NULL,
    base_type       VARCHAR(16)  NOT NULL,
    base_total      DECIMAL(18,4) NOT NULL DEFAULT 0,
    total_amount    DECIMAL(18,4) NOT NULL DEFAULT 0,
    excluded_count  INTEGER      NOT NULL DEFAULT 0,
    excluded_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    status          VARCHAR(16)  NOT NULL DEFAULT 'APPLIED',
    voucher_no      VARCHAR(32),
    voucher_id      BIGINT,
    remark          VARCHAR(500),
    version         INTEGER      DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN      DEFAULT FALSE
);
COMMENT ON TABLE inv_overhead_allocation IS '制造费用分配批次（M59-B）：借5002/贷5101，并按入库流水逐批重估';
COMMENT ON COLUMN inv_overhead_allocation.base_type IS '分摊标准：MATERIAL 直接材料 / QTY 完工数量 / LABOR_MINUTES 报工工时';
COMMENT ON COLUMN inv_overhead_allocation.status IS 'APPLIED 已分配 / REVERSED 已反分配';
CREATE UNIQUE INDEX uk_inv_overhead_alloc_doc ON inv_overhead_allocation (doc_no);
CREATE INDEX idx_inv_overhead_alloc_period ON inv_overhead_allocation (tenant_id, period);

-- 4) 分配明细：入库流水粒度（D8），一个工单分几批就有几行
CREATE TABLE inv_overhead_allocation_line (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT       NOT NULL,
    allocation_id     BIGINT       NOT NULL,
    line_no           INTEGER      NOT NULL,
    doc_no            VARCHAR(32),             -- BaseEntity 映射列（子表冗余单号）
    trans_id          BIGINT       NOT NULL,
    work_order_no     VARCHAR(64)  NOT NULL,
    material_id       BIGINT       NOT NULL,
    material_name     VARCHAR(100),
    quantity          DECIMAL(18,4) NOT NULL,
    base_value        DECIMAL(18,4) NOT NULL DEFAULT 0,
    share_amount      DECIMAL(18,4) NOT NULL DEFAULT 0,
    old_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    new_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    adjust_doc_no     VARCHAR(64),
    status            VARCHAR(16)  NOT NULL DEFAULT 'APPLIED',
    remark            VARCHAR(500),
    version           INTEGER      DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN      DEFAULT FALSE
);
COMMENT ON TABLE inv_overhead_allocation_line IS '分配明细（M59-B）：按入库流水分摊，反分配按 old_target_amount 精确回退';
CREATE INDEX idx_inv_overhead_alloc_line ON inv_overhead_allocation_line (allocation_id);
CREATE INDEX idx_inv_overhead_alloc_line_wo ON inv_overhead_allocation_line (work_order_no);
