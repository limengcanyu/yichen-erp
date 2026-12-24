package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 保存归集单（M59-B）：全量替换该期间的明细。
 * <p>科目编码与名称都由前端带上——inventory 不依赖 finance，不去查 fin_account；
 * 科目合法性由过账时 {@code FinanceService.post} 兜（不存在的科目直接记账失败）。
 */
@Data
public class OverheadSaveRequest {
    private String period;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private String subjectCode;
        private String subjectName;
        private BigDecimal amount;
        private String summary;
    }
}
