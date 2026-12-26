package com.yichen.base.dto;

/**
 * 客户档案批量变更结果（M94）。
 *
 * <p>三段计数是本节最关键的返回形态：{@code unchanged} 的行<b>没有被写库</b>
 * （避免 updated_time 抖动触发开放平台增量重拉，design §2D）。
 *
 * @param requested 选中行数（去重后）
 * @param updated   真正写了库的行数
 * @param unchanged 值本来就等于目标、跳过未写的行数
 */
public record CustomerBatchUpdateResult(int requested, int updated, int unchanged) {
}
