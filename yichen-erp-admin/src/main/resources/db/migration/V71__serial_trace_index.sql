-- M71 序列号全链追溯报表（docs/serial-trace-report-design.md D10）
-- 只加索引，不改表结构：追溯的反查维度是「按单据号」与「按序列号」，两条原先都没有索引。
-- inv_transaction 在真机已 4 位数行、MES 侧还在写，这两个维度不建索引就是线性扫。
-- 部分索引谓词与应用查询一致（都带 deleted = FALSE），否则优化器不会用它。

CREATE INDEX IF NOT EXISTS idx_inv_trans_biz_no
    ON inv_transaction (tenant_id, biz_no)
    WHERE deleted = FALSE AND biz_no IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_inv_trans_batch
    ON inv_transaction (tenant_id, batch_no)
    WHERE deleted = FALSE AND batch_no IS NOT NULL;
