package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherDetailResponse;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 财务凭证服务：自动记账（借贷平衡校验）、冲销、科目余额统计
 */
@Service
@RequiredArgsConstructor
public class FinanceService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /**
     * 期末结转损益的凭证类型：唯一一个「允许往已关账期间记账」的 bizType。
     * 关账管的是业务不能再动，结转是关账之后的财务动作；系统没有手工记账 HTTP 入口，
     * 外部构造不出这个 bizType（见 docs/profit-transfer-design.md §3-C5）。
     */
    public static final String BIZ_TYPE_PERIOD_CLOSING = "PERIOD_CLOSING";

    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinAccountMapper accountMapper;
    private final FinPeriodService periodService;

    public IPage<FinVoucher> page(long pageNum, long pageSize, String keyword, String bizType, String status) {
        LambdaQueryWrapper<FinVoucher> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinVoucher::getDocNo, keyword)
                    .or().like(FinVoucher::getBizNo, keyword));
        }
        if (StringUtils.hasText(bizType)) wrapper.eq(FinVoucher::getBizType, bizType);
        if (StringUtils.hasText(status)) wrapper.eq(FinVoucher::getStatus, status);
        wrapper.orderByDesc(FinVoucher::getVoucherDate).orderByDesc(FinVoucher::getCreatedTime);
        return voucherMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public VoucherDetailResponse detail(Long id) {
        FinVoucher voucher = voucherMapper.selectById(id);
        if (voucher == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "凭证不存在");
        }
        List<FinVoucherLine> lines = lineMapper.selectList(
                new LambdaQueryWrapper<FinVoucherLine>().eq(FinVoucherLine::getVoucherId, id)
                        .orderByAsc(FinVoucherLine::getLineNo));
        return VoucherDetailResponse.of(voucher, lines);
    }

    /**
     * 自动记账：同一业务单据只记一次；借贷合计必须相等（否则抛 30003 让业务审核事务回滚）
     */
    @Transactional
    public FinVoucher post(VoucherPostRequest req) {
        if (!StringUtils.hasText(req.getBizType()) || req.getBizId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "业务单据类型/ID不能为空");
        }
        // 幂等：同一业务单据已有凭证则直接返回（防止重复审核/回调造成重复记账）
        FinVoucher existing = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, req.getBizType())
                .eq(FinVoucher::getBizId, req.getBizId())
                .last("LIMIT 1"));
        if (existing != null) {
            return existing;
        }
        // 会计期间准入：目标日期所属期间已关账则整单拒绝（含成本重估回填原日期的情况）
        // 唯一豁免：期末结转必须写进已关账的期间，否则永远结不了账
        LocalDate voucherDate = req.getVoucherDate() != null ? req.getVoucherDate() : LocalDate.now();
        if (!BIZ_TYPE_PERIOD_CLOSING.equals(req.getBizType())) {
            periodService.requireOpen(voucherDate);
        }
        if (req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "凭证分录不能为空");
        }
        List<FinAccount> accounts = accountMapper.selectList(null);
        Map<String, FinAccount> accountMap = accounts.stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));

        BigDecimal totalDebit = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;
        List<FinVoucherLine> lines = new ArrayList<>();
        int lineNo = 0;
        for (VoucherPostRequest.Line reqLine : req.getLines()) {
            FinAccount account = accountMap.get(reqLine.getSubjectCode());
            if (account == null || !"ENABLED".equals(account.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "会计科目不存在或已停用：" + reqLine.getSubjectCode());
            }
            BigDecimal debit = reqLine.getDebitAmount() == null ? BigDecimal.ZERO : reqLine.getDebitAmount();
            BigDecimal credit = reqLine.getCreditAmount() == null ? BigDecimal.ZERO : reqLine.getCreditAmount();
            if (debit.signum() < 0 || credit.signum() < 0 || (debit.signum() == 0) == (credit.signum() == 0)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "每条分录的借方或贷方必须有且仅有一个正数金额");
            }
            totalDebit = totalDebit.add(debit);
            totalCredit = totalCredit.add(credit);
            FinVoucherLine line = new FinVoucherLine();
            line.setLineNo(++lineNo);
            line.setSummary(reqLine.getSummary());
            line.setSubjectCode(account.getCode());
            line.setSubjectName(account.getName());
            line.setDebitAmount(debit.setScale(4, RoundingMode.HALF_UP));
            line.setCreditAmount(credit.setScale(4, RoundingMode.HALF_UP));
            lines.add(line);
        }
        if (totalDebit.compareTo(totalCredit) != 0) {
            throw new BusinessException(ErrorCode.VOUCHER_NOT_BALANCE,
                    "借贷不平衡：借 " + totalDebit.toPlainString() + " 贷 " + totalCredit.toPlainString());
        }

        FinVoucher voucher = new FinVoucher();
        voucher.setVoucherDate(voucherDate);
        voucher.setBizType(req.getBizType());
        voucher.setBizId(req.getBizId());
        voucher.setBizNo(req.getBizNo());
        voucher.setTotalDebit(totalDebit.setScale(4, RoundingMode.HALF_UP));
        voucher.setTotalCredit(totalCredit.setScale(4, RoundingMode.HALF_UP));
        voucher.setStatus("POSTED");
        voucher.setAuditorId(currentUserId());
        voucher.setAuditTime(LocalDateTime.now());
        voucher.setRemark(req.getRemark());
        voucher.setDocNo(generateDocNo());
        voucherMapper.insert(voucher);

        for (FinVoucherLine line : lines) {
            line.setVoucherId(voucher.getId());
            lineMapper.insert(line);
        }
        return voucher;
    }

    /** 冲销凭证：POSTED -> VOID（不计入科目余额） */
    @Transactional
    public void voidVoucher(Long id) {
        FinVoucher voucher = voucherMapper.selectById(id);
        if (voucher == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "凭证不存在");
        }
        if (!"POSTED".equals(voucher.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已记账凭证可以冲销");
        }
        // 已关账期间的凭证不允许冲销（冲销等于改已关月份的账）；结转凭证例外，否则反结转无处落地
        if (!BIZ_TYPE_PERIOD_CLOSING.equals(voucher.getBizType())) {
            periodService.requireOpen(voucher.getVoucherDate());
        }
        voucher.setStatus("VOID");
        voucherMapper.updateById(voucher);
    }

    /**
     * 科目余额表：仅统计 POSTED 凭证；VOID 的凭证分录不计入
     */
    public List<SubjectBalanceRow> subjectBalance(LocalDate from, LocalDate to) {
        LambdaQueryWrapper<FinVoucher> vw = new LambdaQueryWrapper<>();
        vw.eq(FinVoucher::getStatus, "POSTED");
        if (from != null) vw.ge(FinVoucher::getVoucherDate, from);
        if (to != null) vw.le(FinVoucher::getVoucherDate, to);
        List<FinVoucher> vouchers = voucherMapper.selectList(vw);
        if (vouchers.isEmpty()) return List.of();

        List<Long> ids = vouchers.stream().map(FinVoucher::getId).collect(Collectors.toList());
        List<FinVoucherLine> lines = lineMapper.selectList(
                new LambdaQueryWrapper<FinVoucherLine>().in(FinVoucherLine::getVoucherId, ids));
        Map<String, FinAccount> accountMap = accountMapper.selectList(null).stream()
                .collect(Collectors.toMap(FinAccount::getCode, Function.identity(), (a, b) -> a));
        Map<String, SubjectBalanceRow> rows = new LinkedHashMap<>();
        for (FinVoucherLine line : lines) {
            SubjectBalanceRow row = rows.computeIfAbsent(line.getSubjectCode(), code -> {
                SubjectBalanceRow r = new SubjectBalanceRow();
                r.setSubjectCode(code);
                FinAccount acc = accountMap.get(code);
                r.setSubjectName(acc == null ? code : acc.getName());
                r.setCategory(acc == null ? null : acc.getCategory());
                r.setDebitTotal(BigDecimal.ZERO);
                r.setCreditTotal(BigDecimal.ZERO);
                return r;
            });
            row.setDebitTotal(row.getDebitTotal().add(line.getDebitAmount() == null ? BigDecimal.ZERO : line.getDebitAmount()));
            row.setCreditTotal(row.getCreditTotal().add(line.getCreditAmount() == null ? BigDecimal.ZERO : line.getCreditAmount()));
        }
        List<SubjectBalanceRow> result = new ArrayList<>(rows.values());
        for (SubjectBalanceRow row : result) {
            boolean debitSide = "ASSET".equals(row.getCategory()) || "EXPENSE".equals(row.getCategory());
            row.setBalance(debitSide
                    ? row.getDebitTotal().subtract(row.getCreditTotal())
                    : row.getCreditTotal().subtract(row.getDebitTotal()));
        }
        result.sort((a, b) -> a.getSubjectCode().compareTo(b.getSubjectCode()));
        return result;
    }

    /** 凭证号：PZ + yyyyMMdd + 3 位流水（取号含已逻辑删除的行，反结转后不会重号） */
    private String generateDocNo() {
        String prefix = "PZ" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String maxDocNo = voucherMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }
}
