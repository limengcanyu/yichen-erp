package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.spi.StockOpeningGlPort;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 期初凭证里的存货金额（M54）：给 inventory 的期初库存单做总账勾稽。
 *
 * <p>只看 {@code biz_type='OPENING'} 的凭证，且存货科目是<b>一组</b>而不是一个——
 * M53 起 {@code 1403 原材料} 与 {@code 1405 库存商品} 并存，只认 1405 会让原材料期初
 * 静默漏掉（AGENTS.md 坑 66「把存货当成一个科目」的同类）。
 *
 * <p>方向：资产科目，取「借 − 贷」。期初凭证贷方记存货没有业务含义，但求和口径统一按借方净额算，
 * 出现负数说明用户录错了方向，交给界面提示而不是在这里纠正。
 */
@Service
@RequiredArgsConstructor
public class StockOpeningGlAdapter implements StockOpeningGlPort {

    /** 存货科目的单一来源；report 侧的估值对账也认这一组 */
    public static final Set<String> STOCK_SUBJECTS = Set.of("1403", "1405");

    private static final String VOUCHER_POSTED = "POSTED";

    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;

    @Override
    public BigDecimal openingStockAmount(LocalDate asOf) {
        List<FinVoucher> vouchers = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_OPENING)
                .eq(FinVoucher::getStatus, VOUCHER_POSTED)
                .le(FinVoucher::getVoucherDate, asOf));
        if (vouchers.isEmpty()) {
            return BigDecimal.ZERO;
        }
        List<Long> ids = vouchers.stream().map(FinVoucher::getId).toList();
        List<FinVoucherLine> lines = lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .in(FinVoucherLine::getVoucherId, ids)
                .in(FinVoucherLine::getSubjectCode, STOCK_SUBJECTS));
        BigDecimal net = BigDecimal.ZERO;
        for (FinVoucherLine line : lines) {
            net = net.add(nz(line.getDebitAmount())).subtract(nz(line.getCreditAmount()));
        }
        return net;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
