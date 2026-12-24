package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 制造费用归集明细（M59-B）：车间水电、设备折旧、车间管理工资等。
 * <p>科目必须 6 开头（管理/销售/财务费用等），月末重分类进 5101 制造费用——
 * 这是用友/金蝶的标准做法，也挡住了「5101 转 5101」「拿 1405 直接转」这类错配（设计 D15）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_overhead_item")
public class InvOverheadItem extends BaseEntity {
    private Long periodId;
    private Integer lineNo;
    private String subjectCode;
    private String subjectName;
    private BigDecimal amount;
    private String summary;
}
