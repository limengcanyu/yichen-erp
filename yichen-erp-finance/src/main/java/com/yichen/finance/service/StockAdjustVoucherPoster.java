package com.yichen.finance.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.StockAdjustVoucherPort;
import com.yichen.finance.dto.VoucherPostRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 盘点盈亏 / 手工库存修正自动记账（M42，见 {@code docs/stock-adjust-voucher-design.md}）。
 *
 * <p>两条方向互为镜像，金额永远取库存流水的 {@code cost_amount}，不在这里重算：
 * <ul>
 *   <li>盘盈 / 修正增 → 借 1405 库存商品 / 贷 6602 管理费用；</li>
 *   <li>盘亏 / 修正减 → 借 6602 管理费用 / 贷 1405 库存商品。</li>
 * </ul>
 *
 * <p><b>方向只由 {@code increase} 决定，不看金额符号</b>：{@code amount} 恒为正。
 * M41 补账曾把带符号净额传下来，被这里的符号判断再翻一次，领料出库的 1405 分录写成了借方
 * （AGENTS.md 坑 44）。本类不提供「按符号判断」的入口，从类型上堵住这条路。
 *
 * <p>幂等由 {@code biz_type + biz_id} 唯一约束保证：重复审核、重复提交都不会多记一张。
 */
@Service
@RequiredArgsConstructor
public class StockAdjustVoucherPoster implements StockAdjustVoucherPort {

    private static final String STOCK = "1405";
    private static final String ADMIN_EXPENSE = "6602";

    private final FinanceService financeService;

    @Override
    public void postAdjust(StockAdjustVoucher voucher) {
        BigDecimal amount = voucher.amount() == null ? BigDecimal.ZERO : voucher.amount();
        // 金额为 0 没有分录可写：账实相符、物料无成本价、同单净额为 0 都会走到这里。
        // 不留空凭证，也不报错——库存本身已经动了，记账这一步只是没有金额可记（设计文档 C3）。
        if (amount.signum() == 0) {
            return;
        }
        BigDecimal abs = amount.abs();
        boolean debitStock = voucher.increase();

        String label = voucher.label() == null
                ? (voucher.increase() ? "盘盈" : "盘亏") : voucher.label();
        String summary = label + "-" + (voucher.bizNo() == null ? "" : voucher.bizNo());
        List<VoucherPostRequest.Line> lines = new ArrayList<>(2);
        lines.add(line(debitStock ? STOCK : ADMIN_EXPENSE, summary, abs, false));
        lines.add(line(debitStock ? ADMIN_EXPENSE : STOCK, summary, abs, true));

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(voucher.bizType());
        req.setBizId(voucher.bizId());
        req.setBizNo(voucher.bizNo());
        req.setVoucherDate(voucher.voucherDate());
        req.setRemark(label + "自动记账：" + (voucher.bizNo() == null ? "" : voucher.bizNo()));
        req.setLines(lines);
        try {
            financeService.post(req);
        } catch (BusinessException e) {
            // 期间已关账：不静默换期间、也不放弃记账，把话说清楚交给财务决定（M33/M37/M41 同款口径）
            if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                        "盘点/库存修正凭证日期所属期间已关账，本次" + label
                                + "不能记账；请先反关账或改由当期补录");
            }
            throw e;
        }
    }

    private VoucherPostRequest.Line line(String subjectCode, String summary, BigDecimal amount, boolean credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSubjectCode(subjectCode);
        line.setSummary(summary);
        if (credit) {
            line.setCreditAmount(amount);
        } else {
            line.setDebitAmount(amount);
        }
        return line;
    }
}
