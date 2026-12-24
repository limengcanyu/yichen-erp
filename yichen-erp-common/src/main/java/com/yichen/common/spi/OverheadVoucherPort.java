package com.yichen.common.spi;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 制造费用归集与分配的记账出口（M59-B）。
 *
 * <p>方向说明：归集单与分配批次的业务在 {@code yichen-erp-inventory}（生产成本与库存成本是一件事），
 * 凭证要落 {@code yichen-erp-finance}，而业务模块之间不互相依赖。所以接口放 common，
 * finance 提供实现，inventory 用 {@code ObjectProvider} 可选注入——与 M54 的
 * {@link StockOpeningGlPort}、M21 的 {@link CostAdjustVoucherPort} 同一范式。</p>
 *
 * <p>科目方向由 finance 侧决定（借方科目、贷方科目是会计知识，不是库存知识）：
 * 归集 = 借 5101 制造费用 / 贷 明细科目；分配 = 借 5002 生产成本差异 / 贷 5101。</p>
 */
public interface OverheadVoucherPort {

    /**
     * 归集单过账：借 5101 / 贷 每条明细的费用科目。
     *
     * @param voucher 归集单 id 是凭证 biz_id（幂等）
     * @return 实际落库的凭证（重复过账返回既有那张，不报错也没有新凭证）
     */
    VoucherRef postCollect(CollectVoucher voucher);

    /**
     * 分配过账：借 5002 / 贷 5101，金额 = 归集单合计。
     */
    VoucherRef postAllocation(AllocationVoucher voucher);

    /** 冲销一张凭证（红冲用原凭证的 VOID，不另造红字凭证） */
    void voidVoucher(Long voucherId);

    /**
     * 某科目在指定期间的本期余额（借方为正）。
     * <p>归集单视图用它回答「5101 上到底挂了多少，和我这张单对不对得上」（设计 D16）。
     */
    BigDecimal periodDebitBalance(String subjectCode, String period);

    /** 期间是否已关账（归集/分配/冲销都要先过这一关，设计 D11） */
    boolean periodClosed(String period);

    /** 凭证引用：回填到单据上，让用户能顺着单号查账 */
    record VoucherRef(Long voucherId, String docNo) {
    }

    /**
     * @param periodId 归集单 id
     * @param docNo    归集单号 OH…（凭证 biz_no）
     * @param period   期间 yyyy-MM
     * @param lines    明细：科目 + 金额 + 摘要
     */
    record CollectVoucher(Long periodId, String docNo, String period, List<CollectLine> lines) {
    }

    record CollectLine(String subjectCode, BigDecimal amount, String summary) {
    }

    /**
     * @param allocationId 分配批次 id
     * @param docNo        分配单号 OA…
     * @param period       期间
     * @param amount       分配总额（= 归集单合计）
     * @param voucherDate  记账日期：分配期间最后一天与今天取早（M51 的「不能晚于今天」）
     */
    record AllocationVoucher(Long allocationId, String docNo, String period, BigDecimal amount,
                             LocalDate voucherDate) {
    }
}
