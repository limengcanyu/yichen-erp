package com.yichen.finance.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ProductionVoucherPort;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.mapper.ProductionBackfillMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 历史生产流水补账（M41，见 {@code docs/production-cost-voucher-design.md} §5.6）。
 *
 * <p>为什么需要它：M41 之前 MES 完工/领料只动库存不记账。把这些流水纳入
 * {@code BOOKED_TRANS_TYPES} 白名单后，报表会把它们算作「已记账」，而 1405 一分没多，
 * 结果就是「补了账反而更不平」。补账接口按 MES 记录 id 把这些流水一次性补齐。
 *
 * <p>口径与 M37 核销补账一致：逐条提交、单条失败不影响其余、
 * <b>已关账期间单独计数跳过且不自动反关账</b>（反关账是财务决策，不是补账的副作用）。
 */
@Service
@RequiredArgsConstructor
public class ProductionBackfillService {

    static final String TRANS_IN = "MES_IN";
    static final String TRANS_OUT = "MES_OUT";
    static final String BIZ_RECEIPT = "PROD_RECEIPT";
    static final String BIZ_ISSUE = "PROD_ISSUE";

    private final ProductionBackfillMapper backfillMapper;
    private final FinVoucherMapper voucherMapper;
    private final ProductionVoucherPoster voucherPoster;

    public BackfillResult backfill() {
        List<ProductionBackfillMapper.ProductionFlowRow> rows = backfillMapper.selectUnbookedFlows();
        BackfillResult result = new BackfillResult();
        result.setTotal(rows.size());
        if (rows.isEmpty()) {
            return result;
        }
        // 已有凭证的记录先标出来：只用来区分「本次补了几张」与「早就有了」，
        // 真正的幂等仍由 FinanceService.post 的 biz_type + biz_id 兜底
        Set<String> done = new HashSet<>();
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, BIZ_RECEIPT, BIZ_ISSUE, "PROD_RETURN"))) {
            done.add(v.getBizType() + "#" + v.getBizId());
        }
        for (ProductionBackfillMapper.ProductionFlowRow row : rows) {
            boolean inbound = TRANS_IN.equals(row.getTransType());
            String bizType = inbound ? BIZ_RECEIPT : BIZ_ISSUE;
            if (done.contains(bizType + "#" + row.getBizId())) {
                result.setExisted(result.getExisted() + 1);
                continue;
            }
            BigDecimal amount = row.getAmount() == null ? BigDecimal.ZERO : row.getAmount();
            // 金额为 0：没有分录可写（物料从未建过成本）。必须单独计数而不是算 posted——
            // 否则每跑一次补账都显示「又补了 N 条」，看起来像重复记账（真机现有 3 条）
            if (amount.signum() == 0) {
                result.setSkippedZeroAmount(result.getSkippedZeroAmount() + 1);
                continue;
            }
            try {
                // 金额必须取绝对值：方向由 inbound 决定，符号只用于「是否为 0」的判断。
                // 直接把带符号净额（MES_OUT 为负）传下去，poster 的符号翻转会再翻一次，
                // 领料出库的 1405 分录会写成借方（真机实测差 3254.07 的双倍，见交付记录 9.2）
                // M86：完工也传材料分项，否则「补账路径」与「实时路径」口径分叉——
                // 同一个业务在两个入口产出两种凭证（坑 156 同族）
                voucherPoster.postProduction(new ProductionVoucherPort.ProductionVoucher(
                        bizType, row.getBizId(), "BACKFILL-" + row.getBizId(),
                        null, row.getVoucherDate(), amount.abs(),
                        inbound ? row.getMaterialCost() : null, inbound,
                        inbound ? "完工入库" : "领料出库"));
                done.add(bizType + "#" + row.getBizId());
                result.setPosted(result.getPosted() + 1);
            } catch (BusinessException e) {
                if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                    result.setSkippedPeriodClosed(result.getSkippedPeriodClosed() + 1);
                } else {
                    result.setFailed(result.getFailed() + 1);
                    result.getMessages().add(row.getTransType() + "#" + row.getBizId() + "：" + e.getMessage());
                }
            }
        }
        return result;
    }
}
