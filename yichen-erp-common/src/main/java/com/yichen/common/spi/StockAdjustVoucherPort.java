package com.yichen.common.spi;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 盘点盈亏 / 手工库存修正的记账出口（M42）。
 *
 * <p>依赖方向与 M41 的 {@link ProductionVoucherPort} 一致：inventory 与 finance 都是业务模块，
 * 不能互相依赖，所以接口放 common，finance 提供实现，inventory 用 {@code ObjectProvider}
 * 可选注入；没有 finance 时降级为「只动库存不记账」，而不是启动失败。</p>
 *
 * <p>分录口径（设计文档 §4.2）：
 * <ul>
 *   <li>盘盈 / 修正增：借 1405 库存商品 / 贷 6602 管理费用</li>
 *   <li>盘亏 / 修正减：借 6602 管理费用 / 贷 1405 库存商品</li>
 * </ul>
 * 一步进损益，不建 {@code 1901 待处理财产损溢}（对标 SAP {@code MI07}、Oracle、Odoo；
 * 用友/金蝶的两段式前提是「有核销单与核销审批流」，本系统没有，见设计文档 §2）。</p>
 */
public interface StockAdjustVoucherPort {

    /**
     * 为一次盘点差异 / 库存修正记一张凭证。
     *
     * <p>幂等由 {@code bizType + bizId} 保证：
     * <ul>
     *   <li>盘点 → {@code bizType=INV_CHECK}、{@code bizId=盘点单 id}（同单多行按净额合并）；</li>
     *   <li>手工修正 → {@code bizType=MANUAL_ADJUST}、{@code bizId=库存流水 id}
     *       （{@code MANUAL_ADJUST} 没有业务单据，一笔修正恰好一条流水）。</li>
     * </ul>
     */
    void postAdjust(StockAdjustVoucher voucher);

    /**
     * @param bizType     凭证业务类型：{@code INV_CHECK} 盘点 / {@code MANUAL_ADJUST} 手工修正
     * @param bizId       幂等键：盘点单 id / 流水 id
     * @param bizNo       单据号（盘点单号；手工修正为 null），写进凭证号与摘要
     * @param voucherDate 记账日期
     * @param amount      影响金额，<b>恒为正数</b>——方向只由 {@code increase} 决定。
     *                    带符号金额在「聚合 → 记账」链路上会被再判一次方向（M41 坑 44 就是这么翻的）
     * @param increase    true = 存货增加（盘盈 / 修正增）；false = 存货减少（盘亏 / 修正减）
     * @param label       摘要前缀：盘盈 / 盘亏 / 库存修正增 / 库存修正减
     */
    record StockAdjustVoucher(String bizType, Long bizId, String bizNo, LocalDate voucherDate,
                              BigDecimal amount, boolean increase, String label) {
    }
}
