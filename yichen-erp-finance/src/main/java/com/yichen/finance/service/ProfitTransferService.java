package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ClosingView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 期末结转损益：把损益科目（INCOME / EXPENSE）截至期末的累计余额结平到 4103 本年利润。
 * <p>设计见 docs/profit-transfer-design.md。三条口径：
 * <ol>
 *   <li>结转额取「截至期末的累计余额」而不是「本期发生额」——系统没有期初余额体系，累计法对漏结转的历史期也自洽；</li>
 *   <li>一张凭证承载所有损益科目（biz_type=PERIOD_CLOSING、biz_id=fin_period.id），靠 uk_fin_voucher_biz 保证一期一张；</li>
 *   <li>反结转做逻辑删除，不是置 VOID——VOID 会占住部分唯一索引，让「重新结转」直接撞索引。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfitTransferService {

    /** 结转目标科目：4103 本年利润（V43 种子） */
    static final String YEAR_PROFIT_CODE = "4103";
    /**
     * 结转范围：<b>科目编码 6 开头</b>（损益类），不是 category。
     * <p>5001 生产成本 / 5002 生产成本差异 的 category 也是 EXPENSE（借增方向），但它们是成本类（在制品）：
     * 结转把它们转进 4103 会让在制品归零、下期成本凭空消失，资产端存货与权益端本年利润同时错（M41 改 5001 语义后引入，M51-B 修）。
     */
    private static final String PROFIT_LOSS_PREFIX = "6";
    private static final int IN_CHUNK = 500;

    private final FinPeriodService periodService;
    private final FinanceService financeService;
    private final FinAccountMapper accountMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;

    // ---------------------------------------------------------------- 结转

    @Transactional
    public ClosingView transfer(String period) {
        FinPeriod row = periodService.requireClosed(period, "请先关账再结转损益：" + period);
        LocalDate periodEnd = periodEndOf(period);
        FinVoucher existing = findClosingVoucher(row.getId());
        if (existing != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + period + " 已存在结转凭证 " + existing.getDocNo() + "（" + statusText(existing.getStatus())
                            + "），如需重结请先反结转");
        }

        List<FinAccount> accounts = accountMapper.selectList(new LambdaQueryWrapper<FinAccount>()
                        .eq(FinAccount::getStatus, "ENABLED")
                        .orderByAsc(FinAccount::getCode)).stream()
                .filter(a -> a.getCode() != null && a.getCode().startsWith(PROFIT_LOSS_PREFIX))
                .collect(Collectors.toList());
        if (accounts.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "期间 " + period + " 无损益可结转");
        }
        Map<String, BigDecimal> netMap = netDebitBySubject(periodEnd,
                accounts.stream().map(FinAccount::getCode).collect(Collectors.toList()));

        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        BigDecimal debitSum = BigDecimal.ZERO;
        BigDecimal creditSum = BigDecimal.ZERO;
        for (FinAccount account : accounts) {
            BigDecimal net = netMap.getOrDefault(account.getCode(), BigDecimal.ZERO)
                    .setScale(4, RoundingMode.HALF_UP);
            if (net.signum() == 0) {
                continue;
            }
            VoucherPostRequest.Line line = new VoucherPostRequest.Line();
            line.setSummary("期末结转损益 " + period);
            line.setSubjectCode(account.getCode());
            if (net.signum() > 0) {
                // 借方余额（费用类）→ 结在贷方
                line.setDebitAmount(BigDecimal.ZERO);
                line.setCreditAmount(net);
                creditSum = creditSum.add(net);
            } else {
                // 贷方余额（收入类）→ 结在借方
                BigDecimal amount = net.negate();
                line.setDebitAmount(amount);
                line.setCreditAmount(BigDecimal.ZERO);
                debitSum = debitSum.add(amount);
            }
            lines.add(line);
        }
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + period + " 无损益可结转（损益科目累计余额均为 0）");
        }
        // 4103 承接净额，同时吸收四舍五入尾差：借贷差额全部由本年利润承担，保证整张凭证平衡
        BigDecimal diff = debitSum.subtract(creditSum);
        if (diff.signum() != 0) {
            VoucherPostRequest.Line profit = new VoucherPostRequest.Line();
            profit.setSummary("期末结转损益 " + period);
            profit.setSubjectCode(YEAR_PROFIT_CODE);
            if (diff.signum() > 0) {
                // 借方多 = 净利 → 贷本年利润
                profit.setDebitAmount(BigDecimal.ZERO);
                profit.setCreditAmount(diff);
            } else {
                profit.setDebitAmount(diff.negate());
                profit.setCreditAmount(BigDecimal.ZERO);
            }
            lines.add(profit);
        }

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(FinanceService.BIZ_TYPE_PERIOD_CLOSING);
        req.setBizId(row.getId());
        req.setBizNo(period);
        req.setVoucherDate(periodEnd);
        req.setRemark("期末结转损益 " + period + "（损益科目余额结平至 4103）");
        req.setLines(lines);
        FinVoucher voucher = financeService.post(req);
        log.info("期末结转损益：{} 生成凭证 {}，分录 {} 条", period, voucher.getDocNo(), lines.size());
        return toView(period, voucher);
    }

    // ---------------------------------------------------------------- 反结转

    @Transactional
    public ClosingView rollback(String period) {
        FinPeriod row = periodService.requireClosed(period, "请先关账再反结转损益：" + period);
        FinVoucher voucher = findClosingVoucher(row.getId());
        if (voucher == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "期间 " + period + " 未结转损益，无需反结转");
        }
        String latest = latestClosingPeriod();
        if (!period.equals(latest)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只能反结转最近一个已结转期间（当前为 " + latest + "），更早期间请依次反结转");
        }
        // 逆向守卫：该年度已年度结转则必须先反年结——重算损益会让 4103 时点余额与年结凭证金额脱节
        int year = Integer.parseInt(period.substring(0, 4));
        if (voucherMapper.countYearClosing(year) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    year + " 已年度结转，请先反年结 " + year + " 再反结转损益");
        }
        // 逻辑删除而非置 VOID：见类注释第 3 条
        lineMapper.delete(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId()));
        voucherMapper.deleteById(voucher.getId());
        log.info("反结转损益：{} 逻辑删除凭证 {}", period, voucher.getDocNo());
        return status(period);
    }

    // ---------------------------------------------------------------- 查询

    public ClosingView status(String period) {
        ClosingView view = new ClosingView();
        view.setPeriod(period);
        FinPeriod row = periodService.findByPeriod(period);
        if (row == null) {
            return view;
        }
        FinVoucher voucher = findClosingVoucher(row.getId());
        return voucher == null ? view : toView(period, voucher);
    }

    // ---------------------------------------------------------------- 内部

    private FinVoucher findClosingVoucher(Long periodId) {
        if (periodId == null) {
            return null;
        }
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING)
                .eq(FinVoucher::getBizId, periodId)
                .last("LIMIT 1"));
    }

    private String latestClosingPeriod() {
        return voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                        .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_PERIOD_CLOSING))
                .stream()
                .filter(v -> v.getVoucherDate() != null)
                .map(v -> FinPeriodService.periodOf(v.getVoucherDate()))
                .max(String::compareTo)
                .orElse(null);
    }

    /**
     * 损益科目「截至 endDate 的累计借方净额」（Σ借 − Σ贷）。
     * 正数 = 借方余额（费用类），负数 = 贷方余额（收入类）。
     * 不做 join：租户拦截器会给 join 的每张表拼条件，两张表都有 tenant_id 时易歧义（见 AGENTS.md M29 教训）。
     */
    private Map<String, BigDecimal> netDebitBySubject(LocalDate endDate, List<String> codes) {
        List<FinVoucher> vouchers = voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .select(FinVoucher::getId)
                .eq(FinVoucher::getStatus, "POSTED")
                .le(FinVoucher::getVoucherDate, endDate));
        Map<String, BigDecimal> net = new HashMap<>();
        if (vouchers.isEmpty()) {
            return net;
        }
        List<Long> ids = vouchers.stream().map(FinVoucher::getId).collect(Collectors.toList());
        for (int i = 0; i < ids.size(); i += IN_CHUNK) {
            List<Long> chunk = ids.subList(i, Math.min(i + IN_CHUNK, ids.size()));
            List<FinVoucherLine> lines = lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                    .in(FinVoucherLine::getVoucherId, chunk)
                    .in(FinVoucherLine::getSubjectCode, codes));
            for (FinVoucherLine line : lines) {
                BigDecimal debit = line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount();
                BigDecimal credit = line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount();
                net.merge(line.getSubjectCode(), debit.subtract(credit), BigDecimal::add);
            }
        }
        return net;
    }

    private ClosingView toView(String period, FinVoucher voucher) {
        ClosingView view = new ClosingView();
        view.setPeriod(period);
        view.setClosingStatus(voucher.getStatus());
        view.setVoucherNo(voucher.getDocNo());
        view.setVoucherDate(voucher.getVoucherDate());
        view.setTotalAmount(voucher.getTotalDebit() == null ? BigDecimal.ZERO : voucher.getTotalDebit());
        view.setLineCount(lineMapper.selectCount(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())).intValue());
        return view;
    }

    private LocalDate periodEndOf(String period) {
        return YearMonth.parse(period.trim(), FinPeriodService.PERIOD_FMT).atEndOfMonth();
    }

    private String statusText(String status) {
        return "VOID".equals(status) ? "已冲销" : "已记账";
    }
}
