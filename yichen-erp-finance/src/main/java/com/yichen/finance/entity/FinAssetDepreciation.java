package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 固定资产月度折旧明细（M39，一资产一期间一行）。
 * <p>反计提走逻辑删除，唯一索引 uk_fin_asset_dep_period 带 deleted 条件（同 M33 反结转的坑）。
 * <p>status 恒为 POSTED（存在即有效），保留字段是为了与 BaseEntity 一致。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_asset_depreciation")
public class FinAssetDepreciation extends BaseEntity {

    private Long assetId;
    /** 资产编号快照，列表不必回关联查询 */
    private String assetDocNo;
    /** 资产名称快照 */
    private String assetName;
    /** 会计期间 yyyy-MM */
    private String period;
    /** 本期折旧额；最后一期取「剩余应提」补差，保证累计恰好等于 原值−残值 */
    private BigDecimal depreciationAmount;
    /** 计提后累计折旧 */
    private BigDecimal accumulatedAfter;
    /** 计提后净值 */
    private BigDecimal netBookValueAfter;
    /** 折旧凭证号快照 */
    private String voucherNo;
}
