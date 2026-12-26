-- M105 材料成本差异期末分摊（1404 → 6401）
-- 见 docs/price-diff-alloc-design.md
--
-- 为什么要有这张表：分摊是「把 1404 余额按本期存货被消耗的比例切一刀」，
-- 每期一行留痕（三个取数、比率、结转额、凭证），反做按 alloc_amount 精确回退。
-- 不复用 inv_cost_variance_close：那张表是「批次级、一张一行明细、走重估链路」，
-- 与「科目级、无明细、直接出凭证」是两种粒度（设计 §2）。

CREATE TABLE fin_price_diff_alloc (
    id                  BIGINT PRIMARY KEY,
    tenant_id           BIGINT        NOT NULL,
    doc_no              VARCHAR(32)   NOT NULL,           -- BaseEntity 映射列（坑 15）
    period              VARCHAR(7)    NOT NULL,           -- yyyy-MM
    from_date           DATE          NOT NULL,
    to_date             DATE          NOT NULL,           -- 期末日 = 下月 1 日 - 1 天，凭证日期也用它
    diff_balance        DECIMAL(18,4) NOT NULL,           -- 分摊前 1404 截至期末余额（借正贷负）
    opening_stock       DECIMAL(18,4) NOT NULL DEFAULT 0, -- 期初存货净额（1403+1405+1406+1408）
    stock_debit         DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本期借方发生额（同口径）
    stock_credit        DECIMAL(18,4) NOT NULL DEFAULT 0, -- 本期贷方发生额（同口径）
    alloc_rate          DECIMAL(9,6)  NOT NULL DEFAULT 0, -- 已消耗比，[0,1]
    alloc_amount        DECIMAL(18,4) NOT NULL DEFAULT 0, -- 结转额（带符号：正=超支转成本）
    voucher_id          BIGINT,
    status              VARCHAR(16)   NOT NULL DEFAULT 'APPLIED',
    reversed_voucher_id BIGINT,
    reversed_date       DATE,
    remark              VARCHAR(500),
    version             INTEGER       DEFAULT 0,
    created_by          BIGINT,
    created_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by          BIGINT,
    updated_time        TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted             BOOLEAN       DEFAULT FALSE
);
COMMENT ON TABLE fin_price_diff_alloc IS '材料成本差异期末分摊（M105）：1404 余额按本期存货消耗比例转 6401';
COMMENT ON COLUMN fin_price_diff_alloc.diff_balance IS '分摊前 1404 截至期末余额，借方（超支）为正、贷方（节约）为负';
COMMENT ON COLUMN fin_price_diff_alloc.alloc_rate IS '已消耗比 = 本期存货贷方发生额 / (期初存货净额 + 本期借方发生额)，clamp 到 [0,1]';
COMMENT ON COLUMN fin_price_diff_alloc.alloc_amount IS '结转额 = diff_balance * alloc_rate；正数走「借 6401 / 贷 1404」，负数反向';
COMMENT ON COLUMN fin_price_diff_alloc.status IS 'APPLIED 已分摊 / REVERSED 已反做';
COMMENT ON COLUMN fin_price_diff_alloc.reversed_date IS '反做日期（不是原期间日期）：反做时原期间可能已关账，红冲落在当天';

-- 单号唯一：与其它单据一致
CREATE UNIQUE INDEX uk_fin_price_diff_alloc_doc ON fin_price_diff_alloc (doc_no);
-- 一期只有一张有效分摊单：并发第二次点击只能落一条（AGENTS 坑 25——先查后插挡不住并发）
CREATE UNIQUE INDEX uk_fin_price_diff_alloc_period ON fin_price_diff_alloc (tenant_id, period)
    WHERE status = 'APPLIED' AND deleted = FALSE;
CREATE INDEX idx_fin_price_diff_alloc_period ON fin_price_diff_alloc (tenant_id, period, status);
