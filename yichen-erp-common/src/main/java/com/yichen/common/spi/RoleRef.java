package com.yichen.common.spi;

/**
 * 角色的最小只读视图（审批流只需要 id / code / name）。
 *
 * <p>{@code code} 是 Flowable 的 candidateGroup 值，{@code name} 给人看。</p>
 */
public record RoleRef(Long id, String code, String name) {
}
