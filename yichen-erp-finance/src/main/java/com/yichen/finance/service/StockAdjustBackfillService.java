package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.StockAdjustVoucherPort;
import com.yichen.finance.dto.BackfillResult;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.mapper.StockAdjustBackfillMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 历史盘点 / 库存修正流水补账（M42，见 {@code docs/stock-adjust-voucher-design.md} §5.7）。
 *
 * <p>为什么需要它：M42 之前盘点盈亏与手工修正只动库存不记账。把它们纳入
 * {@code BOOKED_TRANS_TYPES} 白名单后，报表会把它们算作「已记账」，而 1405 一分没多，
 * 结果就是「补了账反而更不平」（AGENTS.md 坑 40）。补账接口一次性补齐。
 *
 * <p>口径与 M41 生产补账一致：逐条提交、单条失败不影响其余、
 * <b>已关账期间单独计数跳过且不自动反关账</b>、0 金额单列 {@code skippedZeroAmount}。
 */
@Service
@RequiredArgsConstructor
public class StockAdjustBackfillService {

    static final String BIZ_CHECK = "INV_CHECK";
    static final String BIZ_MANUAL = "MANUAL_ADJUST";

    private final StockAdjustBackfillMapper backfillMapper;
    private final FinVoucherMapper voucherMapper;
    private final StockAdjustVoucherPoster voucherPoster;

    public BackfillResult backfill() {
        List<StockAdjustBackfillMapper.StockAdjustFlowRow> rows = backfillMapper.selectUnbookedFlows();
        BackfillResult result = new BackfillResult();
        result.setTotal(rows.size());
        if (rows.isEmpty()) {
            return result;
        }
        // 已有凭证先标出来：只用于区分「本次补了几张」与「早就有了」，
        // 真正的幂等仍由 FinanceService.post 的 biz_type + biz_id 兜底
        Set<String> done = new HashSet<>();
        for (FinVoucher v : voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .in(FinVoucher::getBizType, BIZ_CHECK, BIZ_MANUAL))) {
            done.add(v.getBizType() + "#" + v.getBizId());
        }
        for (StockAdjustBackfillMapper.StockAdjustFlowRow row : rows) {
            if (done.contains(row.getBizType() + "#" + row.getBizId())) {
                result.setExisted(result.getExisted() + 1);
                continue;
            }
            BigDecimal amount = row.getAmount() == null ? BigDecimal.ZERO : row.getAmount();
            // 金额为 0：没有分录可写（账实相符 / 物料无成本价 / 同单净额为 0）。
            // 必须单独计数而不是算 posted——否则每跑一次都显示「又补了 N 条」，像重复记账（M41 坑 45）
            if (amount.signum() == 0) {
                result.setSkippedZeroAmount(result.getSkippedZeroAmount() + 1);
                continue;
            }
            boolean increase = amount.signum() > 0;
            String label = BIZ_CHECK.equals(row.getBizType())
                    ? (increase ? "盘盈" : "盘亏")
                    : (increase ? "库存修正增" : "库存修正减");
            try {
                // 金额必须取绝对值：方向由 increase 决定。直接把带符号净额传下去，
                // poster 会按符号再判一次方向，分录会写反（M41 坑 44 的翻版）
                voucherPoster.postAdjust(new StockAdjustVoucherPort.StockAdjustVoucher(
                        row.getBizType(), row.getBizId(), "BACKFILL-" + row.getBizId(),
                        row.getVoucherDate(), amount.abs(), increase, label));
                done.add(row.getBizType() + "#" + row.getBizId());
                result.setPosted(result.getPosted() + 1);
            } catch (BusinessException e) {
                if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                    result.setSkippedPeriodClosed(result.getSkippedPeriodClosed() + 1);
                } else {
                    result.setFailed(result.getFailed() + 1);
                    result.getMessages().add(row.getBizType() + "#" + row.getBizId() + "：" + e.getMessage());
                }
            }
        }
        return result;
    }
}
