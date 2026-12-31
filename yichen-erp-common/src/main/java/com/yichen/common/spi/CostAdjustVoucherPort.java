package com.yichen.common.spi;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 成本重估单的记账出口（M21-C-1）。
 *
 * <p>方向说明：inventory 是被 purchase / openapi 依赖的底层模块，不该反向依赖 finance。
 * 所以接口放 common，finance 提供实现，inventory 用 {@code ObjectProvider} 可选注入；
 * 单独跑 inventory 模块（无 finance）时降级为「只改存货不记账」，而不是启动失败。</p>
 */
public interface CostAdjustVoucherPort {

    /**
     * 为一张已生效的成本重估单记一张凭证（幂等：同 adjustId 只会生成一次）。
     *
     * @param voucher 两段差额：在手（进 1405）与已实现（进 6401），对方科目 5001
     */
    void postCostAdjust(CostAdjustVoucher voucher);

    /**
     * 某科目「截至某日」的累计余额（借方为正，只算 POSTED、未删除凭证）。
     *
     * <p>M87 差异结转要用它拿 5002 的累计余额：inventory 不能直接读 {@code fin_*} 表
     * （业务模块之间不互相依赖），所以走本 port。缺实现时返回 {@code null}，
     * 调用方按「无法取得余额 → 拒绝结转」处理，而不是当成 0 静默跳过。
     *
     * @param subjectCode 科目编码（目前只有 5002 调用）
     * @param toDate      截止日（含）
     */
    default BigDecimal debitBalanceUntil(String subjectCode, LocalDate toDate) {
        return null;
    }

    /**
     * 某会计期间是否已关账。
     *
     * <p>M87 差异结转要拦「关账后改历史期间」：关账后重估会往已结的期间塞凭证，
     * 让已出的报表与账面不符（M59-B 的同一条守卫）。
     * 缺实现时返回 {@code false}——但此时 {@link #debitBalanceUntil} 也为 {@code null}，
     * 结转会在取余额那一步就拒绝，不会漏过。
     */
    default boolean periodClosed(String period) {
        return false;
    }

    /**
     * 某科目在某个凭证业务类型上的「截至某日累计」借/贷发生额（M127 差异结转口径闸门）。
     *
     * <p>为什么需要它：结转前要判「5002 的账面余额可不可信」，得把余额拆成「分配 / 重估 / 完工贷记 /
     * 口径订正」四段，而其中三段只有凭证侧知道。inventory 不能直接读 {@code fin_*} 表，
     * 所以仍走本端口。缺实现时返回 {@code null}，调用方必须**拒绝结转**而不是当成 0 放行。
     *
     * <p>口径：只算 {@code POSTED} 且凭证与分录都未逻辑删除的行——与
     * {@link #debitBalanceUntil} 同源，保证「拆出来的几段之和 == 余额」这条恒等式成立。
     *
     * @param subjectCode 科目编码（5002）
     * @param bizType     凭证业务类型，取 {@code v.biz_type}（如 {@code OVERHEAD_ALLOC}）
     * @param toDate      截止日（含）
     */
    default SubjectAmount subjectAmountUntil(String subjectCode, String bizType, LocalDate toDate) {
        return null;
    }

    /** 借/贷发生额（各段独立累加，调用方自己判断哪一边有意义） */
    record SubjectAmount(BigDecimal debit, BigDecimal credit) {
    }

    /**
     * 某科目在某个凭证业务类型上「按凭证单号」的净额（贷 − 借），M129 重估两侧对照用。
     *
     * <p>为什么需要按 biz_no 拆：M129 要把「重估单应记（diff + realized）」逐张与凭证对上，
     * 只有总额对不上时才知道是哪几张单出了问题。口径与 {@link #subjectAmountUntil} 同源。
     * 缺实现返回空 map，调用方必须按「对照不可用」处理，不能当 0（坑 222 的反面）。
     */
    default java.util.Map<String, BigDecimal> subjectNetByBizNo(String subjectCode, String bizType,
                                                                LocalDate toDate) {
        return java.util.Map.of();
    }

    /**
     * 某凭证业务类型下「已有凭证」的单号集合（不限科目，M129）。
     *
     * <p>用途是把两种完全不同的缺口分开：<b>一张凭证都没有</b>（要补凭证）与
     * <b>有凭证但记到别的科目</b>（真机 {@code CA20261218-006} 写成 {@code 借 5001}，要订正对方科目）。
     * 只用「5002 净额」判会把这后一种误判成「缺凭证」。
     */
    default java.util.Set<String> bizNosWithVoucher(String bizType, LocalDate toDate) {
        return java.util.Set.of();
    }

    /**
     * M129 对方科目订正：补一张 {@code 借 5002 / 贷 5001} 的订正凭证。
     *
     * <p>只动这 7.40 的历史旧口径错（M86 前重估把对方科目记到 5001），<b>不删不改原凭证</b>
     * （审计要留痕，坑 18）。幂等键用「负数 adjustId」：凭证 biz_type 仍是 {@code COST_ADJUST}
     * 以便进 5002 各口径统计，biz_id 取 {@code -adjustId} 避免与正单撞唯一索引。
     */
    default void postCounterSubjectFix(Long adjustId, String docNo, BigDecimal amount, LocalDate voucherDate) {
    }

    /**
     * @param adjustId      成本重估单 id（凭证 biz_id）
     * @param docNo         重估单号 CA…（凭证 biz_no）
     * @param workOrderNo   MES 工单号
     * @param voucherDate   记账日期
     * @param stockDiff     在手差额 = (新单价 − 原入库单价) × 在手量，可正可负
     * @param realizedDiff  已实现差额 = (新单价 − 原入库单价) × 已出库数量，可正可负
     */
    record CostAdjustVoucher(Long adjustId, String docNo, String workOrderNo, LocalDate voucherDate,
                             BigDecimal stockDiff, BigDecimal realizedDiff) {
    }
}
