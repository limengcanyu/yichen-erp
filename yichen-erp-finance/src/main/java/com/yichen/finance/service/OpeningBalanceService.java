package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.OpeningBalanceRequest;
import com.yichen.finance.dto.OpeningBalanceView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 期初余额录入：期初 = 一张 biz_type = OPENING、biz_id = 0 的普通凭证。
 * 不建表——「余额只能由凭证算出来」是本项目财务的唯一真值原则。
 * 见 docs/opening-balance-design.md
 */
@Service
@RequiredArgsConstructor
public class OpeningBalanceService {

    /** 损益类科目不允许录期初：上一年度已结转，能录就是错账；同时也让利润表免于被污染 */
    private static final Set<String> FORBIDDEN_CATEGORIES = Set.of("INCOME", "EXPENSE");
    /** 账套级哨兵：不是业务单 id，配合唯一索引保证「一套账只有一张期初」 */
    private static final Long BIZ_ID = 0L;
    private static final String BIZ_NO_PREFIX = "期初-";

    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinAccountMapper accountMapper;
    private final FinanceService financeService;

    // ---------------------------------------------------------------- 查询

    public OpeningBalanceView view() {
        FinVoucher voucher = findOpening();
        OpeningBalanceView view = new OpeningBalanceView();
        if (voucher == null) {
            view.setExists(false);
            return view;
        }
        List<FinVoucherLine> lines = lineMapper.selectList(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .orderByAsc(FinVoucherLine::getLineNo));
        Map<String, FinAccount> accounts = accountMap();

        view.setExists(true);
        view.setPeriod(periodOfBizNo(voucher.getBizNo()));
        view.setVoucherDate(voucher.getVoucherDate());
        view.setVoucherNo(voucher.getDocNo());
        view.setTotalAmount(voucher.getTotalDebit());
        view.setLineCount(lines.size());
        view.setLaterVoucherCount(countLaterVouchers(voucher.getVoucherDate()));
        for (FinVoucherLine line : lines) {
            OpeningBalanceView.Line v = new OpeningBalanceView.Line();
            v.setSubjectCode(line.getSubjectCode());
            v.setSubjectName(line.getSubjectName());
            FinAccount acc = accounts.get(line.getSubjectCode());
            v.setCategory(acc == null ? null : acc.getCategory());
            v.setDebitAmount(line.getDebitAmount());
            v.setCreditAmount(line.getCreditAmount());
            view.getLines().add(v);
        }
        return view;
    }

    // ---------------------------------------------------------------- 录入

    /**
     * 录入/重建期初：先逻辑删除旧凭证与旧分录，再落新凭证。
     * 顺序不能反——反了会在旧行还没删干净时插新行，直接撞 uk_fin_voucher_biz。
     */
    @Transactional
    public OpeningBalanceView save(OpeningBalanceRequest req) {
        String period = parsePeriod(req.getPeriod());
        LocalDate openingDate = openingDateOf(period);
        Map<String, FinAccount> accounts = accountMap();
        List<VoucherPostRequest.Line> lines = validateLines(req.getLines(), accounts);

        FinVoucher old = findOpening();
        if (old != null) {
            lineMapper.delete(new LambdaQueryWrapper<FinVoucherLine>()
                    .eq(FinVoucherLine::getVoucherId, old.getId()));
            voucherMapper.deleteById(old.getId());
        }

        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(FinanceService.BIZ_TYPE_OPENING);
        post.setBizId(BIZ_ID);
        post.setBizNo(BIZ_NO_PREFIX + period);
        post.setVoucherDate(openingDate);
        post.setRemark("期初余额（" + period + " 启用）");
        post.setLines(lines);
        financeService.post(post);
        return view();
    }

    // ---------------------------------------------------------------- 内部

    private FinVoucher findOpening() {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_OPENING)
                .eq(FinVoucher::getBizId, BIZ_ID)
                .last("LIMIT 1"));
    }

    private Map<String, FinAccount> accountMap() {
        return accountMapper.selectList(null).stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));
    }

    /** 启用期间 yyyy-MM → 期初日期（期间首日 - 1 天）；不允许未来期间 */
    static LocalDate openingDateOf(String period) {
        YearMonth ym;
        try {
            ym = YearMonth.parse(period);
        } catch (DateTimeParseException | NullPointerException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "启用期间格式必须是 yyyy-MM：" + period);
        }
        if (ym.isAfter(YearMonth.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "启用期间不能是未来月份：" + period);
        }
        return ym.atDay(1).minusDays(1);
    }

    private static String parsePeriod(String period) {
        openingDateOf(period);   // 复用格式与未来月份校验
        return period;
    }

    private static String periodOfBizNo(String bizNo) {
        if (!StringUtils.hasText(bizNo) || !bizNo.startsWith(BIZ_NO_PREFIX)) return null;
        return bizNo.substring(BIZ_NO_PREFIX.length());
    }

    private long countLaterVouchers(LocalDate openingDate) {
        return voucherMapper.selectCount(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getStatus, "POSTED")
                .ne(FinVoucher::getBizType, FinanceService.BIZ_TYPE_OPENING)
                .gt(FinVoucher::getVoucherDate, openingDate));
    }

    /**
     * 逐行校验并转成凭证分录：科目存在且启用、禁损益类、同一科目只一次、一行只填一边、合计借贷相等。
     * 这些约束 FinanceService.post 也会校验，但那里报的是「每条分录…」，用户看不出是哪一行，
     * 所以必须在录入层先给中文文案。
     */
    private List<VoucherPostRequest.Line> validateLines(List<OpeningBalanceRequest.Line> reqLines,
                                                        Map<String, FinAccount> accounts) {
        if (reqLines == null || reqLines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期初余额不能为空，请至少录入一个科目");
        }
        List<VoucherPostRequest.Line> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        BigDecimal totalDebit = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;
        int row = 0;
        for (OpeningBalanceRequest.Line reqLine : reqLines) {
            row++;
            String code = reqLine.getSubjectCode();
            if (!StringUtils.hasText(code)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + row + " 行未选择会计科目");
            }
            FinAccount account = accounts.get(code);
            if (account == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "会计科目不存在：" + code);
            }
            if (!"ENABLED".equals(account.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "会计科目已停用：" + code + " " + account.getName());
            }
            if (FORBIDDEN_CATEGORIES.contains(account.getCategory())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "损益类科目不允许录入期初余额（上一年度已结转）：" + code + " " + account.getName());
            }
            if (!seen.add(code)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "会计科目重复录入，请合并为一行净额：" + code + " " + account.getName());
            }
            BigDecimal debit = reqLine.getDebitAmount() == null ? BigDecimal.ZERO : reqLine.getDebitAmount();
            BigDecimal credit = reqLine.getCreditAmount() == null ? BigDecimal.ZERO : reqLine.getCreditAmount();
            if (debit.signum() < 0 || credit.signum() < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行金额不能为负数：" + code);
            }
            if (debit.signum() == 0 && credit.signum() == 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行借贷均为 0，请删除该行：" + code);
            }
            if (debit.signum() > 0 && credit.signum() > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行借贷只能填一边，请填净额：" + code);
            }
            VoucherPostRequest.Line line = new VoucherPostRequest.Line();
            line.setSummary(account.getName() + " 期初");
            line.setSubjectCode(code);
            line.setDebitAmount(debit.setScale(4, RoundingMode.HALF_UP));
            line.setCreditAmount(credit.setScale(4, RoundingMode.HALF_UP));
            result.add(line);
            totalDebit = totalDebit.add(debit);
            totalCredit = totalCredit.add(credit);
        }
        if (totalDebit.compareTo(totalCredit) != 0) {
            throw new BusinessException(ErrorCode.VOUCHER_NOT_BALANCE,
                    "期初余额借贷不平衡：借方 " + totalDebit.setScale(4, RoundingMode.HALF_UP).toPlainString()
                            + " / 贷方 " + totalCredit.setScale(4, RoundingMode.HALF_UP).toPlainString()
                            + "，差额 " + totalDebit.subtract(totalCredit).abs()
                            .setScale(4, RoundingMode.HALF_UP).toPlainString());
        }
        return result;
    }

    /** 供页面选择科目用：只回可录期初的科目（资产/负债/所有者权益） */
    public List<Map<String, Object>> selectableSubjects() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (FinAccount acc : accountMap().values().stream()
                .filter(a -> "ENABLED".equals(a.getStatus()))
                .filter(a -> !FORBIDDEN_CATEGORIES.contains(a.getCategory()))
                .sorted((a, b) -> a.getCode().compareTo(b.getCode()))
                .toList()) {
            Map<String, Object> m = new HashMap<>();
            m.put("code", acc.getCode());
            m.put("name", acc.getName());
            m.put("category", acc.getCategory());
            list.add(m);
        }
        return list;
    }
}
