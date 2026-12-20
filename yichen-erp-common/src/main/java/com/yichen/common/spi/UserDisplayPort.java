package com.yichen.common.spi;

import java.util.Collection;
import java.util.Map;

/**
 * 用户显示名查询（审批流的提交人/审批人姓名快照、待办列表）。
 *
 * <p>同 {@link ApprovalRolePort}：接口在 common、实现在 system，workflow 只注入接口。</p>
 */
public interface UserDisplayPort {

    /** 不存在或已删除的 id 不出现在结果里 */
    Map<Long, String> displayNames(Collection<Long> userIds);

    /** 取不到返回 null */
    String displayName(Long userId);
}
