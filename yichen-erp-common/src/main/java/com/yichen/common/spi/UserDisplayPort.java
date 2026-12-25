package com.yichen.common.spi;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 用户显示名与轻量目录查询（审批流的提交人/审批人姓名快照、账龄表按业务员分组）。
 *
 * <p>同 {@link ApprovalRolePort}：接口在 common、实现在 system，其它模块只注入接口。</p>
 */
public interface UserDisplayPort {

    /** 不存在或已删除的 id 不出现在结果里 */
    Map<Long, String> displayNames(Collection<Long> userIds);

    /** 取不到返回 null */
    String displayName(Long userId);

    /**
     * 批量取用户档案（姓名 + 状态），M84 账龄按业务员分组用。
     * <p>不存在或已逻辑删除的 id 不出现在结果里——调用方回退显示 id，不能因此丢行。
     */
    Map<Long, UserRef> load(Collection<Long> userIds);

    /**
     * 按账号/姓名模糊搜用户 id（不分页，调用方给上限）。
     * <p>账龄表「按业务员关键字过滤」用：与往来单位关键字走的是两条不同的路。
     */
    List<Long> searchIds(String keyword, int limit);

    /** 用户档案快照（M84） */
    record UserRef(Long id, String username, String realName, String status) {

        /** 展示名：真实姓名优先，为空回退账号 */
        public String displayName() {
            return realName != null && !realName.isBlank() ? realName : username;
        }
    }
}
