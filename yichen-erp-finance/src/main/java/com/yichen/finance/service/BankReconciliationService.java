package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.BankIgnoreRequest;
import com.yichen.finance.dto.BankMatchRequest;
import com.yichen.finance.dto.BankReconciliationView;
import com.yichen.finance.dto.BankStatementDetailView;
import com.yichen.finance.dto.BankStatementLineRequest;
import com.yichen.finance.dto.BankStatementSaveRequest;
import com.yichen.finance.dto.BankVoucherLineView;
import com.yichen.finance.entity.FinAccount;
import com.yichen.finance.entity.FinBankStatement;
import com.yichen.finance.entity.FinBankStatementLine;
import com.yichen.finance.mapper.FinAccountMapper;
import com.yichen.finance.mapper.FinBankStatementLineMapper;
import com.yichen.finance.mapper.FinBankStatementMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 银行存款对账（M81）：银行流水登记 → 与企业侧凭证现金分录一对一勾对 → 余额调节表。
 *
 * <p>口径见 docs/bank-reconciliation-design.md：
 * <ul>
 *   <li>对账主体是银行存款科目（1002 前缀），不建账户主数据表（D1）</li>
 *   <li>按月一账户一张对账单，{@code DRAFT} 可改、{@code CONFIRMED} 只能重开（D2/D6/D9）</li>
 *   <li>一条流水只配一条分录，一条分录只被一条流水占用（库级部分唯一索引，D5）</li>
 *   <li>调节表按 {@code [t0, t1]} 截断未达账项、{@code bookBalance} 用全量；
 *       {@code diff = adjustedBank - bookBalance + openingDiff}，符号有推导别改（§5.4）</li>
 *   <li>本模块<b>不出任何凭证</b>、不改现金流/总账/资负表任何取数（D13）</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BankReconciliationService {

    private static final DateTimeFormatter DOC_MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");
    /** 一条流水最多对应 200 行：防止误导入巨大表把匹配跑死（§5.5） */
    private static final int MAX_LINES_PER_STATEMENT = 200;
    /** 金额比较容差：按界面两位小数取，不用字段精度（坑 42） */
    private static final BigDecimal EPS = new BigDecimal("0.01");
    private static final String SUBJECT_BANK_PREFIX = "1002";
    private static final int CANDIDATE_LIMIT = 100;

    private final FinBankStatementMapper statementMapper;
    private final FinBankStatementLineMapper lineMapper;
    private final FinAccountMapper accountMapper;
    private final PlatformTransactionManager transactionManager;

    // ------------------------------------------------------------------ 查询

    public IPage<FinBankStatement> page(long pageNum, long pageSize, String accountCode, String period,
                                        String status, String keyword) {
        LambdaQueryWrapper<FinBankStatement> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(accountCode)) wrapper.eq(FinBankStatement::getAccountCode, accountCode);
        if (StringUtils.hasText(period)) wrapper.eq(FinBankStatement::getPeriod, period);
        if (StringUtils.hasText(status)) wrapper.eq(FinBankStatement::getStatus, status);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinBankStatement::getDocNo, keyword)
                    .or().like(FinBankStatement::getAccountName, keyword));
        }
        wrapper.orderByDesc(FinBankStatement::getPeriod).orderByDesc(FinBankStatement::getCreatedTime);
        IPage<FinBankStatement> page = statementMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        page.getRecords().forEach(this::fillBalanceMismatch);
        return page;
    }

    public BankStatementDetailView detail(Long id) {
        FinBankStatement statement = requireStatement(id);
        // 展示字段统一在构造点回填：列表、详情、建单/改行后的返回都走这里，避免同一实体两副面孔（坑 58）
        fillBalanceMismatch(statement);
        BankStatementDetailView view = new BankStatementDetailView();
        view.setStatement(statement);
        view.setLines(listLines(id));
        return view;
    }

    /** 对账账户下拉：银行存款科目（1002 前缀、资产类、启用） */
    public List<FinAccount> accountOptions() {
        return accountMapper.selectList(new LambdaQueryWrapper<FinAccount>()
                .eq(FinAccount::getCategory, "ASSET")
                .eq(FinAccount::getStatus, "ENABLED")
                .likeRight(FinAccount::getCode, SUBJECT_BANK_PREFIX)
                .orderByAsc(FinAccount::getCode));
    }

    // ------------------------------------------------------------------ 对账单维护

    @Transactional
    public BankStatementDetailView create(BankStatementSaveRequest req) {
        if (req == null || !StringUtils.hasText(req.getAccountCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择银行存款科目");
        }
        String accountCode = req.getAccountCode().trim();
        FinAccount account = requireAccount(accountCode);
        String period = normalizePeriod(req.getPeriod());
        if (req.getBeginBalance() == null || req.getEndBalance() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期初余额与期末余额都必填（银行对账单上的数）");
        }

        Long exists = statementMapper.selectCount(new LambdaQueryWrapper<FinBankStatement>()
                .eq(FinBankStatement::getAccountCode, accountCode)
                .eq(FinBankStatement::getPeriod, period));
        if (exists != null && exists > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "科目 " + accountCode + " 的 " + period + " 已有对账单，一期一账户只能一张");
        }

        FinBankStatement statement = new FinBankStatement();
        statement.setAccountCode(accountCode);
        statement.setAccountName(account.getName());
        statement.setPeriod(period);
        statement.setBeginBalance(req.getBeginBalance().setScale(4, RoundingMode.HALF_UP));
        statement.setEndBalance(req.getEndBalance().setScale(4, RoundingMode.HALF_UP));
        statement.setLineCount(0);
        statement.setInTotal(BigDecimal.ZERO);
        statement.setOutTotal(BigDecimal.ZERO);
        statement.setStatus(FinBankStatement.STATUS_DRAFT);
        statement.setRemark(trimTo(req.getRemark(), 500));
        statement.setDocNo(generateDocNo(period));
        try {
            statementMapper.insert(statement);
        } catch (DuplicateKeyException e) {
            // 并发建同期间单：唯一索引兜底（坑 52：不要指望框架抛可读错误）
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "科目 " + accountCode + " 的 " + period + " 已有对账单，一期一账户只能一张");
        }

        if (req.getLines() != null) {
            for (BankStatementLineRequest lineReq : req.getLines()) {
                appendLine(statement, lineReq);
            }
            refreshTotals(statement);
        }
        return detail(statement.getId());
    }

    /** 改头：只允许改期初/期末余额与备注；账户与期间不可改（§5.5） */
    @Transactional
    public FinBankStatement update(Long id, BankStatementSaveRequest req) {
        FinBankStatement statement = requireDraft(id, "修改");
        if (req != null && StringUtils.hasText(req.getAccountCode())
                && !req.getAccountCode().trim().equals(statement.getAccountCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账科目不能修改，录错请删除后重建");
        }
        if (req != null && StringUtils.hasText(req.getPeriod())
                && !normalizePeriod(req.getPeriod()).equals(statement.getPeriod())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账期间不能修改，录错请删除后重建");
        }
        FinBankStatement patch = new FinBankStatement();
        patch.setId(statement.getId());
        if (req != null && req.getBeginBalance() != null) {
            patch.setBeginBalance(req.getBeginBalance().setScale(4, RoundingMode.HALF_UP));
        }
        if (req != null && req.getEndBalance() != null) {
            patch.setEndBalance(req.getEndBalance().setScale(4, RoundingMode.HALF_UP));
        }
        if (req != null) patch.setRemark(trimTo(req.getRemark(), 500));
        requireUpdated(statementMapper.updateById(patch), "对账单");
        return requireStatement(id);
    }

    @Transactional
    public void delete(Long id) {
        FinBankStatement statement = requireDraft(id, "删除");
        statementMapper.deleteById(statement.getId());
        // 行一起逻辑删除：残留行会让下一张同期间对账单的 seq/统计口径串味
        lineMapper.delete(new LambdaQueryWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getStatementId, statement.getId()));
    }

    // ------------------------------------------------------------------ 流水行维护

    @Transactional
    public BankStatementDetailView addLine(Long id, BankStatementLineRequest req) {
        FinBankStatement statement = requireDraft(id, "增加流水");
        appendLine(statement, req);
        refreshTotals(statement);
        return detail(id);
    }

    @Transactional
    public BankStatementDetailView updateLine(Long id, Long lineId, BankStatementLineRequest req) {
        FinBankStatement statement = requireDraft(id, "修改流水");
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        if (line.isMatched() && amountChanged(line, req)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "已匹配的流水不能改金额与日期，请先取消匹配");
        }
        validateLineAmounts(req);
        LocalDate tradeDate = req.getTradeDate() == null ? line.getTradeDate() : req.getTradeDate();
        checkTradeDate(statement, tradeDate);

        FinBankStatementLine patch = new FinBankStatementLine();
        patch.setId(line.getId());
        patch.setTradeDate(tradeDate);
        patch.setSummary(trimTo(req.getSummary(), 200));
        patch.setCounterparty(trimTo(req.getCounterparty(), 200));
        patch.setRefNo(trimTo(req.getRefNo(), 64));
        patch.setInAmount(nvl(req.getInAmount()).setScale(4, RoundingMode.HALF_UP));
        patch.setOutAmount(nvl(req.getOutAmount()).setScale(4, RoundingMode.HALF_UP));
        patch.setBalance(req.getBalance() == null ? null : req.getBalance().setScale(4, RoundingMode.HALF_UP));
        // 可空列要显式 set null（坑 16/37/61：updateById 跳 null，清空字段必须走 wrapper）
        LambdaUpdateWrapper<FinBankStatementLine> wrapper = new LambdaUpdateWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getId, line.getId())
                .set(FinBankStatementLine::getBalance, patch.getBalance())
                .set(FinBankStatementLine::getUpdatedTime, LocalDateTime.now());
        requireUpdated(lineMapper.update(patch, wrapper), "流水行");
        refreshTotals(statement);
        return detail(id);
    }

    @Transactional
    public BankStatementDetailView deleteLine(Long id, Long lineId) {
        FinBankStatement statement = requireDraft(id, "删除流水");
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        if (line.isMatched()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "已匹配的流水不能删除，请先取消匹配");
        }
        lineMapper.deleteById(line.getId());
        refreshTotals(statement);
        return detail(id);
    }

    // ------------------------------------------------------------------ 匹配

    /** 手工匹配候选：窗口内、同方向、金额相等、未被占用的现金分录 */
    public List<BankVoucherLineView> candidates(Long id, Long lineId, Integer windowDays) {
        FinBankStatement statement = requireStatement(id);
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        int window = normalizeWindow(windowDays);
        return lineMapper.selectCandidateLines(statement.getAccountCode(),
                line.getTradeDate().minusDays(window), line.getTradeDate().plusDays(window),
                line.getTradeDate(), line.direction(), line.amount(), CANDIDATE_LIMIT);
    }

    @Transactional
    public FinBankStatementLine match(Long id, Long lineId, BankMatchRequest req) {
        FinBankStatement statement = requireDraft(id, "匹配");
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        if (req == null || req.getVoucherLineId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要匹配的凭证分录");
        }
        if (line.isIgnored()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "已忽略的流水不能匹配，请先取消忽略");
        }
        if (line.isMatched()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该流水已匹配，请先取消匹配");
        }
        BankVoucherLineView voucherLine = requireVoucherLine(req.getVoucherLineId(), statement.getAccountCode());
        // 手工也不放宽金额与方向（D10）：金额不等就是「未达」或「凭证记错」，应该改凭证
        BigDecimal bookAmount = "IN".equals(line.direction())
                ? nvl(voucherLine.getDebitAmount()) : nvl(voucherLine.getCreditAmount());
        if (bookAmount.subtract(line.amount()).abs().compareTo(EPS) >= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "凭证金额 " + bookAmount.toPlainString() + " 与流水金额 "
                            + line.amount().toPlainString() + " 不一致，不能匹配");
        }
        try {
            doMatch(line, voucherLine, FinBankStatementLine.TYPE_MANUAL);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该凭证分录已被其他流水匹配");
        }
        return requireLine(statement.getId(), lineId);
    }

    @Transactional
    public FinBankStatementLine unmatch(Long id, Long lineId) {
        FinBankStatement statement = requireDraft(id, "取消匹配");
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        if (!line.isMatched()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该流水当前不是已匹配状态");
        }
        clearMatch(line);
        return requireLine(statement.getId(), lineId);
    }

    @Transactional
    public FinBankStatementLine ignore(Long id, Long lineId, BankIgnoreRequest req) {
        FinBankStatement statement = requireDraft(id, "忽略");
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        String reason = req == null ? null : trimTo(req.getReason(), 200);
        if (!StringUtils.hasText(reason)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "忽略必须填写原因（内部划转、重复录入等）");
        }
        if (line.isMatched()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "已匹配的流水不能忽略，请先取消匹配");
        }
        LambdaUpdateWrapper<FinBankStatementLine> wrapper = new LambdaUpdateWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getId, line.getId())
                .set(FinBankStatementLine::getMatchStatus, FinBankStatementLine.MATCH_IGNORED)
                .set(FinBankStatementLine::getIgnoreReason, reason)
                .set(FinBankStatementLine::getUpdatedTime, LocalDateTime.now());
        requireUpdated(lineMapper.update(null, wrapper), "流水行");
        return requireLine(statement.getId(), lineId);
    }

    @Transactional
    public FinBankStatementLine unignore(Long id, Long lineId) {
        FinBankStatement statement = requireDraft(id, "取消忽略");
        FinBankStatementLine line = requireLine(statement.getId(), lineId);
        if (!line.isIgnored()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该流水当前不是已忽略状态");
        }
        LambdaUpdateWrapper<FinBankStatementLine> wrapper = new LambdaUpdateWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getId, line.getId())
                .set(FinBankStatementLine::getMatchStatus, FinBankStatementLine.MATCH_UNMATCHED)
                .set(FinBankStatementLine::getIgnoreReason, null)
                .set(FinBankStatementLine::getUpdatedTime, LocalDateTime.now());
        requireUpdated(lineMapper.update(null, wrapper), "流水行");
        return requireLine(statement.getId(), lineId);
    }

    /**
     * 自动匹配：逐行、<b>每行独立事务</b>。
     *
     * <p>不能整方法加 {@code @Transactional} 再在循环里 try-catch {@code DuplicateKeyException}——
     * PostgreSQL 一旦某条语句报唯一冲突，整个事务立刻进入 aborted 状态，后续 SQL 全部报
     * {@code current transaction is aborted}。所以这里用 {@link TransactionTemplate} 逐行提交，
     * 冲突只记 {@code conflict} 不打断（D14）。
     */
    public MatchResult autoMatch(Long id, Integer windowDays) {
        FinBankStatement statement = requireStatement(id);
        if (!statement.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "对账单 " + statement.getDocNo() + " 已确认，不能再次匹配");
        }
        int window = normalizeWindow(windowDays);
        List<FinBankStatementLine> lines = listLines(statement.getId());
        MatchResult result = new MatchResult();
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        for (FinBankStatementLine line : lines) {
            if (!FinBankStatementLine.MATCH_UNMATCHED.equals(line.getMatchStatus())) {
                result.skipped++;
                continue;
            }
            List<BankVoucherLineView> candidates = lineMapper.selectCandidateLines(
                    statement.getAccountCode(),
                    line.getTradeDate().minusDays(window), line.getTradeDate().plusDays(window),
                    line.getTradeDate(), line.direction(), line.amount(), 20);
            if (candidates.isEmpty()) {
                result.unmatched++;
                continue;
            }
            if (candidates.size() > 1) {
                result.ambiguous++;
            }
            BankVoucherLineView picked = candidates.get(0);
            try {
                template.executeWithoutResult(status -> doMatch(line, picked, FinBankStatementLine.TYPE_AUTO));
                result.matched++;
            } catch (DuplicateKeyException e) {
                // 并发下别人抢先占用了这条分录：只计数，不整单回滚
                result.conflict++;
            }
        }
        result.total = lines.size();
        return result;
    }

    // ------------------------------------------------------------------ 确认 / 重开

    @Transactional
    public FinBankStatement confirm(Long id) {
        FinBankStatement statement = requireDraft(id, "确认");
        Long count = lineMapper.selectCount(new LambdaQueryWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getStatementId, statement.getId()));
        if (count == null || count == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账单还没有任何流水，不能确认");
        }
        FinBankStatement patch = new FinBankStatement();
        patch.setId(statement.getId());
        patch.setStatus(FinBankStatement.STATUS_CONFIRMED);
        patch.setConfirmBy(currentUserId());
        patch.setConfirmTime(LocalDateTime.now());
        requireUpdated(statementMapper.updateById(patch), "对账单");
        return requireStatement(id);
    }

    @Transactional
    public FinBankStatement reopen(Long id, String reason) {
        FinBankStatement statement = requireStatement(id);
        if (statement.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "对账单当前是草稿，无需重开");
        }
        if (reason != null && reason.strip().length() > 500) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "重开原因不能超过 500 字");
        }
        String trimmed = trimTo(reason, 500);
        if (!StringUtils.hasText(trimmed)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "重开必须填写原因");
        }
        FinBankStatement patch = new FinBankStatement();
        patch.setId(statement.getId());
        patch.setStatus(FinBankStatement.STATUS_DRAFT);
        patch.setReopenReason(trimmed);
        patch.setReopenTime(LocalDateTime.now());
        patch.setReopenBy(currentUserId());
        requireUpdated(statementMapper.updateById(patch), "对账单");
        return requireStatement(id);
    }

    // ------------------------------------------------------------------ 余额调节表

    /**
     * 余额调节表：四类未达账项 + 银行对账单余额 + 企业账面余额 + 两个差。
     *
     * <p>锚点是「选中对账单的期末日」，不是用户的 {@code asOf}（§5.4）：否则 bankEnd 是 12-31、
     * t1 是 12-15，两个数字对不上还说不清。
     */
    public BankReconciliationView reconciliation(String accountCode, LocalDate asOf, Long statementId) {
        LocalDate today = LocalDate.now();
        LocalDate effectiveAsOf = asOf == null ? today : asOf;
        if (effectiveAsOf.isAfter(today)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账截止日不能晚于今天");
        }

        FinBankStatement target;
        if (statementId != null) {
            target = requireStatement(statementId);
            if (!FinBankStatement.STATUS_CONFIRMED.equals(target.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "只有已确认的对账单才能出余额调节表（当前 " + target.getStatus() + "）");
            }
        } else {
            if (!StringUtils.hasText(accountCode)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "请指定银行存款科目");
            }
            String period = YearMonth.from(effectiveAsOf).toString();
            List<FinBankStatement> confirmed = statementMapper.selectList(new LambdaQueryWrapper<FinBankStatement>()
                    .eq(FinBankStatement::getAccountCode, accountCode.trim())
                    .eq(FinBankStatement::getStatus, FinBankStatement.STATUS_CONFIRMED)
                    .le(FinBankStatement::getPeriod, period)
                    .orderByDesc(FinBankStatement::getPeriod)
                    .last("LIMIT 1"));
            if (confirmed.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "科目 " + accountCode + " 还没有已确认的银行对账单，无法出调节表");
            }
            target = confirmed.get(0);
        }

        String code = target.getAccountCode();
        List<FinBankStatement> allConfirmed = statementMapper.selectList(new LambdaQueryWrapper<FinBankStatement>()
                .eq(FinBankStatement::getAccountCode, code)
                .eq(FinBankStatement::getStatus, FinBankStatement.STATUS_CONFIRMED)
                .orderByAsc(FinBankStatement::getPeriod));
        if (allConfirmed.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "科目 " + code + " 还没有已确认的银行对账单，无法出调节表");
        }
        LocalDate t0 = allConfirmed.get(0).periodFrom();
        LocalDate t1 = target.periodTo();

        List<BankVoucherLineView> bookUnmatched = lineMapper.selectBookUnmatched(code, t0, t1);
        List<FinBankStatementLine> bankUnmatched = lineMapper.selectBankUnmatched(code, t0, t1);

        BigDecimal bookReceiptNotBank = BigDecimal.ZERO;
        BigDecimal bookPaymentNotBank = BigDecimal.ZERO;
        for (BankVoucherLineView row : bookUnmatched) {
            bookReceiptNotBank = bookReceiptNotBank.add(nvl(row.getDebitAmount()));
            bookPaymentNotBank = bookPaymentNotBank.add(nvl(row.getCreditAmount()));
        }
        BigDecimal bankReceiptNotBook = BigDecimal.ZERO;
        BigDecimal bankPaymentNotBook = BigDecimal.ZERO;
        for (FinBankStatementLine row : bankUnmatched) {
            bankReceiptNotBook = bankReceiptNotBook.add(nvl(row.getInAmount()));
            bankPaymentNotBook = bankPaymentNotBook.add(nvl(row.getOutAmount()));
        }

        BigDecimal bankEnd = scaled(nvl(target.getEndBalance()));
        BigDecimal bookBalance = scaled(nvl(lineMapper.selectBookBalance(code, t1)));
        BigDecimal bookBefore = scaled(nvl(lineMapper.selectBookBalance(code, t0.minusDays(1))));
        BigDecimal openingDiff = scaled(bookBefore.subtract(nvl(allConfirmed.get(0).getBeginBalance())));

        BigDecimal adjustedBank = scaled(bankEnd
                .add(bookReceiptNotBank)
                .subtract(bookPaymentNotBank)
                .add(bankPaymentNotBook)
                .subtract(bankReceiptNotBook));
        // diff = adjustedBank - bookBalance + openingDiff，期望 0；写成减 openingDiff 会恒报 -2×期初差（§5.4）
        BigDecimal diff = scaled(adjustedBank.subtract(bookBalance).add(openingDiff));

        BankReconciliationView view = new BankReconciliationView();
        view.setAccountCode(code);
        view.setAccountName(target.getAccountName());
        view.setStatementNo(target.getDocNo());
        view.setPeriod(target.getPeriod());
        view.setPeriodFrom(t0);
        view.setPeriodTo(t1);
        view.setBankEnd(bankEnd);
        view.setBookBalance(bookBalance);
        view.setOpeningDiff(openingDiff);
        view.setBookReceiptNotBank(scaled(bookReceiptNotBank));
        view.setBookPaymentNotBank(scaled(bookPaymentNotBank));
        view.setBankReceiptNotBook(scaled(bankReceiptNotBook));
        view.setBankPaymentNotBook(scaled(bankPaymentNotBook));
        view.setAdjustedBank(adjustedBank);
        view.setDiff(diff);
        view.setBalanced(diff.abs().compareTo(EPS) < 0);
        view.setBalanceMismatch(isBalanceMismatch(target));
        view.setBookUnmatched(bookUnmatched);
        view.setBankUnmatched(bankUnmatched);
        return view;
    }

    /** 自动匹配结果，字段名与前端提示一一对应 */
    @lombok.Data
    public static class MatchResult {
        private int total;
        private int matched;
        private int ambiguous;
        private int conflict;
        private int skipped;
        private int unmatched;
    }

    // ------------------------------------------------------------------ 内部

    private void appendLine(FinBankStatement statement, BankStatementLineRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "流水行不能为空");
        }
        Long count = lineMapper.selectCount(new LambdaQueryWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getStatementId, statement.getId()));
        if (count != null && count >= MAX_LINES_PER_STATEMENT) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "单张对账单流水不能超过 " + MAX_LINES_PER_STATEMENT + " 行，请分期间录入");
        }
        validateLineAmounts(req);
        checkTradeDate(statement, req.getTradeDate());

        FinBankStatementLine line = new FinBankStatementLine();
        line.setStatementId(statement.getId());
        line.setAccountCode(statement.getAccountCode());
        line.setSeq(lineMapper.selectMaxSeq(statement.getId()) + 1);
        line.setTradeDate(req.getTradeDate());
        line.setSummary(trimTo(req.getSummary(), 200));
        line.setCounterparty(trimTo(req.getCounterparty(), 200));
        line.setRefNo(trimTo(req.getRefNo(), 64));
        line.setInAmount(nvl(req.getInAmount()).setScale(4, RoundingMode.HALF_UP));
        line.setOutAmount(nvl(req.getOutAmount()).setScale(4, RoundingMode.HALF_UP));
        line.setBalance(req.getBalance() == null ? null : req.getBalance().setScale(4, RoundingMode.HALF_UP));
        line.setMatchStatus(FinBankStatementLine.MATCH_UNMATCHED);
        lineMapper.insert(line);
    }

    /**
     * 建立匹配：改流水行 + 检查影响行数（坑 52：{@code updateById} 更新 0 行不抛异常）。
     * <p>由 {@code autoMatch} 在独立事务里调用，手工匹配在外层事务里调用。
     */
    private void doMatch(FinBankStatementLine line, BankVoucherLineView voucherLine, String type) {
        LambdaUpdateWrapper<FinBankStatementLine> wrapper = new LambdaUpdateWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getId, line.getId())
                .eq(FinBankStatementLine::getMatchStatus, FinBankStatementLine.MATCH_UNMATCHED)
                .set(FinBankStatementLine::getMatchStatus, FinBankStatementLine.MATCH_MATCHED)
                .set(FinBankStatementLine::getMatchedVoucherId, voucherLine.getVoucherId())
                .set(FinBankStatementLine::getMatchedVoucherNo, voucherLine.getVoucherNo())
                .set(FinBankStatementLine::getMatchedLineId, voucherLine.getLineId())
                .set(FinBankStatementLine::getMatchedType, type)
                .set(FinBankStatementLine::getMatchedAt, LocalDateTime.now())
                .set(FinBankStatementLine::getUpdatedTime, LocalDateTime.now());
        int rows = lineMapper.update(null, wrapper);
        if (rows == 0) {
            // 已被别的请求改过状态（取消/忽略）：当作跳过，不覆盖别人的结果
            throw new DuplicateKeyException("流水行 " + line.getId() + " 状态已被他人修改");
        }
    }

    private void clearMatch(FinBankStatementLine line) {
        LambdaUpdateWrapper<FinBankStatementLine> wrapper = new LambdaUpdateWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getId, line.getId())
                .eq(FinBankStatementLine::getMatchStatus, FinBankStatementLine.MATCH_MATCHED)
                .set(FinBankStatementLine::getMatchStatus, FinBankStatementLine.MATCH_UNMATCHED)
                .set(FinBankStatementLine::getMatchedVoucherId, null)
                .set(FinBankStatementLine::getMatchedVoucherNo, null)
                .set(FinBankStatementLine::getMatchedLineId, null)
                .set(FinBankStatementLine::getMatchedType, null)
                .set(FinBankStatementLine::getMatchedAt, null)
                .set(FinBankStatementLine::getUpdatedTime, LocalDateTime.now());
        requireUpdated(lineMapper.update(null, wrapper), "流水行");
    }

    private BankVoucherLineView requireVoucherLine(Long voucherLineId, String accountCode) {
        List<BankVoucherLineView> found = lineMapper.selectVoucherLineById(voucherLineId);
        if (found.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "凭证分录不存在或对应凭证不是已记账状态");
        }
        BankVoucherLineView row = found.get(0);
        if (!subjectMatches(row.getSubjectCode(), accountCode)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "该分录科目 " + row.getSubjectCode() + " 不属于对账科目 " + accountCode);
        }
        return row;
    }

    private boolean subjectMatches(String subjectCode, String accountCode) {
        return subjectCode != null
                && (subjectCode.equals(accountCode) || subjectCode.startsWith(accountCode));
    }

    private FinBankStatement requireStatement(Long id) {
        FinBankStatement statement = id == null ? null : statementMapper.selectById(id);
        if (statement == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "银行对账单不存在");
        }
        return statement;
    }

    /** 守卫文案按状态分开（坑 18）：草稿才能改，已确认请先重开 */
    private FinBankStatement requireDraft(Long id, String action) {
        FinBankStatement statement = requireStatement(id);
        if (!statement.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "对账单 " + statement.getDocNo() + " 已确认，不能" + action + "；确需修改请先重开并填写原因");
        }
        return statement;
    }

    private FinBankStatementLine requireLine(Long statementId, Long lineId) {
        FinBankStatementLine line = lineId == null ? null : lineMapper.selectById(lineId);
        if (line == null || !statementId.equals(line.getStatementId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "银行流水行不存在");
        }
        return line;
    }

    private FinAccount requireAccount(String accountCode) {
        List<FinAccount> accounts = accountMapper.selectList(new LambdaQueryWrapper<FinAccount>()
                .eq(FinAccount::getCode, accountCode)
                .eq(FinAccount::getStatus, "ENABLED"));
        if (accounts.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "科目 " + accountCode + " 不存在或已停用");
        }
        if (!accountCode.startsWith(SUBJECT_BANK_PREFIX)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "银行对账只支持银行存款科目（" + SUBJECT_BANK_PREFIX + " 前缀），当前是 " + accountCode);
        }
        return accounts.get(0);
    }

    private void validateLineAmounts(BankStatementLineRequest req) {
        if (req.getTradeDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "交易日期必填");
        }
        BigDecimal in = nvl(req.getInAmount());
        BigDecimal out = nvl(req.getOutAmount());
        if (in.signum() < 0 || out.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收入与支出都必须是正数，方向由填哪一列决定");
        }
        if ((in.signum() > 0) == (out.signum() > 0)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收入与支出必须且只能填一个");
        }
    }

    private void checkTradeDate(FinBankStatement statement, LocalDate tradeDate) {
        LocalDate from = statement.periodFrom();
        LocalDate to = statement.periodTo();
        if (tradeDate.isBefore(from) || tradeDate.isAfter(to)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "交易日期 " + tradeDate + " 不在对账期间 " + statement.getPeriod() + " 内");
        }
    }

    private boolean amountChanged(FinBankStatementLine line, BankStatementLineRequest req) {
        if (req == null) return false;
        if (req.getTradeDate() != null && !req.getTradeDate().equals(line.getTradeDate())) return true;
        return nvl(req.getInAmount()).compareTo(nvl(line.getInAmount())) != 0
                || nvl(req.getOutAmount()).compareTo(nvl(line.getOutAmount())) != 0;
    }

    private List<FinBankStatementLine> listLines(Long statementId) {
        return lineMapper.selectList(new LambdaQueryWrapper<FinBankStatementLine>()
                .eq(FinBankStatementLine::getStatementId, statementId)
                .orderByAsc(FinBankStatementLine::getSeq));
    }

    /** 行变更后重算派生冗余：笔数 / 收入合计 / 支出合计 */
    private void refreshTotals(FinBankStatement statement) {
        List<FinBankStatementLine> lines = listLines(statement.getId());
        BigDecimal in = BigDecimal.ZERO;
        BigDecimal out = BigDecimal.ZERO;
        for (FinBankStatementLine line : lines) {
            in = in.add(nvl(line.getInAmount()));
            out = out.add(nvl(line.getOutAmount()));
        }
        FinBankStatement patch = new FinBankStatement();
        patch.setId(statement.getId());
        patch.setLineCount(lines.size());
        patch.setInTotal(scaled(in));
        patch.setOutTotal(scaled(out));
        requireUpdated(statementMapper.updateById(patch), "对账单");
    }

    private void fillBalanceMismatch(FinBankStatement statement) {
        statement.setBalanceMismatch(isBalanceMismatch(statement));
    }

    private boolean isBalanceMismatch(FinBankStatement statement) {
        BigDecimal expected = nvl(statement.getBeginBalance())
                .add(nvl(statement.getInTotal()))
                .subtract(nvl(statement.getOutTotal()));
        return expected.subtract(nvl(statement.getEndBalance())).abs().compareTo(EPS) >= 0;
    }

    /** yyyy-MM 规范化：接受 2026-12 / 2026-1 / 202612 */
    private String normalizePeriod(String period) {
        if (!StringUtils.hasText(period)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账期间必填（yyyy-MM）");
        }
        String raw = period.trim().replace("/", "-");
        try {
            if (raw.length() == 6 && raw.chars().allMatch(Character::isDigit)) {
                raw = raw.substring(0, 4) + "-" + raw.substring(4);
            }
            return YearMonth.parse(raw).toString();
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "对账期间格式应为 yyyy-MM，当前是 " + period);
        }
    }

    private int normalizeWindow(Integer windowDays) {
        int window = windowDays == null ? 3 : windowDays;
        if (window < 0 || window > 30) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "匹配窗口只能取 0~30 天");
        }
        return window;
    }

    private BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP) : value;
    }

    private BigDecimal scaled(BigDecimal value) {
        return value == null ? BigDecimal.ZERO.setScale(4, RoundingMode.HALF_UP)
                : value.setScale(4, RoundingMode.HALF_UP);
    }

    private void requireUpdated(int rows, String label) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, label + "已被他人修改，请刷新后重试");
        }
    }

    private String trimTo(String value, int max) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }

    /** 单号 BS + yyyyMM + 3 位（按期间流水，含已删行，坑 17） */
    private String generateDocNo(String period) {
        String prefix = "BS" + YearMonth.parse(period).format(DOC_MONTH_FMT) + "-";
        String maxDocNo = statementMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 单号被人工改过就从头开始，唯一索引兜住冲突
            }
        }
        return prefix + String.format("%03d", seq);
    }
}
