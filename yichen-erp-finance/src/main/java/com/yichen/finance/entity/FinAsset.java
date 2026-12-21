package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 固定资产卡片（M39，一物一卡）。
 * <p>折旧相关金额（residualValue / monthlyDepreciation / netBookValue）在「启用」时定格落库，
 * 不在每次查询时现算——同 M38 的 due_date 快照思路：改年限不该改写已出报表的历史月份。
 * <p>状态：DRAFT（登记，可改可删不记账）/ IN_USE（在用，可计提）/ DISPOSED（已处置）。
 * <p>设计见 docs/fixed-asset-design.md。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_asset")
public class FinAsset extends BaseEntity {

    /** 资产名称 */
    private String assetName;
    /** 类别：HOUSE / MACHINE / VEHICLE / ELECTRONIC / FURNITURE / OTHER（留位映射 SAP ANLA-ANLKL） */
    private String assetCategory;
    /** 规格型号 */
    private String spec;
    /** 使用部门 id（可空；finance 不依赖 system，所以部门名存快照） */
    private Long deptId;
    /** 部门名称快照 */
    private String deptName;
    /** 存放地点 */
    private String location;
    /** 取得方式：PURCHASE / SELF_BUILT / INVEST / DONATE（仅描述，不分支记账，见设计 C8） */
    private String acquireType;
    /** 取得日期 */
    private LocalDate acquireDate;
    /** 启用日期（启用时写入） */
    private LocalDate inServiceDate;
    /** 原值 */
    private BigDecimal originalValue;
    /** 残值率（0~1） */
    private BigDecimal residualRate;
    /** 残值 = 原值 × 残值率（启用时定格） */
    private BigDecimal residualValue;
    /** 使用月数 */
    private Integer usefulLifeMonths;
    /** 折旧方法，只允许 STRAIGHT_LINE（设计 C2） */
    private String depreciationMethod;
    /** 月折旧额 = (原值 − 残值) / 使用月数（启用时定格） */
    private BigDecimal monthlyDepreciation;
    /** 累计折旧（反计提会回滚） */
    private BigDecimal accumulatedDepreciation;
    /** 净值 = 原值 − 累计折旧 */
    private BigDecimal netBookValue;
    /** 供应商 id */
    private Long supplierId;
    /** 供应商名称快照 */
    private String supplierName;
    /** 购入凭证号快照 */
    private String voucherNo;
    /** 处置日期 */
    private LocalDate disposalDate;
    /** 处置类型，本期只 SCRAP（设计 C6） */
    private String disposalType;
    /** 处置凭证号快照 */
    private String disposalVoucherNo;
    /** 对外映射位 */
    private String externalNo;

    /** 已计提月数（列表批量回填，不落库） */
    @TableField(exist = false)
    private Integer depreciatedMonths;
    /** 剩余可提月数 = 使用月数 − 已计提月数（列表批量回填，不落库） */
    @TableField(exist = false)
    private Integer remainingMonths;
    /** 报废时尚有几个月未计提（仅处置接口返回，用于前端提示「未提折旧不追补」） */
    @TableField(exist = false)
    private Integer pendingDepreciationMonths;
}
