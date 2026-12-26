package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.ReceiptRunCandidates;
import com.yichen.finance.dto.ReceiptRunSaveRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinReceiptRun;
import com.yichen.finance.entity.FinReceiptRunItem;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinReceiptRunItemMapper;
import com.yichen.finance.mapper.FinReceiptRunMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 应收收款排程与批量收款（M102）。设计见 {@code docs/receipt-run-design.md}。
 *
 * <p>与 {@link PaymentRunService}（M101）镜像：① 排程候选（到期窗口内、按客户分组）；
 * ② 建批 + 执行（整批 1 张凭证）；③ 作废（红冲 1 张凭证 + 回退 N 张应收）。
 *
 * <p><b>与 {@link ArapService} 的分工</b>：逐张应收的「回写 + 落核销行」由
 * {@code ArapService.settleForReceiptRun} 做（错误码与单笔核销同源），本类只负责批次头、凭证与状态流转。
 * 不要把 {@code doSettle} 的校验复制一份过来——两份校验必然漂移（坑 61）。
 */
@Service
@RequiredArgsConstructor
public class ReceiptRunService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 收款方式：整批一个。BILL 显式拒绝并指向应收票据页（M79） */
    private static final Set<String> METHODS = Set.of("CASH", "BANK", "OTHER");
    /** 候选窗口上限：到期日不得晚于今天 + 90 天（D9） */
    private static final int DUE_TO_MAX_DAYS = 90;
    /** 单批行数上限：一笔客户回款抵 200 张应收已经不是「一批」了 */
    private static final int MAX_ITEMS = 200;
    private static final String SUBJECT_AR = "1122";

    private final FinReceiptRunMapper runMapper;
    private final FinReceiptRunItemMapper itemMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinSettlementMapper settlementMapper;
    private final ArapService arapService;
    private final FinanceService financeService;
    private final CollectionLogService collectionLogService;
    private final ObjectProvider<PartnerDirectory> directoryProvider;

    // ------------------------------------------------------------------ 排程候选

    /**
     * 排程候选：只回「未结 > 0 且到期日在窗口内」的应收，按客户分组。
     *
     * <p>汇总跟筛选走（D10）。催收概况复用 {@link CollectionLogService#fillCollectionSummary}（M85），
     * 不写第二份判定（D17）。
     */
    public ReceiptRunCandidates candidates(LocalDate dueFrom, LocalDate dueTo, Long customerId,
                                           Boolean includeOverdue) {
        LocalDate today = LocalDate.now();
        // 截止日缺省 = 今天（D9 / 坑 70：入口校验不要挡住组合取数）
        if (dueTo == null) {
            dueTo = today;
        }
        if (dueTo.isAfter(today.plusDays(DUE_TO_MAX_DAYS))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "到期日截止不能晚于今天 + " + DUE_TO_MAX_DAYS + " 天（排程不是查全量应收）");
        }
        if (dueFrom != null && dueFrom.isAfter(dueTo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "到期日起始不能晚于截止");
        }
        boolean withOverdue = includeOverdue == null || includeOverdue;
        LambdaQueryWrapper<FinReceivable> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(FinReceivable::getStatus, "OPEN", "PARTIAL");
        if (customerId != null) {
            wrapper.eq(FinReceivable::getCustomerId, customerId);
        }
        wrapper.le(FinReceivable::getDueDate, dueTo);
        if (dueFrom != null) {
            wrapper.ge(FinReceivable::getDueDate, dueFrom);
        }
        wrapper.orderByAsc(FinReceivable::getCustomerId).orderByAsc(FinReceivable::getDueDate);
        List<FinReceivable> receivables = receivableMapper.selectList(wrapper);
        // 催收概况一次批量补齐（M85 口径单一来源）
        collectionLogService.fillCollectionSummary(receivables);
        Map<Long, PartnerRef> refs = loadCustomerRefs(receivables.stream()
                .map(FinReceivable::getCustomerId).filter(Objects::nonNull).collect(Collectors.toSet()));

        ReceiptRunCandidates view = new ReceiptRunCandidates();
        List<ReceiptRunCandidates.Group> groups = new ArrayList<>();
        BigDecimal totalUnsettled = BigDecimal.ZERO;
        int dueCount = 0;
        int overdueCount = 0;
        Map<Long, List<FinReceivable>> byCustomer = receivables.stream()
                .collect(Collectors.groupingBy(FinReceivable::getCustomerId, LinkedHashMap::new, Collectors.toList()));
        for (Map.Entry<Long, List<FinReceivable>> e : byCustomer.entrySet()) {
            ReceiptRunCandidates.Group g = new ReceiptRunCandidates.Group();
            g.setCustomerId(e.getKey());
            PartnerRef ref = refs.get(e.getKey());
            g.setCustomerName(ref != null ? ref.name() : null);
            List<ReceiptRunCandidates.Row> rows = new ArrayList<>();
            BigDecimal groupTotal = BigDecimal.ZERO;
            for (FinReceivable ar : e.getValue()) {
                BigDecimal unsettled = unsettled(ar);
                if (unsettled.signum() <= 0) {
                    continue;
                }
                ReceiptRunCandidates.Row r = new ReceiptRunCandidates.Row();
                r.setReceivableId(String.valueOf(ar.getId()));
                r.setDocNo(ar.getDocNo());
                r.setBizType(ar.getBizType());
                r.setBizNo(ar.getBizNo());
                r.setDueDate(ar.getDueDate());
                int overdueDays = ar.getDueDate() == null ? 0
                        : (int) Math.max(0, ChronoUnit.DAYS.between(ar.getDueDate(), today));
                r.setOverdueDays(overdueDays);
                r.setAmount(ar.getAmount());
                r.setSettledAmount(ar.getSettledAmount());
                r.setUnsettledAmount(unsettled);
                // 建议收款额 = 未结额：客户承诺金额只在催收记录里，不自动带入（D17）
                r.setSuggestedAmount(unsettled);
                r.setCollectCount(ar.getCollectCount());
                r.setLastCollectDate(ar.getLastCollectDate());
                r.setPromiseDate(ar.getPromiseDate());
                r.setPromiseAmount(ar.getPromiseAmount());
                r.setPromiseStatus(ar.getPromiseStatus());
                r.setPromiseDays(ar.getPromiseDays());
                if (overdueDays > 0) {
                    overdueCount++;
                }
                if (!withOverdue && overdueDays > 0) {
                    continue;
                }
                rows.add(r);
                groupTotal = groupTotal.add(unsettled);
                dueCount++;
            }
            if (rows.isEmpty()) {
                continue;
            }
            rows.sort(Comparator.comparing(ReceiptRunCandidates.Row::getDueDate,
                    Comparator.nullsLast(Comparator.naturalOrder())));
            g.setRows(rows);
            g.setTotalUnsettled(groupTotal);
            groups.add(g);
            totalUnsettled = totalUnsettled.add(groupTotal);
        }
        view.setGroups(groups);
        view.setTotalUnsettled(totalUnsettled);
        view.setDueCount(dueCount);
        view.setOverdueCount(overdueCount);
        view.setAsOf(today);
        return view;
    }

    // ------------------------------------------------------------------ 批次查询

    public IPage<FinReceiptRun> page(long pageNum, long pageSize, String status, Long customerId,
                                     LocalDate receiptFrom, LocalDate receiptTo, String keyword) {
        LambdaQueryWrapper<FinReceiptRun> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status)) {
            wrapper.eq(FinReceiptRun::getStatus, status.toUpperCase());
        }
        if (customerId != null) {
            wrapper.eq(FinReceiptRun::getCustomerId, customerId);
        }
        if (receiptFrom != null) {
            wrapper.ge(FinReceiptRun::getReceiptDate, receiptFrom);
        }
        if (receiptTo != null) {
            wrapper.le(FinReceiptRun::getReceiptDate, receiptTo);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinReceiptRun::getDocNo, keyword)
                    .or().like(FinReceiptRun::getRemark, keyword));
        }
        wrapper.orderByDesc(FinReceiptRun::getCreatedTime);
        IPage<FinReceiptRun> page = runMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillCustomerNames(page.getRecords());
        return page;
    }

    public FinReceiptRun detail(Long id) {
        FinReceiptRun run = require(id);
        fillCustomerNames(List.of(run));
        run.setItems(itemMapper.selectList(new LambdaQueryWrapper<FinReceiptRunItem>()
                .eq(FinReceiptRunItem::getRunId, id)
                .orderByAsc(FinReceiptRunItem::getDueDate)
                .orderByAsc(FinReceiptRunItem::getId)));
        return run;
    }

    // ------------------------------------------------------------------ 建批

    /** 建批（DRAFT，不动任何账）：一个客户 + 一种方式 + 一个收款日（D1） */
    @Transactional
    public FinReceiptRun create(ReceiptRunSaveRequest req) {
        String method = normalizeMethod(req.getMethod());
        LocalDate receiptDate = req.getReceiptDate() == null ? LocalDate.now() : req.getReceiptDate();
        if (receiptDate.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收款日不能晚于今天");
        }
        if (req.getCustomerId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择客户（一个收款批只能有一个客户）");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请至少选择一张应收");
        }
        if (req.getItems().size() > MAX_ITEMS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单批最多 " + MAX_ITEMS + " 张应收，请拆批");
        }
        Set<Long> seen = new HashSet<>();
        List<FinReceiptRunItem> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (ReceiptRunSaveRequest.Item it : req.getItems()) {
            if (it.getReceivableId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "应收单 id 不能为空");
            }
            if (!seen.add(it.getReceivableId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一张应收在批次里出现了两次");
            }
            FinReceivable ar = receivableMapper.selectById(it.getReceivableId());
            if (ar == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在：" + it.getReceivableId());
            }
            if (!req.getCustomerId().equals(ar.getCustomerId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "应收单 " + ar.getDocNo() + " 不属于所选客户，一个收款批不能跨客户");
            }
            if (!"OPEN".equals(ar.getStatus()) && !"PARTIAL".equals(ar.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "应收单 " + ar.getDocNo() + " 当前状态为 " + ar.getStatus() + "，不能再收款");
            }
            BigDecimal unsettled = unsettled(ar);
            BigDecimal amount = it.getAmount() == null ? unsettled : it.getAmount();
            amount = amount.setScale(4, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "应收单 " + ar.getDocNo() + " 本次收款金额必须大于 0");
            }
            if (amount.compareTo(unsettled) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "应收单 " + ar.getDocNo() + " 收款金额超过未结金额（剩余 " + unsettled.toPlainString() + "）");
            }
            FinReceiptRunItem item = new FinReceiptRunItem();
            item.setReceivableId(ar.getId());
            item.setReceivableDocNo(ar.getDocNo());
            item.setDueDate(ar.getDueDate());
            item.setUnsettledAmount(unsettled);
            item.setAmount(amount);
            items.add(item);
            total = total.add(amount);
        }

        FinReceiptRun run = new FinReceiptRun();
        run.setDocNo(nextDocNo());
        run.setCustomerId(req.getCustomerId());
        run.setMethod(method);
        run.setReceiptDate(receiptDate);
        run.setTotalAmount(total);
        run.setItemCount(items.size());
        run.setStatus(FinReceiptRun.STATUS_DRAFT);
        run.setRemark(trimTo(req.getRemark(), 255));
        runMapper.insert(run);
        for (FinReceiptRunItem item : items) {
            item.setRunId(run.getId());
            itemMapper.insert(item);
        }
        fillCustomerNames(List.of(run));
        run.setItems(itemMapper.selectList(new LambdaQueryWrapper<FinReceiptRunItem>()
                .eq(FinReceiptRunItem::getRunId, run.getId())));
        return run;
    }

    // ------------------------------------------------------------------ 执行 / 作废 / 删除

    /**
     * 执行收款：逐行核销（{@code ArapService.settleForReceiptRun}）+ 整批 1 张凭证 + POSTED。
     *
     * <p>幂等靠状态 CAS（D11）：先条件更新 DRAFT→POSTED 抢执行权，抢不到就返回现状。
     * 顺序「先 CAS 抢锁 → 再逐行核销 → 再记账」，任一步抛异常整批回滚（含 CAS）。
     */
    @Transactional
    public FinReceiptRun post(Long id) {
        FinReceiptRun run = require(id);
        if (run.isPosted()) {
            return run;
        }
        if (!run.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "收款批 " + run.getDocNo() + " 当前状态为 " + run.getStatus() + "，不能执行");
        }
        FinReceiptRun patch = new FinReceiptRun();
        patch.setStatus(FinReceiptRun.STATUS_POSTED);
        // update(entity, wrapper)：MetaObjectHandler 自己填 updated_time，
        // 再在 wrapper 里 .set(updatedTime) 会让 SQL 出现两次赋值（坑 86）
        int rows = runMapper.update(patch, new LambdaUpdateWrapper<FinReceiptRun>()
                .eq(FinReceiptRun::getId, id)
                .eq(FinReceiptRun::getStatus, FinReceiptRun.STATUS_DRAFT));
        if (rows == 0) {
            return require(id);
        }

        List<FinReceiptRunItem> items = itemMapper.selectList(new LambdaQueryWrapper<FinReceiptRunItem>()
                .eq(FinReceiptRunItem::getRunId, id)
                .orderByAsc(FinReceiptRunItem::getId));
        String cashSubject = arapService.settleSubject(run.getMethod());
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (FinReceiptRunItem item : items) {
            FinSettlement settlement = arapService.settleForReceiptRun(item.getReceivableId(), item.getAmount(),
                    run.getReceiptDate(), run.getMethod(), run.getId(), run.getDocNo());
            // 贷方一应收一行：财务在明细账上要能逐张对应收单核销
            lines.add(line("批量收款 " + run.getDocNo() + " ← " + item.getReceivableDocNo(),
                    SUBJECT_AR, null, item.getAmount()));
            total = total.add(item.getAmount());
            if (!item.getAmount().equals(settlement.getAmount())) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "收款批明细金额与核销金额不一致");
            }
        }
        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收款批合计金额必须大于 0");
        }
        lines.add(line("批量收款 " + run.getDocNo() + "（" + items.size() + " 笔）", cashSubject, total, null));

        VoucherPostRequest vreq = new VoucherPostRequest();
        vreq.setBizType(VoucherBizType.RECEIPT_RUN.name());
        vreq.setBizId(run.getId());
        vreq.setBizNo(run.getDocNo());
        vreq.setVoucherDate(run.getReceiptDate());
        vreq.setRemark("批量收款 " + run.getDocNo() + "，" + items.size() + " 笔，结算方式 " + run.getMethod());
        vreq.setLines(lines);
        FinVoucher voucher = financeService.post(vreq);

        FinReceiptRun patch2 = new FinReceiptRun();
        // updateById 必须带主键，漏了就是 WHERE id = null（静默 0 行，凭证号回填不上，坑 198）
        patch2.setId(id);
        patch2.setVoucherId(voucher.getId());
        patch2.setVoucherNo(voucher.getDocNo());
        patch2.setTotalAmount(total);
        patch2.setItemCount(items.size());
        runMapper.updateById(patch2);
        return require(id);
    }

    /**
     * 作废：红冲 1 张凭证 + 回退 N 张应收 + 核销行置 REVERSED，同一事务。红冲日期取今天（D13）。
     */
    @Transactional
    public FinReceiptRun voidRun(Long id, String remark) {
        FinReceiptRun run = require(id);
        if (run.isVoid()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "收款批 " + run.getDocNo() + " 已作废，请勿重复操作");
        }
        if (!run.isPosted()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "收款批 " + run.getDocNo() + " 还没执行，草稿可直接删除");
        }
        FinVoucher origin = arapService.receiptRunVoucher(run.getId());
        if (origin == null || !"POSTED".equals(origin.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "收款批 " + run.getDocNo() + " 的原凭证已冲销或未记账，无法作废");
        }
        List<FinReceiptRunItem> items = itemMapper.selectList(new LambdaQueryWrapper<FinReceiptRunItem>()
                .eq(FinReceiptRunItem::getRunId, id));
        String cashSubject = arapService.settleSubject(run.getMethod());
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (FinReceiptRunItem item : items) {
            FinSettlement s = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                    .eq(FinSettlement::getBatchId, run.getId())
                    .eq(FinSettlement::getBatchType, FinSettlement.BATCH_TYPE_RECEIPT_RUN)
                    .eq(FinSettlement::getTargetId, item.getReceivableId())
                    .eq(FinSettlement::getStatus, FinSettlement.STATUS_NORMAL)
                    .last("LIMIT 1"));
            if (s == null) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "收款批 " + run.getDocNo() + " 的核销行已不存在（应收 " + item.getReceivableDocNo() + "），请人工核对");
            }
            BigDecimal amount = s.getAmount() == null ? BigDecimal.ZERO : s.getAmount();
            FinReceivable ar = receivableMapper.selectById(item.getReceivableId());
            if (ar == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "应收单不存在：" + item.getReceivableDocNo());
            }
            BigDecimal settled = ar.getSettledAmount() == null ? BigDecimal.ZERO : ar.getSettledAmount();
            BigDecimal newSettled = settled.subtract(amount);
            if (newSettled.signum() < 0) {
                newSettled = BigDecimal.ZERO;
            }
            BigDecimal arTotal = ar.getAmount() == null ? BigDecimal.ZERO : ar.getAmount();
            ar.setSettledAmount(newSettled);
            ar.setStatus(newSettled.signum() <= 0 ? "OPEN"
                    : (newSettled.compareTo(arTotal) >= 0 ? "SETTLED" : "PARTIAL"));
            LambdaUpdateWrapper<FinReceivable> up = new LambdaUpdateWrapper<FinReceivable>()
                    .eq(FinReceivable::getId, ar.getId())
                    .set(FinReceivable::getSettledAmount, ar.getSettledAmount())
                    .set(FinReceivable::getStatus, ar.getStatus())
                    .set(FinReceivable::getUpdatedTime, LocalDateTime.now());
            if (receivableMapper.update(null, up) == 0) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                        "应收单 " + ar.getDocNo() + " 已被他人修改，请刷新重试");
            }
            s.setStatus(FinSettlement.STATUS_REVERSED);
            s.setReversedDate(LocalDate.now());
            if (settlementMapper.updateById(s) == 0) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "核销行已被他人修改，请刷新重试");
            }
            lines.add(line("收款批作废 " + run.getDocNo() + " → " + item.getReceivableDocNo(),
                    SUBJECT_AR, amount, null));
            total = total.add(amount);
        }
        lines.add(line("收款批作废 " + run.getDocNo() + "（红冲原凭证 " + origin.getDocNo() + "）",
                cashSubject, null, total));

        VoucherPostRequest vreq = new VoucherPostRequest();
        vreq.setBizType(VoucherBizType.RECEIPT_RUN_REVERSAL.name());
        vreq.setBizId(run.getId());
        vreq.setBizNo(run.getDocNo());
        vreq.setVoucherDate(LocalDate.now());
        vreq.setRemark("收款批作废 " + run.getDocNo() + "，红冲原凭证 " + origin.getDocNo()
                + (StringUtils.hasText(remark) ? "，原因 " + remark : ""));
        vreq.setLines(lines);
        financeService.post(vreq);

        LambdaUpdateWrapper<FinReceiptRun> cas = new LambdaUpdateWrapper<FinReceiptRun>()
                .eq(FinReceiptRun::getId, id)
                .eq(FinReceiptRun::getStatus, FinReceiptRun.STATUS_POSTED)
                .set(FinReceiptRun::getStatus, FinReceiptRun.STATUS_VOID)
                .set(FinReceiptRun::getUpdatedTime, LocalDateTime.now());
        if (runMapper.update(null, cas) == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "收款批已被他人修改，请刷新重试");
        }
        return require(id);
    }

    /** 删草稿：POSTED/VOID 一律拒绝（留痕，坑 18） */
    @Transactional
    public void delete(Long id) {
        FinReceiptRun run = require(id);
        if (!run.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "收款批 " + run.getDocNo() + " 已执行，不能删除（需要撤销请制作红冲）");
        }
        itemMapper.delete(new LambdaQueryWrapper<FinReceiptRunItem>().eq(FinReceiptRunItem::getRunId, id));
        runMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 内部

    private FinReceiptRun require(Long id) {
        FinReceiptRun run = runMapper.selectById(id);
        if (run == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "收款批不存在");
        }
        return run;
    }

    private BigDecimal unsettled(FinReceivable ar) {
        BigDecimal amount = ar.getAmount() == null ? BigDecimal.ZERO : ar.getAmount();
        BigDecimal settled = ar.getSettledAmount() == null ? BigDecimal.ZERO : ar.getSettledAmount();
        return amount.subtract(settled);
    }

    private String normalizeMethod(String method) {
        String m = method == null ? "" : method.trim().toUpperCase();
        if (m.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择收款方式");
        }
        if (!METHODS.contains(m)) {
            String hint = switch (m) {
                case "BILL" -> "票据收款请在「应收票据」页面操作（收票 / 托收 / 贴现 / 背书）";
                case "PREPAY" -> "预收款冲抵本项目暂未开放，请按普通收款录入";
                default -> "收款方式只能是 CASH / BANK / OTHER，当前：" + method;
            };
            throw new BusinessException(ErrorCode.PARAM_ERROR, hint);
        }
        return m;
    }

    /**
     * 单号 RC + yyyyMMdd + 3 位。
     * <p>走 {@code selectMaxDocNoIncludeDeleted}（坑 17）：删掉当天最后一张草稿后按未删行取 max 会回退，撞唯一键。
     */
    private String nextDocNo() {
        String p = "RC" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String max = runMapper.selectMaxDocNoIncludeDeleted(p);
        int seq = 1;
        if (max != null && max.startsWith(p)) {
            try {
                seq = Integer.parseInt(max.substring(p.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return p + String.format("%03d", seq);
    }

    private VoucherPostRequest.Line line(String summary, String subject, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subject);
        l.setDebitAmount(debit);
        l.setCreditAmount(credit);
        return l;
    }

    private void fillCustomerNames(List<FinReceiptRun> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Set<Long> ids = rows.stream().map(FinReceiptRun::getCustomerId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, PartnerRef> refs = loadCustomerRefs(ids);
        for (FinReceiptRun r : rows) {
            PartnerRef ref = refs.get(r.getCustomerId());
            if (ref != null) {
                r.setCustomerName(ref.name());
            }
        }
    }

    private Map<Long, PartnerRef> loadCustomerRefs(Set<Long> ids) {
        if (ids.isEmpty()) {
            return new HashMap<>();
        }
        PartnerDirectory dir = directoryProvider.orderedStream().findFirst().orElse(null);
        if (dir == null) {
            // 没有客户目录组件时不阻断（名称只是展示，核销与记账不依赖它）
            return new HashMap<>();
        }
        return dir.load(PartnerDirectory.TYPE_CUSTOMER, ids);
    }

    private String trimTo(String v, int max) {
        if (!StringUtils.hasText(v)) {
            return null;
        }
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** 供前端下拉：可选收款方式（与 {@link #METHODS} 单一来源） */
    public static List<String> methods() {
        return METHODS.stream().sorted().toList();
    }
}
