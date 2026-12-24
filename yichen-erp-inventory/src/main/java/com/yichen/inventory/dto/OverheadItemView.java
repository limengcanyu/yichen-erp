package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 归集明细一行（M59-B） */
@Data
public class OverheadItemView {
    private Integer lineNo;
    private String subjectCode;
    private String subjectName;
    private BigDecimal amount;
    private String summary;
}
