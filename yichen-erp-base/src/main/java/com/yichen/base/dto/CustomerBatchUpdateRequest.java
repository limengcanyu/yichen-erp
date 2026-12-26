package com.yichen.base.dto;

import java.util.List;

/**
 * 客户档案批量变更请求（M94）。
 *
 * <p><b>一次只改一个字段</b>：{@code field} 取 {@link CustomerBatchField} 的 value，
 * {@code value} 一律按字符串传——雪花 id 有 19 位，超过 JS 安全整数，前端按 number 传会变成
 * 一个不存在的人（M84 踩过）。服务端按 {@code field} 解析并校验。
 *
 * @param ids   选中的客户 id（去重后上限 200）
 * @param field 变更字段，见 {@link CustomerBatchField}
 * @param value 新值（字符串形态）
 */
public record CustomerBatchUpdateRequest(List<Long> ids, String field, String value) {
}
