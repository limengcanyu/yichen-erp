package com.yichen.inventory.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 入库单据的质量标签（来源系统如 MES 的检验结论）。
 * 只做标记，不改变库存数量语义：不合格品也照常入库，账实先对上。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class QualityTag {

    /** QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
    private String status;

    /** 来源系统检验单号 */
    private String inspectionNo;

    public static boolean isEmpty(QualityTag tag) {
        return tag == null || (tag.getStatus() == null && tag.getInspectionNo() == null);
    }
}
