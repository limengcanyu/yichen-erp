package com.yichen.common.spi;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 生产领料 / 完工入库的记账出口（M41）。
 *
 * <p>方向说明与 {@link CostAdjustVoucherPort} 一致：openapi 与 finance 都是业务模块，不能互相依赖，
 * 所以接口放 common，finance 提供实现，openapi 用 {@code ObjectProvider} 可选注入；
 * 没有 finance 时降级为「只动库存不记账」，而不是启动失败。</p>
 *
 * <p>分录口径（设计文档 §4.2）：
 * <ul>
 *   <li>领料出库：借 5001 生产成本 / 贷 1405 库存商品</li>
 *   <li>完工入库：借 1405 库存商品 / 贷 5001 生产成本</li>
 * </ul>
 * 金额为负（红冲）时方向自动翻转。</p>
 */
public interface ProductionVoucherPort {

    /**
     * 为一次生产出入库记一张凭证。
     *
     * <p>幂等由 {@code bizType + bizId} 保证：{@code bizId} 必须是 <b>MES 业务记录 id</b>，
     * 不是库存流水 id——跨批 FIFO 领料会写多条流水，用流水 id 会生成多张凭证（设计文档 C3）。</p>
     */
    void postProduction(ProductionVoucher voucher);

    /**
     * @param bizType     凭证业务类型：{@code PROD_ISSUE} 领料 / {@code PROD_RECEIPT} 完工 / {@code PROD_RETURN} 退料
     * @param bizId       MES 业务记录 id（幂等键）
     * @param bizNo       单据号，用于凭证号与摘要（外部单号，缺失时为 ERP 内部单号）
     * @param workOrderNo MES 工单号，写进摘要便于按工单追溯
     * @param voucherDate 记账日期
     * @param amount      出入库金额 = 库存流水的 cost_amount（跨批为合计），可正可负
     * @param materialCost 完工入库的<b>材料部分</b>（M86）：来自 {@code inv_transaction.material_cost_amount}。
     *                     null / ≤0 表示这笔流水没有材料分项（历史流水、或工单成本未归集按默认价暂估），
     *                     poster 按「整额当材料」处理、不拆行。领料与退料恒为 null。
     * @param receipt     true = 库存增加（借 1405）；false = 库存减少（借 5001）。退料虽然是「入库接口」，
     *                    但它是领料的反向，方向与完工入库相同，靠 {@code label} 区分业务名
     * @param label       摘要前缀：完工入库 / 退料入库 / 领料出库
     */
    record ProductionVoucher(String bizType, Long bizId, String bizNo, String workOrderNo,
                             LocalDate voucherDate, BigDecimal amount, BigDecimal materialCost,
                             boolean receipt, String label) {
    }
}
