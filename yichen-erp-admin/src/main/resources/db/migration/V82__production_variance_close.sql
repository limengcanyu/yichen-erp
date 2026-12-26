-- M87 生产成本差异期末结转（5002 → 存货 / 销售成本）
-- 见 docs/production-variance-close-design.md
--
-- 为什么要有这两张表：结转动作是「按完工入库批次把 5002 余额摊回成本」，
-- 每批一行留痕（分摊额、原/新目标金额、重估单号），反做时按 old_target_amount 精确回退。
-- 不复用 inv_overhead_allocation：它的 collect_id/base_type 语义是「制造费用分配」，
-- 两种动作共表会让页面互相干扰（设计 D14）。

-- 1) 结转批次：一期一张有效单（D8），再结必须先反做
CREATE TABLE inv_cost_variance_close (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT        NOT NULL,
    doc_no          VARCHAR(32)   NOT NULL,
    period          VARCHAR(7)    NOT NULL,           -- yyyy-MM
    balance_amount  DECIMAL(18,4) NOT NULL,           -- 结转前 5002 余额（借正贷负）
    total_amount    DECIMAL(18,4) NOT NULL,           -- 分摊总额 = |balance_amount|
    stock_amount    DECIMAL(18,4) NOT NULL DEFAULT 0, -- 落在在库批次的部分（改 1405）
    realized_amount DECIMAL(18,4) NOT NULL DEFAULT 0, -- 落在已销批次的部分（进 6401）
    candidate_count INTEGER       NOT NULL DEFAULT 0,
    candidate_cost  DECIMAL(18,4) NOT NULL DEFAULT 0, -- Σ参与批次的当前成本
    status          VARCHAR(16)   NOT NULL DEFAULT 'APPLIED',
    voucher_date    DATE,
    remark          VARCHAR(500),
    version         INTEGER       DEFAULT 0,
    created_by      BIGINT,
    created_time    TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT,
    updated_time    TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE inv_cost_variance_close IS '生产成本差异期末结转（M87）：把 5002 余额按完工入库批次摊回 1405/6401';
COMMENT ON COLUMN inv_cost_variance_close.balance_amount IS '结转前 5002 截至期末的余额，借方为正、贷方为负';
COMMENT ON COLUMN inv_cost_variance_close.stock_amount IS '解释字段：分摊到在库批次的部分（实际金额以 inv_cost_adjust 为准）';
COMMENT ON COLUMN inv_cost_variance_close.status IS 'APPLIED 已结转 / REVERSED 已反做';
-- 只做单号唯一，不做「一期一张」的唯一索引：反做后要能在同一期间再结，
-- 而反做要留痕（同 inv_overhead_allocation 的口径：多张单、最新一张 APPLIED 生效）。
-- 「一期只允许一次结转」由 service 层校验（同坑 25：并发靠应用层，唯一键只管单号）。
CREATE UNIQUE INDEX uk_inv_cost_variance_close_doc ON inv_cost_variance_close (doc_no);
CREATE INDEX idx_inv_cost_variance_close_period ON inv_cost_variance_close (tenant_id, period, status);

-- 2) 结转明细：入库流水粒度，一个批次一行
CREATE TABLE inv_cost_variance_close_line (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL,
    doc_no            VARCHAR(32),                     -- BaseEntity 映射列（子表冗余单号）
    close_id          BIGINT        NOT NULL,
    line_no           INTEGER       NOT NULL,
    trans_id          BIGINT        NOT NULL,          -- inv_transaction.id（完工入库流水）
    work_order_no     VARCHAR(64)   NOT NULL,
    material_id       BIGINT        NOT NULL,
    material_name     VARCHAR(100),
    quantity          DECIMAL(18,4) NOT NULL,
    base_value        DECIMAL(18,4) NOT NULL DEFAULT 0, -- 该批当前成本（分摊基数）
    share_amount      DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本次分摊额（借正贷负，与余额同向）
    old_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    new_target_amount DECIMAL(18,4) NOT NULL DEFAULT 0,
    realized_qty      DECIMAL(18,4) NOT NULL DEFAULT 0, -- 该批已出库数量（分摊时点）
    stock_amount      DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本行落在在库的部分
    realized_amount   DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本行进 6401 的部分
    adjust_doc_no     VARCHAR(64),
    status            VARCHAR(16)   NOT NULL DEFAULT 'APPLIED',
    remark            VARCHAR(500),
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE inv_cost_variance_close_line IS '差异结转明细（M87）：按入库流水分摊，反做按 old_target_amount 精确回退';
CREATE INDEX idx_inv_cost_variance_close_line ON inv_cost_variance_close_line (close_id);
CREATE INDEX idx_inv_cost_variance_close_trans ON inv_cost_variance_close_line (trans_id);
