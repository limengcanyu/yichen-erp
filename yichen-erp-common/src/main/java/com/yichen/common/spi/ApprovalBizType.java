package com.yichen.common.spi;

import java.util.Arrays;
import java.util.List;

/**
 * 接入审批流的单据类型（M30）。
 *
 * <p>业务模块实现 {@link ApprovalCallback#bizType()} 时用这里的常量；workflow 侧按它匹配规则、
 * 查待办、拼展示名。<b>新增单据类型要同时改三处</b>：这里、{@code ApprovalEngine} 的权限码映射、
 * 前端的单据路由映射。</p>
 *
 * <p>发票刻意不接入：它没有"提交 → 审核"的语义（登记即生效，撤销走 issue/void）。</p>
 */
public final class ApprovalBizType {

    public static final String PURCHASE_REQUISITION = "PURCHASE_REQUISITION";
    public static final String PURCHASE_QUOTATION = "PURCHASE_QUOTATION";
    public static final String PURCHASE_ORDER = "PURCHASE_ORDER";
    public static final String PURCHASE_RECEIVE = "PURCHASE_RECEIVE";
    public static final String PURCHASE_RETURN = "PURCHASE_RETURN";
    public static final String SUBCONTRACT = "SUBCONTRACT";
    public static final String SALES_ORDER = "SALES_ORDER";
    public static final String SALES_QUOTATION = "SALES_QUOTATION";
    public static final String SALES_DELIVERY = "SALES_DELIVERY";
    public static final String SALES_RETURN = "SALES_RETURN";
    public static final String INV_CHECK = "INV_CHECK";
    public static final String INV_TRANSFER = "INV_TRANSFER";
    public static final String INV_STATUS_TRANSFER = "INV_STATUS_TRANSFER";
    public static final String INV_SERIAL_DISPOSAL = "INV_SERIAL_DISPOSAL";
    /** 期间费用报销单（M77）：唯一接入审批的财务单据，审核通过即记账 */
    public static final String EXPENSE_CLAIM = "EXPENSE_CLAIM";
    /** 客户信用放行单（M103）：审批通过后该订单豁免「额度超限」拦截（不豁免逾期） */
    public static final String SALES_CREDIT_RELEASE = "SALES_CREDIT_RELEASE";

    /** 全部可配规则的单据类型（顺序即规则页下拉顺序） */
    public static final List<String> ALL = Arrays.asList(
            PURCHASE_REQUISITION, PURCHASE_QUOTATION, PURCHASE_ORDER, PURCHASE_RECEIVE, PURCHASE_RETURN,
            SUBCONTRACT,
            SALES_QUOTATION, SALES_ORDER, SALES_DELIVERY, SALES_RETURN,
            INV_CHECK, INV_TRANSFER, INV_STATUS_TRANSFER, INV_SERIAL_DISPOSAL,
            EXPENSE_CLAIM, SALES_CREDIT_RELEASE);

    /** 单据来源：手工建单 / MES 等外部系统推送 */
    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_EXTERNAL = "EXTERNAL";
    /** 规则匹配用：不限来源 */
    public static final String SOURCE_ALL = "ALL";

    /**
     * 引擎单测专用类型：8 类真实单据接入后各有真实回调，测试再用同名类型会「重复注册」。
     *
     * <p><b>刻意不进 {@link #ALL}</b>——规则页下拉不出现、真实业务不会拿它建规则；
     * 它的审批权限码是 {@code unmapped:TEST_APPROVAL}（任何角色都拿不到），
     * 即使误配了规则，效果也只是「这张单谁也审不了」，不会造成越权。</p>
     */
    public static final String TEST_APPROVAL = "TEST_APPROVAL";

    private ApprovalBizType() {
    }
}
