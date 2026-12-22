package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.CashFlowRow;
import com.yichen.finance.dto.CashFlowSection;
import com.yichen.finance.dto.CashFlowView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 现金流量表（直接法）。
 *
 * <p>五条口径（最容易被改坏，见 docs/cash-flow-design.md §2）：
 * <ol>
 *   <li><b>C1</b> 现金流 = 含现金科目（{@code fin_account.is_cash}）的凭证，按<b>对方科目</b>归类；
 *       {@code cashNet = Σ借 − Σ贷 over 现金分录}，为 0 的整张跳过（账户内部划转不是现金流）。</li>
 *   <li><b>C2</b> 一笔现金流按非现金分录的金额占比拆到各项目，最后一项补差消除舍入。</li>
 *   <li><b>C3</b> 归类挂在非现金科目上（{@code cash_flow_category} + {@code cash_flow_item}）；
 *       没配归类的进 {@code unmapped}，金额仍计入净增加额——不能静默丢。</li>
 *   <li><b>C4</b> {@code OPENING} 期初凭证不是现金流（{@code biz_type <> 'OPENING'}），
 *       但它的现金余额要算进期初：期初现金 = {@code voucher_date < from} 的现金余额
 *       + 日期落在区间内的 OPENING 现金净额；期末现金 = {@code voucher_date ≤ to} 的现金余额。</li>
 *   <li><b>C5</b> 三节净额 + 未归类合计 == 期末现金 − 期初现金；不平照实返回 diff，不抛异常。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class CashFlowService {

    private static final String OPERATING = "OPERATING";
    private static final String INVESTING = "INVESTING";
    private static final String FINANCING = "FINANCING";
    private static final List<String> CATEGORIES = List.of(OPERATING, INVESTING, FINANCING);

    private static final Map<String, String> CATEGORY_NAMES = Map.of(
            OPERATING, "经营活动产生的现金流量",
            INVESTING, "投资活动产生的现金流量",
            FINANCING, "筹资活动产生的现金流量");

    /**
     * 准则顺序。配置了不在列表里的自定义项目名，追加到该节末尾（按名称排序），
     * 不让它因为「没在列表里」而消失。
     */
    private static final Map<String, List<String>> ITEM_ORDER = Map.of(
            OPERATING, List.of(
                    "销售商品、提供劳务收到的现金",
                    "收到的税费返还",
                    "收到其他与经营活动有关的现金",
                    "购买商品、接受劳务支付的现金",
                    "支付给职工以及为职工支付的现金",
                    "支付的各项税费",
                    "支付其他与经营活动有关的现金"),
            INVESTING, List.of(
                    "收回投资收到的现金",
                    "取得投资收益收到的现金",
                    "处置固定资产、无形资产和其他长期资产收回的现金净额",
                    "购建固定资产、无形资产和其他长期资产支付的现金",
                    "投资支付的现金",
                    "支付其他与投资活动有关的现金"),
            FINANCING, List.of(
                    "吸收投资收到的现金",
                    "取得借款收到的现金",
                    "收到其他与筹资活动有关的现金",
                    "偿还债务支付的现金",
                    "分配股利、利润或偿付利息支付的现金",
                    "支付其他与筹资活动有关的现金"));

    private static final int IN_CHUNK = 500;
    private static final int SCALE = 4;
    /** 平衡判定容差：小于半分钱就算平（4 位小数下的舍入余量） */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.0001");

    private final FinAccountMapper accountMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinanceService financeService;
    private final CashFlowIndirectService indirectService;

    public CashFlowView report(LocalDate from, LocalDate to) {
        if (from == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定报表起始日 from");
        }
        LocalDate end = to == null ? LocalDate.now() : to;
        if (from.isAfter(end)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "起始日不能晚于截止日");
        }

        List<FinAccount> accounts = accountMapper.selectList(null);
        Map<String, FinAccount> byCode = accounts.stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));
        Set<String> cashCodes = accounts.stream()
                .filter(a -> Boolean.TRUE.equals(a.getIsCash()))
                .map(FinAccount::getCode)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<String, BigDecimal> itemAmount = new LinkedHashMap<>();
        Map<String, String> itemCategory = new HashMap<>();
        Map<String, BigDecimal> unmappedAmount = new LinkedHashMap<>();

        allocateVouchers(from, end, cashCodes, byCode, itemAmount, itemCategory, unmappedAmount);

        List<CashFlowSection> sections = buildSections(itemAmount, itemCategory);
        BigDecimal sectionNet = sections.stream()
                .map(CashFlowSection::getNet).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal unmappedNet = unmappedAmount.values().stream()
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal netIncrease = sectionNet.add(unmappedNet);

        BigDecimal openingCash = cashBalanceAsOf(cashCodes, from.minusDays(1))
                .add(openingVoucherCash(from, end, cashCodes));
        BigDecimal closingCash = cashBalanceAsOf(cashCodes, end);
        BigDecimal diff = netIncrease.subtract(closingCash.subtract(openingCash));

        CashFlowView view = new CashFlowView();
        view.setFrom(from);
        view.setTo(end);
        view.setSections(sections);
        view.setNetIncrease(scale(netIncrease));
        view.setOpeningCash(scale(openingCash));
        view.setClosingCash(scale(closingCash));
        view.setDiff(scale(diff));
        view.setBalanced(diff.abs().compareTo(TOLERANCE) < 0);
        view.setUnmapped(buildUnmapped(unmappedAmount, byCode));

        BigDecimal operatingNet = sections.stream()
                .filter(s -> OPERATING.equals(s.getCategory()))
                .map(CashFlowSection::getNet)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        view.setIndirect(indirectService.build(from, end, operatingNet));
        return view;
    }

    // ---------------------------------------------------------------- 现金流分摊

    /** 逐张凭证算现金净额，按对方科目占比拆到现金流量项目（C1 + C2 + C3） */
    private void allocateVouchers(LocalDate from, LocalDate to,
                                  Set<String> cashCodes, Map<String, FinAccount> byCode,
                                  Map<String, BigDecimal> itemAmount,
                                  Map<String, String> itemCategory,
                                  Map<String, BigDecimal> unmappedAmount) {
        if (cashCodes.isEmpty()) return;

        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        vw.ge(FinVoucher::getVoucherDate, from);
        vw.le(FinVoucher::getVoucherDate, to);
        // C4：期初凭证不是现金流
        vw.and(w -> w.isNull(FinVoucher::getBizType)
                .or().ne(FinVoucher::getBizType, FinanceService.BIZ_TYPE_OPENING));
        List<Long> voucherIds = voucherMapper.selectList(vw).stream()
                .map(FinVoucher::getId).collect(Collectors.toList());
        if (voucherIds.isEmpty()) return;

        Map<Long, List<FinVoucherLine>> linesByVoucher = loadLines(voucherIds);

        for (List<FinVoucherLine> lines : linesByVoucher.values()) {
            BigDecimal cashNet = BigDecimal.ZERO;
            BigDecimal nonCashDebit = BigDecimal.ZERO;
            BigDecimal nonCashCredit = BigDecimal.ZERO;
            List<FinVoucherLine> nonCashLines = new ArrayList<>();

            for (FinVoucherLine line : lines) {
                BigDecimal debit = nvl(line.getDebitAmount());
                BigDecimal credit = nvl(line.getCreditAmount());
                if (cashCodes.contains(line.getSubjectCode())) {
                    cashNet = cashNet.add(debit).subtract(credit);
                } else {
                    nonCashLines.add(line);
                    nonCashDebit = nonCashDebit.add(debit);
                    nonCashCredit = nonCashCredit.add(credit);
                }
            }
            if (cashNet.signum() == 0) continue;

            boolean inflow = cashNet.signum() > 0;
            BigDecimal denom = inflow ? nonCashCredit : nonCashDebit;
            if (denom.signum() == 0) continue;

            // 只对「与现金方向相反的对方行」分摊：流入看贷方、流出看借方
            List<FinVoucherLine> targets = new ArrayList<>();
            for (FinVoucherLine line : nonCashLines) {
                BigDecimal base = inflow ? nvl(line.getCreditAmount()) : nvl(line.getDebitAmount());
                if (base.signum() > 0) targets.add(line);
            }
            if (targets.isEmpty()) continue;

            BigDecimal allocated = BigDecimal.ZERO;
            for (int i = 0; i < targets.size(); i++) {
                FinVoucherLine line = targets.get(i);
                BigDecimal base = inflow ? nvl(line.getCreditAmount()) : nvl(line.getDebitAmount());
                BigDecimal share;
                if (i == targets.size() - 1) {
                    // 最后一行补差，消除舍入误差（C2）
                    share = cashNet.subtract(allocated);
                } else {
                    share = cashNet.multiply(base).divide(denom, SCALE, RoundingMode.HALF_UP);
                    allocated = allocated.add(share);
                }
                classify(line.getSubjectCode(), share, byCode, itemAmount, itemCategory, unmappedAmount);
            }
        }
    }

    /** 把一笔现金流按科目归类：配了归类进项目，没配进 unmapped（C3） */
    private void classify(String subjectCode, BigDecimal amount,
                          Map<String, FinAccount> byCode,
                          Map<String, BigDecimal> itemAmount,
                          Map<String, String> itemCategory,
                          Map<String, BigDecimal> unmappedAmount) {
        if (amount.signum() == 0) return;
        FinAccount acc = byCode.get(subjectCode);
        String category = acc == null ? null : acc.getCashFlowCategory();
        String item = acc == null ? null : acc.getCashFlowItem();
        if (category == null || item == null || !CATEGORIES.contains(category)) {
            unmappedAmount.merge(subjectCode, amount, BigDecimal::add);
            return;
        }
        itemAmount.merge(item, amount, BigDecimal::add);
        itemCategory.putIfAbsent(item, category);
    }

    // ---------------------------------------------------------------- 组装视图

    private List<CashFlowSection> buildSections(Map<String, BigDecimal> itemAmount,
                                                Map<String, String> itemCategory) {
        List<CashFlowSection> sections = new ArrayList<>();
        for (String category : CATEGORIES) {
            CashFlowSection section = new CashFlowSection();
            section.setCategory(category);
            section.setCategoryName(CATEGORY_NAMES.get(category));

            List<String> order = ITEM_ORDER.get(category);
            Map<String, BigDecimal> mine = new LinkedHashMap<>();
            for (Map.Entry<String, BigDecimal> e : itemAmount.entrySet()) {
                if (category.equals(itemCategory.get(e.getKey()))
                        && e.getValue().signum() != 0) {
                    mine.put(e.getKey(), e.getValue());
                }
            }
            List<String> items = new ArrayList<>(mine.keySet());
            items.sort(Comparator
                    .comparingInt((String item) -> {
                        int idx = order.indexOf(item);
                        return idx < 0 ? Integer.MAX_VALUE : idx;
                    })
                    .thenComparing(Comparator.naturalOrder()));

            BigDecimal net = BigDecimal.ZERO;
            for (String item : items) {
                BigDecimal amount = scale(mine.get(item));
                section.getRows().add(new CashFlowRow(item, amount));
                net = net.add(amount);
            }
            section.setNet(scale(net));
            sections.add(section);
        }
        return sections;
    }

    private List<CashFlowView.Unmapped> buildUnmapped(Map<String, BigDecimal> unmappedAmount,
                                                      Map<String, FinAccount> byCode) {
        List<CashFlowView.Unmapped> result = new ArrayList<>();
        unmappedAmount.forEach((code, amount) -> {
            if (amount.signum() == 0) return;
            CashFlowView.Unmapped u = new CashFlowView.Unmapped();
            u.setSubjectCode(code);
            FinAccount acc = byCode.get(code);
            u.setSubjectName(acc == null ? code : acc.getName());
            u.setAmount(scale(amount));
            result.add(u);
        });
        result.sort(Comparator.comparing(CashFlowView.Unmapped::getSubjectCode));
        return result;
    }

    // ---------------------------------------------------------------- 现金余额

    /** 截至 asOf 的现金科目余额合计（口径复用 subjectBalance：ASSET 方向借−贷） */
    private BigDecimal cashBalanceAsOf(Set<String> cashCodes, LocalDate asOf) {
        if (cashCodes.isEmpty()) return BigDecimal.ZERO;
        List<SubjectBalanceRow> rows = financeService.subjectBalance(null, asOf);
        return rows.stream()
                .filter(r -> cashCodes.contains(r.getSubjectCode()))
                .map(r -> nvl(r.getBalance()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * 日期落在报表区间内的 OPENING 凭证的现金净额（C4）。
     * 期初凭证日期通常早于 from（启用期间首日 − 1 天），此时返回 0；
     * 只有报表区间恰好覆盖期初日才需要把它补进期初余额——否则它要么被漏算、要么被当成流入。
     */
    private BigDecimal openingVoucherCash(LocalDate from, LocalDate to, Set<String> cashCodes) {
        if (cashCodes.isEmpty()) return BigDecimal.ZERO;

        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        vw.eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_OPENING);
        vw.ge(FinVoucher::getVoucherDate, from);
        vw.le(FinVoucher::getVoucherDate, to);
        List<Long> ids = voucherMapper.selectList(vw).stream()
                .map(FinVoucher::getId).collect(Collectors.toList());
        if (ids.isEmpty()) return BigDecimal.ZERO;

        BigDecimal total = BigDecimal.ZERO;
        for (List<FinVoucherLine> lines : loadLines(ids).values()) {
            for (FinVoucherLine line : lines) {
                if (!cashCodes.contains(line.getSubjectCode())) continue;
                total = total.add(nvl(line.getDebitAmount())).subtract(nvl(line.getCreditAmount()));
            }
        }
        return total;
    }

    // ---------------------------------------------------------------- 工具

    private Map<Long, List<FinVoucherLine>> loadLines(List<Long> voucherIds) {
        Map<Long, List<FinVoucherLine>> result = new LinkedHashMap<>();
        for (int i = 0; i < voucherIds.size(); i += IN_CHUNK) {
            List<Long> chunk = voucherIds.subList(i, Math.min(i + IN_CHUNK, voucherIds.size()));
            LambdaQueryWrapper<FinVoucherLine> lw = new LambdaQueryWrapper<>();
            lw.in(FinVoucherLine::getVoucherId, chunk);
            lw.orderByAsc(FinVoucherLine::getVoucherId, FinVoucherLine::getLineNo);
            for (FinVoucherLine line : lineMapper.selectList(lw)) {
                result.computeIfAbsent(line.getVoucherId(), k -> new ArrayList<>()).add(line);
            }
        }
        return result;
    }

    private static BigDecimal nvl(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return nvl(v).setScale(SCALE, RoundingMode.HALF_UP);
    }
}
