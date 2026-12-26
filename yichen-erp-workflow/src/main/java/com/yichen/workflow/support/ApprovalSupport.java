package com.yichen.workflow.support;

import com.yichen.common.spi.ApprovalBizType;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 单据类型 → 展示名 / 审批权限码 / 流程定义 key（M30）。
 */
public final class ApprovalSupport {

    /**
     * 单据类型 → 审批动作权限码。审批人必须同时满足「有该权限」∩「属于当前步骤的角色」，
     * 单靠角色太粗、单靠权限会让所有有此权限的人越权审别人的步骤。
     */
    private static final Map<String, String> AUDIT_PERMISSION = new LinkedHashMap<>();
    private static final Map<String, String> BIZ_TYPE_NAME = new LinkedHashMap<>();

    static {
        AUDIT_PERMISSION.put(ApprovalBizType.PURCHASE_REQUISITION, "purchase:requisition:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.PURCHASE_QUOTATION, "purchase:quotation:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.PURCHASE_ORDER, "purchase:order:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.PURCHASE_RECEIVE, "purchase:receive:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.PURCHASE_RETURN, "purchase:return:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.SUBCONTRACT, "purchase:subcontract:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.SALES_ORDER, "sales:order:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.SALES_QUOTATION, "sales:quotation:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.SALES_DELIVERY, "sales:delivery:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.SALES_RETURN, "sales:return:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.INV_CHECK, "inv:check:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.INV_TRANSFER, "inv:transfer:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.INV_STATUS_TRANSFER, "inv:status:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.INV_SERIAL_DISPOSAL, "inv:disposal:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.EXPENSE_CLAIM, "fin:expense:audit");
        AUDIT_PERMISSION.put(ApprovalBizType.SALES_CREDIT_RELEASE, "sales:credit-release:audit");

        BIZ_TYPE_NAME.put(ApprovalBizType.PURCHASE_REQUISITION, "请购单");
        BIZ_TYPE_NAME.put(ApprovalBizType.PURCHASE_QUOTATION, "采购报价单");
        BIZ_TYPE_NAME.put(ApprovalBizType.PURCHASE_ORDER, "采购订单");
        BIZ_TYPE_NAME.put(ApprovalBizType.PURCHASE_RECEIVE, "采购入库单");
        BIZ_TYPE_NAME.put(ApprovalBizType.PURCHASE_RETURN, "采购退货单");
        BIZ_TYPE_NAME.put(ApprovalBizType.SUBCONTRACT, "委外加工单");
        BIZ_TYPE_NAME.put(ApprovalBizType.SALES_ORDER, "销售订单");
        BIZ_TYPE_NAME.put(ApprovalBizType.SALES_QUOTATION, "销售报价单");
        BIZ_TYPE_NAME.put(ApprovalBizType.SALES_DELIVERY, "销售出库单");
        BIZ_TYPE_NAME.put(ApprovalBizType.SALES_RETURN, "销售退货单");
        BIZ_TYPE_NAME.put(ApprovalBizType.INV_CHECK, "库存盘点单");
        BIZ_TYPE_NAME.put(ApprovalBizType.INV_TRANSFER, "库存调拨单");
        BIZ_TYPE_NAME.put(ApprovalBizType.INV_STATUS_TRANSFER, "库存状态转移单");
        BIZ_TYPE_NAME.put(ApprovalBizType.INV_SERIAL_DISPOSAL, "序列号处置单");
        BIZ_TYPE_NAME.put(ApprovalBizType.EXPENSE_CLAIM, "费用报销单");
        BIZ_TYPE_NAME.put(ApprovalBizType.SALES_CREDIT_RELEASE, "信用放行单");
    }

    private ApprovalSupport() {
    }

    /**
     * 审批动作权限码。未知类型返回 {@code unmapped:<bizType>} 而不是抛错：
     * 这个码不可能被授给任何角色，效果就是「这张单谁也审不了」，同时日志里能看出是映射漏了。
     * （测试也会用专用类型跑引擎逻辑，不能因为不在映射表里就起不来。）
     */
    public static String auditPermission(String bizType) {
        return AUDIT_PERMISSION.getOrDefault(bizType, "unmapped:" + bizType);
    }

    public static String bizTypeName(String bizType) {
        return BIZ_TYPE_NAME.getOrDefault(bizType, bizType);
    }

    /** 规则页下拉用：[{value, label}] */
    public static List<Map<String, String>> bizTypeOptions() {
        return BIZ_TYPE_NAME.entrySet().stream()
                .map(e -> Map.of("value", e.getKey(), "label", e.getValue()))
                .collect(Collectors.toList());
    }

    /**
     * 流程定义 key = `APR_<类型>_<步数>_<角色链哈希>`。
     *
     * <p>把步骤链折进 key 是"改了规则不用迁移在途流程"的关键：规则一改 key 就变，在途实例继续跑旧定义，
     * 新提交用新定义。所以<b>不要</b>用「类型 + 固定版本号」当 key，那需要人肉维护版本。</p>
     */
    public static String definitionKey(String bizType, List<String> roleCodes) {
        String chain = roleCodes.stream().map(code -> Objects.requireNonNull(code, "角色 code 不能为空"))
                .collect(Collectors.joining(","));
        int hash = 0x811c9dc5;
        for (char c : chain.toCharArray()) {
            hash = (hash ^ c) * 0x01000193;
        }
        return "APR_" + bizType + "_" + roleCodes.size() + "_" + String.format("%08x", hash & 0xffffffffL);
    }
}
