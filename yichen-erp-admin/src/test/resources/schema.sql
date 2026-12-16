-- 测试用 H2 内存库表结构（PostgreSQL 兼容模式）
CREATE TABLE IF NOT EXISTS sys_tenant (
    id BIGINT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS sys_user (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    status VARCHAR(16) DEFAULT 'ENABLED',
    version INT DEFAULT 0,
    org_id BIGINT,
    username VARCHAR(64) NOT NULL,
    password VARCHAR(128) NOT NULL,
    real_name VARCHAR(64),
    mobile VARCHAR(20),
    email VARCHAR(128),
    pref_theme VARCHAR(32) DEFAULT 'forest',
    pref_density VARCHAR(16) DEFAULT 'standard',
    pref_radius VARCHAR(16) DEFAULT 'standard',
    created_by BIGINT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT,
    updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

MERGE INTO sys_tenant (id, name) KEY (id) VALUES (1, '默认租户');

CREATE TABLE IF NOT EXISTS sys_role (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    name VARCHAR(64) NOT NULL,
    code VARCHAR(64) NOT NULL,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_org (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    parent_id BIGINT,
    name VARCHAR(128) NOT NULL,
    code VARCHAR(64),
    sort_no INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_permission (
    id BIGINT PRIMARY KEY,
    parent_id BIGINT DEFAULT 0,
    name VARCHAR(64) NOT NULL,
    code VARCHAR(128) NOT NULL,
    type VARCHAR(16) NOT NULL DEFAULT 'MENU',
    path VARCHAR(128),
    sort_no INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS sys_user_role (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS sys_role_permission (
    id BIGINT PRIMARY KEY,
    role_id BIGINT NOT NULL,
    permission_id BIGINT NOT NULL,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

MERGE INTO sys_role (id, tenant_id, name, code, status, remark)
KEY (id) VALUES (1, 1, '超级管理员', 'ADMIN', 'ENABLED', '内置超级管理员角色');

-- 系统管理权限种子：测试用 admin 绑定角色 1 后需能拿到 sys:* 权限码
MERGE INTO sys_permission (id, parent_id, name, code, type, path, sort_no) KEY (id)
VALUES (10, 0, '系统管理', 'sys:manage', 'MENU', '/system', 1);
MERGE INTO sys_permission (id, parent_id, name, code, type, path, sort_no) KEY (id)
VALUES (11, 10, '用户管理', 'sys:user', 'MENU', '/system/users', 1);
MERGE INTO sys_permission (id, parent_id, name, code, type, path, sort_no) KEY (id)
VALUES (12, 10, '角色管理', 'sys:role', 'MENU', '/system/roles', 2);
MERGE INTO sys_permission (id, parent_id, name, code, type, path, sort_no) KEY (id)
VALUES (13, 10, '组织架构', 'sys:org', 'MENU', '/system/orgs', 3);
MERGE INTO sys_role_permission (id, role_id, permission_id) KEY (id) VALUES (1010, 1, 10);
MERGE INTO sys_role_permission (id, role_id, permission_id) KEY (id) VALUES (1011, 1, 11);
MERGE INTO sys_role_permission (id, role_id, permission_id) KEY (id) VALUES (1012, 1, 12);
MERGE INTO sys_role_permission (id, role_id, permission_id) KEY (id) VALUES (1013, 1, 13);

CREATE TABLE IF NOT EXISTS base_material (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    category VARCHAR(64),
    unit VARCHAR(32),
    spec VARCHAR(128),
    purchase_price DECIMAL(18,4) DEFAULT 0,
    sale_price DECIMAL(18,4) DEFAULT 0,
    default_supplier_id BIGINT,
    lead_time_days INT DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS base_customer (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    contact VARCHAR(64),
    phone VARCHAR(32),
    email VARCHAR(128),
    address VARCHAR(256),
    credit_limit DECIMAL(18,4) DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS base_supplier (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    contact VARCHAR(64),
    phone VARCHAR(32),
    email VARCHAR(128),
    address VARCHAR(256),
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

-- 财务应收应付（H2 冒烟测试用，字段与 V12 对齐）
CREATE TABLE IF NOT EXISTS fin_receivable (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    customer_id BIGINT NOT NULL, biz_type VARCHAR(40) NOT NULL, biz_id BIGINT NOT NULL, biz_no VARCHAR(32),
    amount DECIMAL(18,4) NOT NULL, settled_amount DECIMAL(18,4) DEFAULT 0,
    invoiced_amount DECIMAL(18,4) DEFAULT 0, due_date DATE, status VARCHAR(16) DEFAULT 'OPEN',
    version INT DEFAULT 0, created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS fin_payable (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    supplier_id BIGINT NOT NULL, biz_type VARCHAR(40) NOT NULL, biz_id BIGINT NOT NULL, biz_no VARCHAR(32),
    amount DECIMAL(18,4) NOT NULL, settled_amount DECIMAL(18,4) DEFAULT 0,
    invoiced_amount DECIMAL(18,4) DEFAULT 0, due_date DATE, status VARCHAR(16) DEFAULT 'OPEN',
    version INT DEFAULT 0, created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

-- V13 发票管理（H2 冒烟测试用）
CREATE TABLE IF NOT EXISTS fin_invoice (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32) NOT NULL,
    invoice_type VARCHAR(16) NOT NULL, target_id BIGINT NOT NULL, source_no VARCHAR(32), partner_id BIGINT NOT NULL,
    invoice_no VARCHAR(64), invoice_title VARCHAR(200), tax_no VARCHAR(64), invoice_date DATE,
    amount DECIMAL(18,4) NOT NULL, issued_time TIMESTAMP, void_time TIMESTAMP,
    status VARCHAR(16) DEFAULT 'DRAFT', version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE INDEX IF NOT EXISTS idx_fin_invoice_target ON fin_invoice (tenant_id, invoice_type, target_id);
CREATE INDEX IF NOT EXISTS idx_fin_invoice_status ON fin_invoice (tenant_id, status);

-- V14 开放平台应用（H2 冒烟测试用）
CREATE TABLE IF NOT EXISTS sys_open_app (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, doc_no VARCHAR(32),
    name VARCHAR(100) NOT NULL, app_key VARCHAR(64) NOT NULL, app_secret_cipher VARCHAR(500) NOT NULL,
    scopes VARCHAR(500) DEFAULT '', last_access_time TIMESTAMP, status VARCHAR(16) DEFAULT 'ENABLED',
    version INT DEFAULT 0, created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_sys_open_app_key ON sys_open_app (app_key);

-- V16 开放平台写接口幂等表（H2 冒烟测试用，字段与 V16 对齐）
CREATE TABLE IF NOT EXISTS sys_open_idempotency (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL, doc_no VARCHAR(64),
    status VARCHAR(16) DEFAULT 'PROCESSING', version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500),
    app_key VARCHAR(64) NOT NULL, idem_key VARCHAR(128) NOT NULL,
    api VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
    response_json VARCHAR(2000)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_open_idem ON sys_open_idempotency (app_key, idem_key);
CREATE INDEX IF NOT EXISTS idx_open_idem_created ON sys_open_idempotency (tenant_id, created_time);

-- V5/V18 库存台账、流水与日结快照（库存/报表相关测试用）
CREATE TABLE IF NOT EXISTS inv_stock (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    status VARCHAR(16) DEFAULT 'ENABLED', version INT DEFAULT 0,
    material_id BIGINT NOT NULL, warehouse_id BIGINT NOT NULL, batch_no VARCHAR(64) DEFAULT 'DEFAULT',
    quantity DECIMAL(18,4) DEFAULT 0, locked_qty DECIMAL(18,4) DEFAULT 0,
    cost_price DECIMAL(18,4) DEFAULT 0, safety_qty DECIMAL(18,4) DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS inv_transaction (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    status VARCHAR(16) DEFAULT 'ENABLED', version INT DEFAULT 0,
    material_id BIGINT NOT NULL, warehouse_id BIGINT NOT NULL, batch_no VARCHAR(64) DEFAULT 'DEFAULT',
    trans_type VARCHAR(16) NOT NULL, biz_type VARCHAR(32), biz_id BIGINT, biz_no VARCHAR(32),
    quantity DECIMAL(18,4) NOT NULL, cost_amount DECIMAL(18,4) DEFAULT 0, balance_qty DECIMAL(18,4) DEFAULT 0,
    quality_status VARCHAR(16), inspection_no VARCHAR(64),
    trans_time TIMESTAMP, created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS inv_stock_daily (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
    material_id BIGINT NOT NULL, stat_date DATE NOT NULL,
    quantity DECIMAL(18,4) NOT NULL DEFAULT 0, stock_value DECIMAL(18,4) NOT NULL DEFAULT 0,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_inv_stock_daily ON inv_stock_daily (tenant_id, material_id, stat_date);

-- V4/V7 采购与销售订单（驳回回草稿测试用）
CREATE TABLE IF NOT EXISTS purchase_order (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, supplier_id BIGINT NOT NULL, order_date DATE NOT NULL,
    total_amount DECIMAL(18,4) DEFAULT 0, status VARCHAR(16) DEFAULT 'DRAFT',
    auditor_id BIGINT, audit_time TIMESTAMP, delivery_date DATE,
    source_pr_id BIGINT, source_pr_no VARCHAR(32),
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS purchase_order_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, order_id BIGINT NOT NULL, material_id BIGINT NOT NULL,
    quantity DECIMAL(18,4) NOT NULL, price DECIMAL(18,4) DEFAULT 0, amount DECIMAL(18,4) DEFAULT 0,
    received_qty DECIMAL(18,4) DEFAULT 0, delivery_date DATE,
    row_status VARCHAR(16) DEFAULT 'NORMAL', status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS pur_requisition (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, status VARCHAR(16) DEFAULT 'DRAFT',
    source_type VARCHAR(16) DEFAULT 'MANUAL', external_no VARCHAR(64), request_date DATE,
    requested_by BIGINT, total_amount DECIMAL(18,4) DEFAULT 0,
    auditor_id BIGINT, audit_time TIMESTAMP,
    converted_order_id BIGINT, converted_order_no VARCHAR(32), converted_order_nos VARCHAR(500), convert_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_pur_requisition_doc_no ON pur_requisition (tenant_id, doc_no);
CREATE TABLE IF NOT EXISTS pur_requisition_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, requisition_id BIGINT NOT NULL, line_no INT NOT NULL,
    material_id BIGINT NOT NULL, quantity DECIMAL(18,4) NOT NULL,
    converted_qty DECIMAL(18,4) NOT NULL DEFAULT 0,
    price DECIMAL(18,4) DEFAULT 0, amount DECIMAL(18,4) DEFAULT 0,
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS sales_order (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, customer_id BIGINT NOT NULL, order_date DATE NOT NULL,
    total_amount DECIMAL(18,4) DEFAULT 0, status VARCHAR(16) DEFAULT 'DRAFT',
    auditor_id BIGINT, audit_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS sales_order_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, order_id BIGINT NOT NULL, material_id BIGINT NOT NULL,
    quantity DECIMAL(18,4) NOT NULL, price DECIMAL(18,4) DEFAULT 0, amount DECIMAL(18,4) DEFAULT 0,
    delivered_qty DECIMAL(18,4) DEFAULT 0, row_status VARCHAR(16) DEFAULT 'NORMAL', status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
-- V7 销售出库单（头 + 行）：M12-J 前测试库缺这两张表，销售出库链路从未被 @Test 覆盖
CREATE TABLE IF NOT EXISTS sales_delivery (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, order_id BIGINT NOT NULL, customer_id BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL, delivery_date DATE NOT NULL,
    total_qty DECIMAL(18,4) DEFAULT 0, status VARCHAR(16) DEFAULT 'DRAFT',
    auditor_id BIGINT, audit_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS sales_delivery_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, delivery_id BIGINT NOT NULL, order_item_id BIGINT NOT NULL,
    material_id BIGINT NOT NULL, quantity DECIMAL(18,4) NOT NULL,
    price DECIMAL(18,4) DEFAULT 0, amount DECIMAL(18,4) DEFAULT 0,
    row_status VARCHAR(16) DEFAULT 'NORMAL', status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

-- V19 操作审计日志
CREATE TABLE IF NOT EXISTS sys_oper_log (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0,
    user_id BIGINT, username VARCHAR(64), module VARCHAR(32), action VARCHAR(16),
    http_method VARCHAR(8), uri VARCHAR(255), handler VARCHAR(128), request_params TEXT,
    result_code INT, success BOOLEAN DEFAULT TRUE, error_msg VARCHAR(1000),
    client_ip VARCHAR(64), user_agent VARCHAR(255), duration_ms INT,
    created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- V19 操作日志菜单权限（测试种子）
MERGE INTO sys_permission (id, parent_id, name, code, type, path, sort_no) KEY (id)
VALUES (115, 10, '操作日志', 'sys:operlog', 'MENU', '/system/oper-logs', 5);
MERGE INTO sys_role_permission (id, role_id, permission_id) KEY (id) VALUES (1115, 1, 115);


-- 核心链路测试（采购入库 → 库存 → 凭证）所需的仓库、入库单、财务凭证（字段与真库对齐）
CREATE TABLE IF NOT EXISTS base_warehouse (
    id BIGINT PRIMARY KEY,
    tenant_id BIGINT NOT NULL DEFAULT 0,
    doc_no VARCHAR(32),
    version INT DEFAULT 0,
    code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    address VARCHAR(256),
    manager VARCHAR(64),
    phone VARCHAR(32),
    status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE,
    remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS purchase_receive (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, order_id BIGINT NOT NULL, supplier_id BIGINT NOT NULL,
    warehouse_id BIGINT NOT NULL, receive_date DATE NOT NULL,
    total_qty DECIMAL(18,4) DEFAULT 0, status VARCHAR(16) DEFAULT 'DRAFT',
    auditor_id BIGINT, audit_time TIMESTAMP,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);
CREATE TABLE IF NOT EXISTS purchase_receive_item (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    version INT DEFAULT 0, receive_id BIGINT NOT NULL, order_item_id BIGINT NOT NULL,
    material_id BIGINT NOT NULL, quantity DECIMAL(18,4) NOT NULL,
    price DECIMAL(18,4) DEFAULT 0, amount DECIMAL(18,4) DEFAULT 0,
    row_status VARCHAR(16) DEFAULT 'NORMAL', status VARCHAR(16) DEFAULT 'ENABLED',
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS fin_account (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    code VARCHAR(32) NOT NULL, name VARCHAR(100) NOT NULL, category VARCHAR(20) NOT NULL,
    status VARCHAR(16) DEFAULT 'ENABLED', version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS fin_voucher (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32) NOT NULL,
    voucher_date DATE NOT NULL, biz_type VARCHAR(40) NOT NULL, biz_id BIGINT NOT NULL, biz_no VARCHAR(32),
    total_debit DECIMAL(18,4) DEFAULT 0, total_credit DECIMAL(18,4) DEFAULT 0,
    auditor_id BIGINT, audit_time TIMESTAMP, status VARCHAR(16) DEFAULT 'POSTED', version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

CREATE TABLE IF NOT EXISTS fin_voucher_line (
    id BIGINT PRIMARY KEY, tenant_id BIGINT NOT NULL DEFAULT 0, doc_no VARCHAR(32),
    voucher_id BIGINT NOT NULL, line_no INT NOT NULL, summary VARCHAR(200),
    subject_code VARCHAR(32) NOT NULL, subject_name VARCHAR(100) NOT NULL,
    debit_amount DECIMAL(18,4) DEFAULT 0, credit_amount DECIMAL(18,4) DEFAULT 0,
    status VARCHAR(16) DEFAULT 'NORMAL', version INT DEFAULT 0,
    created_by BIGINT, created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_by BIGINT, updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    deleted BOOLEAN DEFAULT FALSE, remark VARCHAR(500)
);

-- 会计科目种子（与真库一致的常用科目；1122 供销售出库自动记账用）
MERGE INTO fin_account (id, tenant_id, code, name, category, status) KEY (id)
VALUES (1405, 1, '1405', '库存商品', 'ASSET', 'ENABLED');
MERGE INTO fin_account (id, tenant_id, code, name, category, status) KEY (id)
VALUES (1122, 1, '1122', '应收账款', 'ASSET', 'ENABLED');
MERGE INTO fin_account (id, tenant_id, code, name, category, status) KEY (id)
VALUES (2202, 1, '2202', '应付账款', 'LIABILITY', 'ENABLED');
MERGE INTO fin_account (id, tenant_id, code, name, category, status) KEY (id)
VALUES (6001, 1, '6001', '主营业务收入', 'INCOME', 'ENABLED');
MERGE INTO fin_account (id, tenant_id, code, name, category, status) KEY (id)
VALUES (6401, 1, '6401', '主营业务成本', 'EXPENSE', 'ENABLED');
