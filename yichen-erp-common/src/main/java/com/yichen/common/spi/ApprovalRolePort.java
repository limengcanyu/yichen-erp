package com.yichen.common.spi;

import java.util.List;

/**
 * 审批流对「角色 / 用户角色」的只读需求（M30）。
 *
 * <p>workflow 不能依赖 system（system 之后要反过来校验「角色是否被审批规则引用」，反向依赖成环），
 * 所以照既有范式在 common 立接口、由 system 实现、workflow 注入。</p>
 */
public interface ApprovalRolePort {

    /** 用户所属角色；审批引擎用它算 candidateGroups 与「当前步是不是我的」 */
    List<RoleRef> rolesOfUser(Long userId);

    /** 按 id 取角色，不存在返回 null */
    RoleRef findById(Long roleId);

    /** 全部角色（规则页下拉） */
    List<RoleRef> findAll();
}
