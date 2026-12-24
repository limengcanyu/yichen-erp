package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 「可处置的不合格件」候选行（M70）：检验结论 FAILED、未报废、仍在库的件。
 * 已被在途处置单占用的件不返回——建单时传进来会被服务端拒掉，不如一开始就不给选。
 */
@Data
public class SerialDisposalCandidate {

    private Long serialId;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String serialNo;
    private String status;
    private String statusReason;
    private String inspectionNote;
    private LocalDateTime inspectionAt;
    private Long warehouseId;
    private String warehouseName;
    private BigDecimal onHandQty;
}
