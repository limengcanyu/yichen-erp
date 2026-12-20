package com.yichen.common.spi;

/**
 * 审批规则对某个角色的引用情况（M30）。
 *
 * <p>删除角色前必须问一句：还有没有启用的审批规则把它当作某一级的审批人？
 * 让它走 {@code ObjectProvider} 可选注入，缺实现时按「无引用」放行——不因为审批模块没装就删不了角色。</p>
 */
public interface ApprovalRoleUsagePort {

    /**
     * @return 仍在引用该角色的规则数（含规则名，供报错文案用）；无引用返回 0
     */
    long countRuleReference(Long roleId);

    /** 引用该角色的规则名，用于报错展示，最多 3 条 */
    String describeRuleReference(Long roleId);
}
