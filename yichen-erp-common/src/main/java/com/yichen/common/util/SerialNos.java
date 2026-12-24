package com.yichen.common.util;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 序列号清单的解析与拼接（M65）。
 *
 * <p>单据行用 TEXT 存逗号分隔的序列号清单，**所有解析必须走这里**：前端粘贴的多行文本、
 * API 传来的列表、数据库里的历史串，格式差异只在这一处收口。
 * 规则：按逗号/分号/换行/制表符切分；去空白；去重（保留顺序）；每个最长 64；不允许空项。
 */
public final class SerialNos {

    /** 序列号长度上限：与 base_serial.serial_no / inv_stock.batch_no 的 VARCHAR(64) 对齐 */
    public static final int MAX_LENGTH = 64;

    private static final String SEPARATOR = ",";

    private SerialNos() {
    }

    /** 解析成有序去重的清单；空输入返回空清单（不报错，由调用方按物料追踪方式决定是否必填） */
    public static List<String> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> unique = new LinkedHashSet<>();
        for (String part : raw.split("[,;\\r\\n\\t]")) {
            String one = part.trim();
            if (one.isEmpty()) {
                continue;
            }
            if (one.length() > MAX_LENGTH) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "序列号过长（最多 " + MAX_LENGTH + " 个字符）：" + one);
            }
            unique.add(one);
        }
        return new ArrayList<>(unique);
    }

    /** 拼成逗号串（入库写回单据行用） */
    public static String join(List<String> serialNos) {
        return serialNos == null || serialNos.isEmpty() ? null : String.join(SEPARATOR, serialNos);
    }
}
