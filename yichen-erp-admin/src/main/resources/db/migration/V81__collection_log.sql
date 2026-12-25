-- ============================================
-- M85 催收记录与承诺还款（V81）
--
-- 口径见 docs/collection-log-design.md：
--   · 一张表、单据级（receivable_id 必填）；客户维度靠 customer_id 查询聚合，不建第二张表（D1）
--   · promise_status 不落库：PENDING / KEPT / BROKEN 一律读取时按核销流水算（D2）——
--     落库就必须有定时任务翻状态，而任务失败是静默的；更关键的是核销作废后状态退不回去
--   · 承诺两个字段必须成对出现（只有日期算不出是否兑现，只有金额排不出跟进）
--
-- 规矩（踩坑清单）：
--   ① 继承 BaseEntity 的表必须有 doc_no / status / remark 列（坑 15）；
--      本表是沟通流水，不是单据，doc_no 恒 NULL、不发号（同 fin_arap_adjust 先例，D12）
--   ② 索引全部带 WHERE deleted = FALSE（坑 18）
--   ③ 零新增权限码 / 菜单 / 路由，接口复用 fin:receivable（D9）
-- ============================================

CREATE TABLE IF NOT EXISTS fin_collection_log (
    id                BIGINT PRIMARY KEY,
    tenant_id         BIGINT        NOT NULL DEFAULT 0,
    doc_no            VARCHAR(32),
    receivable_id     BIGINT        NOT NULL,
    customer_id       BIGINT        NOT NULL,
    collect_date      DATE          NOT NULL,
    method            VARCHAR(16)   NOT NULL,
    contact           VARCHAR(64),
    content           VARCHAR(500),
    promise_date      DATE,
    promise_amount    DECIMAL(18,4),
    next_follow_date  DATE,
    status            VARCHAR(16)   NOT NULL DEFAULT 'NORMAL',
    version           INTEGER       DEFAULT 0,
    created_by        BIGINT,
    created_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    updated_by        BIGINT,
    updated_time      TIMESTAMP     DEFAULT CURRENT_TIMESTAMP,
    deleted           BOOLEAN       DEFAULT FALSE,
    remark            VARCHAR(500)
);

COMMENT ON TABLE fin_collection_log IS
    '催收记录（一次催收沟通一条）。承诺还款存 promise_date + promise_amount 两个事实，状态不落库（M85 D2）';
COMMENT ON COLUMN fin_collection_log.receivable_id IS
    '应收单 fin_receivable.id。催收是单据级动作，不做客户级承诺（M85 D1）';
COMMENT ON COLUMN fin_collection_log.customer_id IS
    '客户 id，冗余自应收单：客户维度查询是主用法，且应收逻辑删除后催收历史仍需可查';
COMMENT ON COLUMN fin_collection_log.collect_date IS
    '催收发生日期。承诺上限与「当时是否已结清」都以这个时点算，不按今天（M85 D3/D5）';
COMMENT ON COLUMN fin_collection_log.method IS
    '催收方式：PHONE / VISIT / WECHAT / EMAIL / LETTER / OTHER';
COMMENT ON COLUMN fin_collection_log.promise_date IS
    '客户承诺付款日。与 promise_amount 同时有值或同时为空；PENDING/KEPT/BROKEN 读取时算';
COMMENT ON COLUMN fin_collection_log.promise_amount IS
    '客户承诺付款金额，上限为催收时点未结额（M85 D3）';
COMMENT ON COLUMN fin_collection_log.next_follow_date IS
    '下次计划跟进日，不得早于催收日';

-- 承诺字段成对：只有日期没金额算不出是否兑现，只有金额没日期排不出跟进
ALTER TABLE fin_collection_log DROP CONSTRAINT IF EXISTS ck_collection_promise_pair;
ALTER TABLE fin_collection_log
    ADD CONSTRAINT ck_collection_promise_pair
    CHECK ((promise_date IS NULL) = (promise_amount IS NULL));

ALTER TABLE fin_collection_log DROP CONSTRAINT IF EXISTS ck_collection_promise_amount;
ALTER TABLE fin_collection_log
    ADD CONSTRAINT ck_collection_promise_amount
    CHECK (promise_amount IS NULL OR promise_amount > 0);

ALTER TABLE fin_collection_log DROP CONSTRAINT IF EXISTS ck_collection_follow_date;
ALTER TABLE fin_collection_log
    ADD CONSTRAINT ck_collection_follow_date
    CHECK (next_follow_date IS NULL OR next_follow_date >= collect_date);

-- 单据维度：打开一张应收看它的催收历史（抽屉主查询）
CREATE INDEX IF NOT EXISTS idx_collection_receivable
    ON fin_collection_log (tenant_id, receivable_id, collect_date DESC) WHERE deleted = FALSE;

-- 客户维度：这个客户这个月打过几次电话
CREATE INDEX IF NOT EXISTS idx_collection_customer
    ON fin_collection_log (tenant_id, customer_id, collect_date DESC) WHERE deleted = FALSE;

-- 待跟进：按承诺日扫 BROKEN / DUE_SOON
CREATE INDEX IF NOT EXISTS idx_collection_promise
    ON fin_collection_log (tenant_id, promise_date)
    WHERE deleted = FALSE AND promise_date IS NOT NULL;
