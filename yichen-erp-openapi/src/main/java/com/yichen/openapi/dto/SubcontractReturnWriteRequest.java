package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 开放平台委外退料（M121）：外协厂未用完的组件退回我方仓库。
 *
 * <p>定位键是 {@code bizNo}（SC…，与发料/收货一致）。组件按 {@code materialId} 定位——
 * 不暴露 ERP 内部 {@code componentId}：跨系统传内部 id，单据重建后必然失配（M120 同源教训）。</p>
 *
 * <p>可退量由 ERP 算（{@code 已发 − 已退 − 按收货比例消耗}），MES 只报「想退多少」。</p>
 */
@Data
public class SubcontractReturnWriteRequest {

    /** 幂等键：4-128 位字母数字及 _.:-，同键不同体报 40001 */
    private String idempotencyKey;

    /** 退货日期，空则取当天 */
    private LocalDate returnDate;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        /** 组件物料（委外单的组件行） */
        private Long materialId;
        /** 兜底：同一物料在单内有多行组件时按行号定位（与发料接口同名字段，语义一致） */
        private Integer componentLineNo;
        private BigDecimal quantity;
        private String batchNo;
    }
}
