package com.yichen.finance.dto;

import com.yichen.common.spi.PeriodCloseCheckResult;
import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 关账检查清单里的一行（M58）。
 * <p>同一个 {@code code} 的多个实现（如 {@code UNREVIEWED_DOC} 由采购/销售/库存各报一条）
 * 已经在服务端合并：{@code count} 相加、{@code items} 拼接、{@code severity} 取最严。
 */
@Data
public class PeriodCloseCheckItemView {

    private String code;
    private String name;
    /** 归属模块，多实现合并后用「/」连接 */
    private String module;
    /** BLOCK / WARN */
    private String severity;
    private boolean passed;
    private String summary;
    private BigDecimal amount;
    private int count;
    private List<PeriodCloseCheckResult.Item> items = new ArrayList<>();
    private boolean truncated;
    /** 检查器自身异常（按 BLOCK 处理） */
    private String error;
    private int order;
}
