-- M22-B 产成品成本重估：M22-A 完工入库按工单材料成本定价，但成本没算出来时只能按默认价入账；
-- 事后成本补齐要能改账，且要留下可追溯的单据（对标 SAP MR22 物料重估凭证 / 用友成本调整单）。
-- 语义：
--   1) 一次过账，无草稿态：重估是「纠正」（由 MES 自动化或管理员手工触发），不需要二次确认；
--   2) 只重估还在手的数量（revalued_qty），已出库部分的价差留给 M21-C 的差异分摊；
--   3) 原入库流水不改：调整另记一条 trans_type=COST_ADJ、quantity=0、cost_amount=差额 的流水，
--      台账金额与流水余额链都能自洽（balance_qty 不动，cost_amount 记差额）；
--   4) 差额 < 0.01 也留单（status=SKIPPED），否则「为什么没改金额」只能靠猜。

CREATE TABLE IF NOT EXISTS inv_cost_adjust (
    id             BIGINT        PRIMARY KEY,
    tenant_id      BIGINT        NOT NULL,
    doc_no         VARCHAR(32)   NOT NULL,
    work_order_no  VARCHAR(64),
    material_id    BIGINT        NOT NULL,
    warehouse_id   BIGINT        NOT NULL,
    batch_no       VARCHAR(64),
    quantity       DECIMAL(18,4) NOT NULL,
    revalued_qty   DECIMAL(18,4) NOT NULL,
    old_price      DECIMAL(18,4),
    new_price      DECIMAL(18,4),
    old_amount     DECIMAL(18,4),
    new_amount     DECIMAL(18,4),
    diff_amount    DECIMAL(18,4),
    trans_id       BIGINT,
    status         VARCHAR(16)   DEFAULT 'ADJUSTED',
    version        INTEGER       DEFAULT 0,
    created_by     BIGINT,
    created_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by     BIGINT,
    updated_time   TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted        BOOLEAN       DEFAULT FALSE,
    remark         VARCHAR(500)
);

COMMENT ON TABLE inv_cost_adjust IS '产成品成本重估单（对标 SAP MR22 / 用友成本调整单）：只调金额不调数量';
COMMENT ON COLUMN inv_cost_adjust.work_order_no IS 'MES 工单号，等于原入库流水的 biz_no';
COMMENT ON COLUMN inv_cost_adjust.quantity IS '原入库数量（新单价的分母）';
COMMENT ON COLUMN inv_cost_adjust.revalued_qty IS '重估时的在手量（差额的乘数），已出库部分不追溯';
COMMENT ON COLUMN inv_cost_adjust.diff_amount IS '在手金额差额 = (新单价 - 旧单价) × 在手量，可正可负';
COMMENT ON COLUMN inv_cost_adjust.trans_id IS '对应 inv_transaction 的调整流水 id';
COMMENT ON COLUMN inv_cost_adjust.status IS 'ADJUSTED 已重估 / SKIPPED 差额过小未动账';

CREATE UNIQUE INDEX IF NOT EXISTS uk_inv_cost_adjust_doc_no ON inv_cost_adjust (doc_no);
CREATE INDEX IF NOT EXISTS idx_inv_cost_adjust_wo ON inv_cost_adjust (work_order_no);
