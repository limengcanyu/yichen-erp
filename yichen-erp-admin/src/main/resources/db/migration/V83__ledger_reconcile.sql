-- M88 库存台账核对与修复（三本账对账）
-- 见 docs/stock-ledger-reconcile-design.md
--
-- 为什么要有这两张表：真机三本账（台账 inv_stock / 流水回放 inv_transaction / 总账 1405）
-- 互不相等且没有单一原因，「哪一行、差多少、为什么」在系统里无处可说。
-- 核对单 = 一次比对的快照 + 逐行纠正的留痕（改前值/改后值），反做按 old_qty / old_price 写回。
--
-- 关键口径（设计 §0 / D7）：本组件只纠正 inv_stock，不出凭证、不动 1405、不改 inv_transaction。
-- 凭证的唯一来源是流水；给「从未记账的台账差额」补凭证会重复记账。

-- 1) 核对单头
CREATE TABLE inv_ledger_reconcile (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,
    status              VARCHAR(16)   NOT NULL DEFAULT 'PREVIEW', -- PREVIEW / APPLIED / REVERSED
    as_of               TIMESTAMP     NOT NULL,                   -- 核对截止 = 执行时刻（不接受历史时点）
    total_stock_amount  DECIMAL(18,4) NOT NULL DEFAULT 0,         -- Σ 台账金额
    total_replay_amount DECIMAL(18,4) NOT NULL DEFAULT 0,         -- Σ 流水回放金额
    total_gl_amount     DECIMAL(18,4) NOT NULL DEFAULT 0,         -- 1403 + 1405 借方净额
    diff_stock_replay   DECIMAL(18,4) NOT NULL DEFAULT 0,         -- 台账 − 回放
    diff_replay_gl      DECIMAL(18,4) NOT NULL DEFAULT 0,         -- 回放 − 总账（本组件不修，D16）
    diff_stock_gl       DECIMAL(18,4) NOT NULL DEFAULT 0,         -- 台账 − 总账
    line_count          INTEGER       NOT NULL DEFAULT 0,
    fixable_count       INTEGER       NOT NULL DEFAULT 0,
    unfixable_count     INTEGER       NOT NULL DEFAULT 0,
    remark              VARCHAR(500),
    version             INTEGER       DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE inv_ledger_reconcile IS '库存台账核对单（M88）：一次「台账 vs 流水回放 vs 总账」比对的快照';
COMMENT ON COLUMN inv_ledger_reconcile.as_of IS '核对截止时刻，一律取执行时刻——inv_stock 只有当前值，历史时点的台账值不存在';
COMMENT ON COLUMN inv_ledger_reconcile.status IS 'PREVIEW 已预演 / APPLIED 已纠正 / REVERSED 已反做';
-- 只做单号唯一：同一时刻可以反复核对，每次一张单（不像 M87 的「一期一张」，因为核对不需要排他）
CREATE UNIQUE INDEX uk_inv_ledger_reconcile_doc ON inv_ledger_reconcile (doc_no);
CREATE INDEX idx_inv_ledger_reconcile_status ON inv_ledger_reconcile (tenant_id, status);

-- 2) 核对明细：一个 (物料, 仓库, 批次) 一行；BOTH 按 D6 拆成 QTY_ONLY + AMOUNT_ONLY 两行
CREATE TABLE inv_ledger_reconcile_line (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL,
    doc_no            VARCHAR(32),                     -- BaseEntity 映射列（子表冗余单号）
    reconcile_id      BIGINT        NOT NULL,
    line_no           INTEGER       NOT NULL,
    material_id       BIGINT        NOT NULL,
    material_code     VARCHAR(64),
    material_name     VARCHAR(100),
    warehouse_id      BIGINT        NOT NULL,
    warehouse_name    VARCHAR(100),
    batch_no          VARCHAR(64)   NOT NULL DEFAULT 'DEFAULT',
    -- 逐状态数量（D2）：台账 quantity/qc/blocked ↔ 回放 UNRESTRICTED/QC/BLOCKED
    stock_qty         DECIMAL(18,4) NOT NULL DEFAULT 0,
    stock_qc_qty      DECIMAL(18,4) NOT NULL DEFAULT 0,
    stock_blocked_qty DECIMAL(18,4) NOT NULL DEFAULT 0,
    replay_qty        DECIMAL(18,4) NOT NULL DEFAULT 0,
    replay_qc_qty     DECIMAL(18,4) NOT NULL DEFAULT 0,
    replay_blocked_qty DECIMAL(18,4) NOT NULL DEFAULT 0,
    qty_diff          DECIMAL(18,4) NOT NULL DEFAULT 0, -- 总量差 = 台账总量 − 回放总量
    stock_price       DECIMAL(18,4) NOT NULL DEFAULT 0,
    stock_amount      DECIMAL(18,4) NOT NULL DEFAULT 0,
    replay_amount     DECIMAL(18,4) NOT NULL DEFAULT 0,
    amount_diff       DECIMAL(18,4) NOT NULL DEFAULT 0, -- 回放 − 台账（正数=台账偏低）
    diff_type         VARCHAR(20)   NOT NULL,           -- QTY_ONLY/AMOUNT_ONLY/STATUS_MISMATCH/ORPHAN_STOCK/MISSING_STOCK
    fixable           BOOLEAN       NOT NULL DEFAULT FALSE,
    status            VARCHAR(16)   NOT NULL DEFAULT 'PENDING', -- PENDING / FIXED / SKIPPED
    stock_updated_time TIMESTAMP,                       -- 改前 inv_stock.updated_time（D13 乐观校验）
    old_qty           DECIMAL(18,4),
    new_qty           DECIMAL(18,4),
    old_price         DECIMAL(18,4),
    new_price         DECIMAL(18,4),
    remark            VARCHAR(500),
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE inv_ledger_reconcile_line IS '台账核对明细（M88）：逐行记录差异分类、改前改后值，反做按 old_qty/old_price 写回';
COMMENT ON COLUMN inv_ledger_reconcile_line.diff_type IS '无 BOTH：BOTH 落库时拆成 QTY_ONLY + AMOUNT_ONLY 两行（D6）';
COMMENT ON COLUMN inv_ledger_reconcile_line.amount_diff IS '回放金额 − 台账金额，正数表示台账金额偏低';
CREATE INDEX idx_inv_ledger_reconcile_line ON inv_ledger_reconcile_line (reconcile_id);
CREATE INDEX idx_inv_ledger_reconcile_line_material ON inv_ledger_reconcile_line (material_id);
