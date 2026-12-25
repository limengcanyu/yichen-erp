package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ProductionSplitFixView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.mapper.ProductionSplitFixMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

/**
 * 生产成本口径订正（M86，见 {@code docs/receipt-cost-split-design.md} D6/D7）。
 *
 * <p>背景一句话：M41 起完工凭证一直是「借 1405 / 贷 5001 全额」，而领料只把材料借记 5001，
 * 于是 MES 按附加率估出来的工费在 5001 上从来没有借方 —— 5001 必然积出贷方余额（真机 −1,081.5604）。
 * M86 让新的完工按材料/工费拆行（{@link ProductionVoucherPoster}），历史那笔用这里的订正搬到 5002。
 *
 * <p>三条口径：
 * <ol>
 *   <li><b>订正额靠余额倒推</b>（{@code |balance5001|}），不是逐笔重算：65 笔历史完工根本没有材料分项，
 *       精确重算只能搬 24.00，等于没做。这是一次<b>会计判断</b>，所以接口把判断依据一起返回给人工确认。</li>
 *   <li><b>一期一张、可反做</b>：{@code biz_id = 年期序号}（{@code year*12+month}），靠
 *       {@code uk_fin_voucher_biz} 的部分唯一索引兜底；重跑＝先逻辑删除旧凭证再重建，反做＝逻辑删除。</li>
 *   <li><b>算余额时排除自己</b>（{@code PROD_SPLIT_FIX}）与历史误结转（{@code PERIOD_CLOSING}）——
 *       不排除就会「拿上次的订正额去订正下次」，越订越偏（{@link ProductionSplitFixMapper} 类注释）。</li>
 * </ol>
 *
 * <p><b>它不能修好存货低估</b>：{@code 5001+5002+5101} 的合计由流水决定，科目之间怎么搬都不改存货合计。
 * 订正只让「贷方余额看起来像账错」变成「差异科目上的差异」（设计 §1.3，不要在界面或文档里夸大）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductionSplitFixService {

    static final String SUBJECT_PRODUCTION = "5001";
    static final String SUBJECT_VARIANCE = "5002";
    static final String BIZ_SPLIT_FIX = VoucherBizType.PROD_SPLIT_FIX.name();

    private final ProductionSplitFixMapper fixMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;

    // ---------------------------------------------------------------- 订正 / 重算

    @Transactional
    public ProductionSplitFixView fix(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate periodEnd = ym.atEndOfMonth();
        LocalDate asOf = asOf(periodEnd);
        // 只拦「已关账」：关账后凭证日期落不进该期，post 会以 PERIOD_CLOSED 报错、报错文案却指不到原因。
        // 刻意不拦「期间未结束」——本月也可能要订正（历史完工早就落完账了），
        // 后续再发生的完工由重算覆盖（订正额按余额倒推，天然是累计口径）
        periodService.requireOpen(asOf);

        BigDecimal balance = scale(fixMapper.selectNetExcludingAdjust(SUBJECT_PRODUCTION, asOf));
        FinVoucher existing = findFixVoucher(bizIdOf(ym));
        if (balance.signum() >= 0) {
            String detail = existing == null
                    ? "5001 生产成本当前为 " + balance.toPlainString() + "（非贷方余额），无需订正"
                    : "5001 生产成本当前为 " + balance.toPlainString()
                            + "（非贷方余额），但期间 " + ym + " 已有订正凭证 " + existing.getDocNo()
                            + "；如需撤销请调 rollback";
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, detail);
        }

        BigDecimal fixAmount = balance.negate().setScale(4, RoundingMode.HALF_UP);
        boolean alreadyFixed = false;
        if (existing != null) {
            // 重算语义：先逻辑删旧凭证再按新余额重建（与 ProfitTransferService 反结转同手法）。
            // 不能置 VOID——VOID 会占住 uk_fin_voucher_biz 的部分唯一索引，重插直接撞。
            deleteVoucher(existing);
            alreadyFixed = true;
        }

        String summary = "生产成本口径订正-" + ym + "（历史完工工费认定为成本差异）";
        List<VoucherPostRequest.Line> lines = new ArrayList<>(2);
        lines.add(line(SUBJECT_PRODUCTION, summary, fixAmount, false));
        lines.add(line(SUBJECT_VARIANCE, summary, fixAmount, true));

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(BIZ_SPLIT_FIX);
        req.setBizId(bizIdOf(ym));
        req.setBizNo(ym.toString());
        req.setVoucherDate(asOf);
        req.setRemark("生产成本口径订正 " + ym + "：把 5001 的贷方余额 " + fixAmount.toPlainString()
                + " 重分类到 5002（不改存货合计，可反做）");
        req.setLines(lines);
        FinVoucher voucher = financeService.post(req);
        log.info("生产成本口径订正：{} 5001 余额 {} → 订正 {} → 凭证 {}",
                ym, balance.toPlainString(), fixAmount.toPlainString(), voucher.getDocNo());

        ProductionSplitFixView view = context(ym, periodEnd);
        view.setBalance5001(balance);
        view.setFixAmount(fixAmount);
        view.setVoucherId(voucher.getId());
        view.setVoucherNo(voucher.getDocNo());
        view.setVoucherDate(voucher.getVoucherDate());
        view.setAlreadyFixed(alreadyFixed);
        return view;
    }

    // ---------------------------------------------------------------- 反做

    @Transactional
    public ProductionSplitFixView rollback(String period) {
        YearMonth ym = parsePeriod(period);
        FinVoucher voucher = findFixVoucher(bizIdOf(ym));
        if (voucher == null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + ym + " 没有生产成本口径订正凭证，无需撤销");
        }
        deleteVoucher(voucher);
        log.info("生产成本口径订正撤销：{} 逻辑删除凭证 {}", ym, voucher.getDocNo());

        LocalDate periodEnd = ym.atEndOfMonth();
        LocalDate asOf = asOf(periodEnd);
        ProductionSplitFixView view = context(ym, periodEnd);
        view.setBalance5001(scale(fixMapper.selectNetExcludingAdjust(SUBJECT_PRODUCTION, asOf)));
        view.setVoucherNo(voucher.getDocNo());
        view.setVoucherDate(voucher.getVoucherDate());
        return view;
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 取数/记账的截止日：期末日，但不超过今天。
     *
     * <p>本月做订正时期末日还没到（12-25 订正 12 月 → 期末 12-31），若把凭证日期写成未来日期，
     * 「截至今天」的资负表根本看不到这张凭证，5001 仍显示 1,081.56 —— 用户会以为订正没生效。
     * 截至今天记账，之后发生的完工再由重算覆盖。
     */
    private LocalDate asOf(LocalDate periodEnd) {
        LocalDate today = LocalDate.now();
        return periodEnd.isAfter(today) ? today : periodEnd;
    }

    /** 判断依据（供人工确认「本期还有没有未完工领料」） */
    private ProductionSplitFixView context(YearMonth ym, LocalDate periodEnd) {
        ProductionSplitFixView view = new ProductionSplitFixView();
        view.setPeriod(ym.toString());
        var from = ym.atDay(1).atStartOfDay();
        var to = periodEnd.plusDays(1).atStartOfDay();
        BigDecimal issue = scale(fixMapper.selectIssueAmount(from, to));
        BigDecimal receipt = scale(fixMapper.selectReceiptAmount(from, to));
        BigDecimal split = scale(fixMapper.selectReceiptSplitAmount(from, to));
        view.setPeriodIssueAmount(issue);
        view.setPeriodReceiptAmount(receipt);
        view.setPeriodReceiptSplitAmount(split);
        view.setSplitAmountRatio(receipt.signum() == 0 ? BigDecimal.ZERO
                : split.divide(receipt, 4, RoundingMode.HALF_UP));
        return view;
    }

    /**
     * 订正凭证的幂等键：{@code year*12 + month}。
     *
     * <p>不能用 {@code fin_period.id}（结转损益那套）：{@code fin_period} 只在关过账时才有行，
     * 而订正恰恰要在期间还 OPEN 时做。年期序号与期间一一对应且稳定，重算能命中同一张。
     */
    private long bizIdOf(YearMonth ym) {
        return ym.getYear() * 12L + ym.getMonthValue();
    }

    private FinVoucher findFixVoucher(long bizId) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, BIZ_SPLIT_FIX)
                .eq(FinVoucher::getBizId, bizId)
                .last("LIMIT 1"));
    }

    /** 逻辑删除凭证与分录：不置 VOID（VOID 占唯一索引），与 ProfitTransferService 反结转一致 */
    private void deleteVoucher(FinVoucher voucher) {
        lineMapper.delete(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId()));
        voucherMapper.deleteById(voucher.getId());
    }

    private YearMonth parsePeriod(String period) {
        if (period == null || !period.trim().matches("\\d{4}-(0[1-9]|1[0-2])")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式必须为 yyyy-MM");
        }
        return YearMonth.parse(period.trim());
    }

    private VoucherPostRequest.Line line(String subjectCode, String summary, BigDecimal amount,
                                        boolean credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSubjectCode(subjectCode);
        line.setSummary(summary);
        if (credit) {
            line.setDebitAmount(BigDecimal.ZERO);
            line.setCreditAmount(amount);
        } else {
            line.setDebitAmount(amount);
            line.setCreditAmount(BigDecimal.ZERO);
        }
        return line;
    }

    private BigDecimal scale(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(4, RoundingMode.HALF_UP);
    }
}
