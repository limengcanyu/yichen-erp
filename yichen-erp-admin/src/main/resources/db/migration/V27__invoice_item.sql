-- M12-K-B 发票校验（行级三单匹配）
-- 1) 发票明细行：一行对应一条入库单行（进项），支持行级「已开票数量」
-- 2) 入库单行加「已开票数量」，开票累加、作废回退

CREATE TABLE fin_invoice_item (
    id              BIGINT PRIMARY KEY,
    tenant_id       BIGINT NOT NULL DEFAULT 0,
    doc_no          VARCHAR(32),
    invoice_id      BIGINT NOT NULL,
    line_no         INT NOT NULL,
    receive_item_id BIGINT,                              -- 来源采购入库单行（进项）
    order_item_id   BIGINT,                              -- 冗余采购订单行，便于按订单行汇总
    material_id     BIGINT NOT NULL,
    quantity        DECIMAL(18,4) NOT NULL,
    price           DECIMAL(18,4) NOT NULL DEFAULT 0,
    amount          DECIMAL(18,4) NOT NULL DEFAULT 0,
    status          VARCHAR(16) DEFAULT 'NORMAL',
    version         INT DEFAULT 0,
    created_by      BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by      BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted         BOOLEAN DEFAULT FALSE,
    remark          VARCHAR(500),
    CONSTRAINT ck_fin_invoice_item_qty CHECK (quantity > 0)
);
CREATE INDEX idx_fin_invoice_item_head ON fin_invoice_item (tenant_id, invoice_id);
CREATE INDEX idx_fin_invoice_item_receive ON fin_invoice_item (receive_item_id);
COMMENT ON TABLE fin_invoice_item IS '发票明细行（进项按入库行开票）';

ALTER TABLE purchase_receive_item ADD COLUMN invoiced_qty DECIMAL(18,4) DEFAULT 0;
COMMENT ON COLUMN purchase_receive_item.invoiced_qty IS '该入库行已被已开票发票占用的数量，作废回退';
