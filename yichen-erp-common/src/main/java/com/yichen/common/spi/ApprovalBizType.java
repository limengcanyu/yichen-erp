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
    public static final String PURCHASE_ORDER = "PURCHASE_ORDER";
    public static final String PURCHASE_RECEIVE = "PURCHASE_RECEIVE";
    public static final String SALES_ORDER = "SALES_ORDER";
    public static final String SALES_DELIVERY = "SALES_DELIVERY";
    public static final String INV_CHECK = "INV_CHECK";
    public static final String INV_TRANSFER = "INV_TRANSFER";
    public static final String INV_STATUS_TRANSFER = "INV_STATUS_TRANSFER";

    /** 全部可配规则的单据类型（顺序即规则页下拉顺序） */
    public static final List<String> ALL = Arrays.asList(
            PURCHASE_REQUISITION, PURCHASE_ORDER, PURCHASE_RECEIVE,
            SALES_ORDER, SALES_DELIVERY,
            INV_CHECK, INV_TRANSFER, INV_STATUS_TRANSFER);

    /** 单据来源：手工建单 / MES 等外部系统推送 */
    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_EXTERNAL = "EXTERNAL";
    /** 规则匹配用：不限来源 */
    public static final String SOURCE_ALL = "ALL";

    private ApprovalBizType() {
    }
}
