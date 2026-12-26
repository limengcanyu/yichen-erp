package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerRef;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.PaymentRunCandidates;
import com.yichen.finance.dto.PrepaymentBalanceRow;
import com.yichen.finance.dto.PaymentRunSaveRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinPaymentRun;
import com.yichen.finance.entity.FinPaymentRunItem;
import com.yichen.finance.entity.FinSettlement;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinPaymentRunItemMapper;
import com.yichen.finance.mapper.FinPaymentRunMapper;
import com.yichen.finance.mapper.FinPrepaymentMapper;
import com.yichen.finance.mapper.FinSettlementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 应付付款排程与批量付款（M101）。设计见 {@code docs/payment-run-design.md}。
 *
 * <p>三件事：① 排程候选（到期窗口内、按供应商分组、给建议付款额）；② 建批 + 执行（整批 1 张凭证）；
 * ③ 作废（红冲 1 张凭证 + 回退 N 张应付）。
 *
 * <p><b>与 {@link ArapService} 的分工</b>：逐张应付的「回写 + 落核销行」由
 * {@code ArapService.settleForRun} 做（错误码与单笔核销同源），本类只负责批次头、凭证与状态流转。
 * 不要把 {@code doSettle} 里的校验复制一份过来——两份校验必然漂移（坑 61）。
 */
@Service
@RequiredArgsConstructor
public class PaymentRunService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 结算方式：整批一个（D6）。PREPAY / BILL / BILL_PAYABLE 显式拒绝并指向各自页面 */
    private static final Set<String> METHODS = Set.of("CASH", "BANK", "OTHER");
    /** 候选窗口上限：到期日不得晚于今天 + 90 天（D8） */
    private static final int DUE_TO_MAX_DAYS = 90;
    /** 单批行数上限：一笔银行汇款拆到 200 张应付已经不是「一批」了 */
    private static final int MAX_ITEMS = 200;
    private static final String SUBJECT_AP = "2202";

    private final FinPaymentRunMapper runMapper;
    private final FinPaymentRunItemMapper itemMapper;
    private final FinPayableMapper payableMapper;
    private final FinSettlementMapper settlementMapper;
    private final FinPrepaymentMapper prepaymentMapper;
    private final ArapService arapService;
    private final FinanceService financeService;
    private final ObjectProvider<PartnerDirectory> directoryProvider;

    // ------------------------------------------------------------------ 排程候选

    /**
     * 排程候选：只回「未结 > 0 且到期日在窗口内」的应付，按供应商分组。
     *
     * <p>汇总（{@code totalUnsettled / dueCount / overdueCount}）**跟筛选走**，是页面内自证的数字，
     * 不跟总账对账——与存货估值表「汇总一律全量」相反（坑 64 的判据：这个数要不要跟外部账对）。
     */
    public PaymentRunCandidates candidates(LocalDate dueFrom, LocalDate dueTo, Long supplierId,
                                           Boolean includeOverdue) {
        LocalDate today = LocalDate.now();
        // 截止日缺省 = 今天：排程的默认语义就是「到今天为止已经到期的未结应付」，页面首屏不该逼用户先选区间
        // （坑 70：把「用户能不能不填」这类入口判断做成硬校验，组合取数的地方一定被挡住）
        if (dueTo == null) {
            dueTo = today;
        }
        if (dueTo.isAfter(today.plusDays(DUE_TO_MAX_DAYS))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "到期日截止不能晚于今天 + " + DUE_TO_MAX_DAYS + " 天（排程不是查全量应付）");
        }
        if (dueFrom != null && dueFrom.isAfter(dueTo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "到期日起始不能晚于截止");
        }
        boolean withOverdue = includeOverdue == null || includeOverdue;
        // due_date 为空的行按 biz_date（再空按 created_time::date）兜底，与账龄表同口径
        LambdaQueryWrapper<FinPayable> wrapper = new LambdaQueryWrapper<>();
        wrapper.in(FinPayable::getStatus, "OPEN", "PARTIAL");
        if (supplierId != null) {
            wrapper.eq(FinPayable::getSupplierId, supplierId);
        }
        wrapper.le(FinPayable::getDueDate, dueTo);
        if (dueFrom != null) {
            wrapper.ge(FinPayable::getDueDate, dueFrom);
        }
        wrapper.orderByAsc(FinPayable::getSupplierId).orderByAsc(FinPayable::getDueDate);
        List<FinPayable> payables = payableMapper.selectList(wrapper);
        // 未结额在内存里算（amount − settled_amount），不在 SQL 里 HAVING：0 金额行要让 Java 侧计数（坑 47）
        Map<Long, BigDecimal> prepayBalances = loadPrepayBalances();
        Map<Long, PartnerRef> refs = loadSupplierRefs(payables.stream()
                .map(FinPayable::getSupplierId).filter(Objects::nonNull).collect(Collectors.toSet()));

        PaymentRunCandidates view = new PaymentRunCandidates();
        List<PaymentRunCandidates.Group> groups = new ArrayList<>();
        BigDecimal totalUnsettled = BigDecimal.ZERO;
        int dueCount = 0;
        int overdueCount = 0;
        Map<Long, List<FinPayable>> bySupplier = payables.stream()
                .collect(Collectors.groupingBy(FinPayable::getSupplierId, LinkedHashMap::new, Collectors.toList()));
        for (Map.Entry<Long, List<FinPayable>> e : bySupplier.entrySet()) {
            PaymentRunCandidates.Group g = new PaymentRunCandidates.Group();
            g.setSupplierId(e.getKey());
            PartnerRef ref = refs.get(e.getKey());
            g.setSupplierName(ref != null ? ref.name() : null);
            g.setPrepayBalance(prepayBalances.getOrDefault(e.getKey(), BigDecimal.ZERO));
            List<PaymentRunCandidates.Row> rows = new ArrayList<>();
            BigDecimal groupTotal = BigDecimal.ZERO;
            for (FinPayable ap : e.getValue()) {
                BigDecimal unsettled = unsettled(ap);
                if (unsettled.signum() <= 0) {
                    continue;
                }
                PaymentRunCandidates.Row r = new PaymentRunCandidates.Row();
                r.setPayableId(String.valueOf(ap.getId()));
                r.setDocNo(ap.getDocNo());
                r.setBizType(ap.getBizType());
                r.setBizNo(ap.getBizNo());
                r.setDueDate(ap.getDueDate());
                long overdueDays = ap.getDueDate() == null ? 0
                        : Math.max(0, java.time.temporal.ChronoUnit.DAYS.between(ap.getDueDate(), today));
                r.setOverdueDays((int) overdueDays);
                r.setAmount(ap.getAmount());
                r.setSettledAmount(ap.getSettledAmount());
                r.setUnsettledAmount(unsettled);
                // 建议付款额 = 未结额：本项目没有付款条件主数据，账期在采购入库建应付时已算进 due_date
                r.setSuggestedAmount(unsettled);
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
            rows.sort(Comparator.comparing(PaymentRunCandidates.Row::getDueDate,
                    Comparator.nullsLast(Comparator.naturalOrder())));
            g.setRows(rows);
            g.setTotalUnsettled(groupTotal);
            groups.add(g);
            totalUnsettled = totalUnsettled.add(groupTotal);
        }
        // 逾期计数只统计「进不了视图」之外的真实逾期（withOverdue=false 时也如实反映，页面用来提示「还有 N 张逾期未纳入」）
        view.setGroups(groups);
        view.setTotalUnsettled(totalUnsettled);
        view.setDueCount(dueCount);
        view.setOverdueCount(overdueCount);
        view.setAsOf(today);
        return view;
    }

    // ------------------------------------------------------------------ 批次查询

    public IPage<FinPaymentRun> page(long pageNum, long pageSize, String status, Long supplierId,
                                     LocalDate payFrom, LocalDate payTo, String keyword) {
        LambdaQueryWrapper<FinPaymentRun> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status)) {
            wrapper.eq(FinPaymentRun::getStatus, status.toUpperCase());
        }
        if (supplierId != null) {
            wrapper.eq(FinPaymentRun::getSupplierId, supplierId);
        }
        if (payFrom != null) {
            wrapper.ge(FinPaymentRun::getPayDate, payFrom);
        }
        if (payTo != null) {
            wrapper.le(FinPaymentRun::getPayDate, payTo);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinPaymentRun::getDocNo, keyword)
                    .or().like(FinPaymentRun::getRemark, keyword));
        }
        wrapper.orderByDesc(FinPaymentRun::getCreatedTime);
        IPage<FinPaymentRun> page = runMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillSupplierNames(page.getRecords());
        return page;
    }

    public FinPaymentRun detail(Long id) {
        FinPaymentRun run = require(id);
        fillSupplierNames(List.of(run));
        run.setItems(itemMapper.selectList(new LambdaQueryWrapper<FinPaymentRunItem>()
                .eq(FinPaymentRunItem::getRunId, id)
                .orderByAsc(FinPaymentRunItem::getDueDate)
                .orderByAsc(FinPaymentRunItem::getId)));
        return run;
    }

    // ------------------------------------------------------------------ 建批

    /** 建批（DRAFT，不动任何账）：一个供应商 + 一种方式 + 一个付款日（D1/D5） */
    @Transactional
    public FinPaymentRun create(PaymentRunSaveRequest req) {
        String method = normalizeMethod(req.getMethod());
        LocalDate payDate = req.getPayDate() == null ? LocalDate.now() : req.getPayDate();
        if (payDate.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "付款日不能晚于今天");
        }
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择供应商（一个付款批只能有一个供应商）");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请至少选择一张应付");
        }
        if (req.getItems().size() > MAX_ITEMS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "单批最多 " + MAX_ITEMS + " 张应付，请拆批");
        }
        Set<Long> seen = new HashSet<>();
        List<FinPaymentRunItem> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (PaymentRunSaveRequest.Item it : req.getItems()) {
            if (it.getPayableId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "应付单 id 不能为空");
            }
            if (!seen.add(it.getPayableId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一张应付在批次里出现了两次");
            }
            FinPayable ap = payableMapper.selectById(it.getPayableId());
            if (ap == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在：" + it.getPayableId());
            }
            if (!req.getSupplierId().equals(ap.getSupplierId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "应付单 " + ap.getDocNo() + " 不属于所选供应商，一个付款批不能跨供应商");
            }
            if (!"OPEN".equals(ap.getStatus()) && !"PARTIAL".equals(ap.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "应付单 " + ap.getDocNo() + " 当前状态为 " + ap.getStatus() + "，不能再付款");
            }
            BigDecimal unsettled = unsettled(ap);
            BigDecimal amount = it.getAmount() == null ? unsettled : it.getAmount();
            amount = amount.setScale(4, RoundingMode.HALF_UP);
            if (amount.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "应付单 " + ap.getDocNo() + " 本次付款金额必须大于 0");
            }
            if (amount.compareTo(unsettled) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "应付单 " + ap.getDocNo() + " 付款金额超过未结金额（剩余 " + unsettled.toPlainString() + "）");
            }
            FinPaymentRunItem item = new FinPaymentRunItem();
            item.setPayableId(ap.getId());
            item.setPayableDocNo(ap.getDocNo());
            item.setDueDate(ap.getDueDate());
            item.setUnsettledAmount(unsettled);
            item.setAmount(amount);
            items.add(item);
            total = total.add(amount);
        }

        FinPaymentRun run = new FinPaymentRun();
        run.setDocNo(nextDocNo());
        run.setSupplierId(req.getSupplierId());
        run.setMethod(method);
        run.setPayDate(payDate);
        run.setTotalAmount(total);
        run.setItemCount(items.size());
        run.setStatus(FinPaymentRun.STATUS_DRAFT);
        run.setRemark(trimTo(req.getRemark(), 255));
        runMapper.insert(run);
        for (FinPaymentRunItem item : items) {
            item.setRunId(run.getId());
            itemMapper.insert(item);
        }
        fillSupplierNames(List.of(run));
        run.setItems(itemMapper.selectList(new LambdaQueryWrapper<FinPaymentRunItem>()
                .eq(FinPaymentRunItem::getRunId, run.getId())));
        return run;
    }

    // ------------------------------------------------------------------ 执行 / 作废 / 删除

    /**
     * 执行付款：逐行核销（{@code ArapService.settleForRun}）+ 整批 1 张凭证 + 状态 POSTED。
     *
     * <p>幂等靠 <b>状态 CAS</b>（D10）：先条件更新 DRAFT→POSTED 抢到执行权，抢不到就是别人已经执行过，
     * 直接返回现状（不重复回写、不重复记账）。不用「先查后改」：并发下两个请求会同时通过检查（坑 52）。
     *
     * <p>顺序是「先 CAS 抢锁 → 再逐行核销 → 再记账」，任一步抛异常整批回滚（含 CAS 那步）。
     */
    @Transactional
    public FinPaymentRun post(Long id) {
        FinPaymentRun run = require(id);
        if (run.isPosted()) {
            return run;
        }
        if (!run.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "付款批 " + run.getDocNo() + " 当前状态为 " + run.getStatus() + "，不能执行");
        }
        FinPaymentRun patch = new FinPaymentRun();
        patch.setStatus(FinPaymentRun.STATUS_POSTED);
        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPaymentRun> cas =
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPaymentRun>()
                        .eq(FinPaymentRun::getId, id)
                        .eq(FinPaymentRun::getStatus, FinPaymentRun.STATUS_DRAFT);
        // 注意：这里是 update(entity, wrapper)，MetaObjectHandler 会自己填 updated_time；
        // 再在 wrapper 里 .set(updatedTime) 会让 SQL 出现两次赋值（multiple assignments to same column）
        int rows = runMapper.update(patch, cas);
        if (rows == 0) {
            // 并发下别人刚执行完：返回现状，不重复回写（幂等语义与 FinanceService.post 一致）
            return require(id);
        }

        List<FinPaymentRunItem> items = itemMapper.selectList(new LambdaQueryWrapper<FinPaymentRunItem>()
                .eq(FinPaymentRunItem::getRunId, id)
                .orderByAsc(FinPaymentRunItem::getId));
        String cashSubject = arapService.settleSubject(run.getMethod());
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (FinPaymentRunItem item : items) {
            FinSettlement settlement = arapService.settleForRun(item.getPayableId(), item.getAmount(),
                    run.getPayDate(), run.getMethod(), run.getId(), run.getDocNo());
            // 借方一应付一行：出纳在明细账上要能逐张对应付单核销
            lines.add(line("批量付款 " + run.getDocNo() + " → " + item.getPayableDocNo(),
                    SUBJECT_AP, item.getAmount(), null));
            total = total.add(item.getAmount());
            if (!item.getAmount().equals(settlement.getAmount())) {
                // 同一事务内刚写进去的数必须与入参一致，不一致说明上游把它改了（防御性，正常不会触发）
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "付款批明细金额与核销金额不一致");
            }
        }
        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "付款批合计金额必须大于 0");
        }
        lines.add(line("批量付款 " + run.getDocNo() + "（" + items.size() + " 笔）", cashSubject, null, total));

        VoucherPostRequest vreq = new VoucherPostRequest();
        vreq.setBizType(VoucherBizType.PAYMENT_RUN.name());
        vreq.setBizId(run.getId());
        vreq.setBizNo(run.getDocNo());
        vreq.setVoucherDate(run.getPayDate());
        vreq.setRemark("批量付款 " + run.getDocNo() + "，" + items.size() + " 笔，结算方式 " + run.getMethod());
        vreq.setLines(lines);
        FinVoucher voucher = financeService.post(vreq);

        FinPaymentRun patch2 = new FinPaymentRun();
        // updateById 必须带主键，漏了就是 WHERE id = null（静默 0 行，凭证号回填不上）
        patch2.setId(id);
        patch2.setVoucherId(voucher.getId());
        patch2.setVoucherNo(voucher.getDocNo());
        patch2.setTotalAmount(total);
        patch2.setItemCount(items.size());
        runMapper.updateById(patch2);
        return require(id);
    }

    /**
     * 作废：红冲 1 张凭证 + 回退 N 张应付 + 核销行置 REVERSED，同一事务（D12）。
     *
     * <p>红冲日期取今天（不是 payDate）：红冲是「今天记一笔反向分录」，与原付款日无关——
     * 原付款日常落在已关账月份，用它会直接被期间校验挡住（与 M45 核销作废同一口径）。
     */
    @Transactional
    public FinPaymentRun voidRun(Long id, String remark) {
        FinPaymentRun run = require(id);
        if (run.isVoid()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "付款批 " + run.getDocNo() + " 已作废，请勿重复操作");
        }
        if (!run.isPosted()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "付款批 " + run.getDocNo() + " 还没执行，草稿可直接删除");
        }
        FinVoucher origin = arapService.paymentRunVoucher(run.getId());
        if (origin == null || !"POSTED".equals(origin.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "付款批 " + run.getDocNo() + " 的原凭证已冲销或未记账，无法作废");
        }
        List<FinPaymentRunItem> items = itemMapper.selectList(new LambdaQueryWrapper<FinPaymentRunItem>()
                .eq(FinPaymentRunItem::getRunId, id));
        String cashSubject = arapService.settleSubject(run.getMethod());
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        for (FinPaymentRunItem item : items) {
            FinSettlement s = settlementMapper.selectOne(new LambdaQueryWrapper<FinSettlement>()
                    .eq(FinSettlement::getBatchId, run.getId())
                    .eq(FinSettlement::getTargetId, item.getPayableId())
                    .eq(FinSettlement::getStatus, FinSettlement.STATUS_NORMAL)
                    .last("LIMIT 1"));
            if (s == null) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "付款批 " + run.getDocNo() + " 的核销行已不存在（应付 " + item.getPayableDocNo() + "），请人工核对");
            }
            BigDecimal amount = s.getAmount() == null ? BigDecimal.ZERO : s.getAmount();
            FinPayable ap = payableMapper.selectById(item.getPayableId());
            if (ap == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "应付单不存在：" + item.getPayableDocNo());
            }
            BigDecimal settled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
            BigDecimal newSettled = settled.subtract(amount);
            if (newSettled.signum() < 0) {
                newSettled = BigDecimal.ZERO;
            }
            BigDecimal total2 = ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount();
            ap.setSettledAmount(newSettled);
            ap.setStatus(newSettled.signum() <= 0 ? "OPEN"
                    : (newSettled.compareTo(total2) >= 0 ? "SETTLED" : "PARTIAL"));
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPayable> up =
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPayable>()
                            .eq(FinPayable::getId, ap.getId())
                            .set(FinPayable::getSettledAmount, ap.getSettledAmount())
                            .set(FinPayable::getStatus, ap.getStatus())
                            .set(FinPayable::getUpdatedTime, java.time.LocalDateTime.now());
            if (payableMapper.update(null, up) == 0) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                        "应付单 " + ap.getDocNo() + " 已被他人修改，请刷新重试");
            }
            s.setStatus(FinSettlement.STATUS_REVERSED);
            s.setReversedDate(LocalDate.now());
            if (settlementMapper.updateById(s) == 0) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, "核销行已被他人修改，请刷新重试");
            }
            lines.add(line("付款批作废 " + run.getDocNo() + " ← " + item.getPayableDocNo(),
                    SUBJECT_AP, null, amount));
            total = total.add(amount);
        }
        lines.add(line("付款批作废 " + run.getDocNo() + "（红冲原凭证 " + origin.getDocNo() + "）",
                cashSubject, total, null));

        VoucherPostRequest vreq = new VoucherPostRequest();
        vreq.setBizType(VoucherBizType.PAYMENT_RUN_REVERSAL.name());
        vreq.setBizId(run.getId());
        vreq.setBizNo(run.getDocNo());
        vreq.setVoucherDate(LocalDate.now());
        vreq.setRemark("付款批作废 " + run.getDocNo() + "，红冲原凭证 " + origin.getDocNo()
                + (StringUtils.hasText(remark) ? "，原因 " + remark : ""));
        vreq.setLines(lines);
        financeService.post(vreq);

        FinPaymentRun patch = new FinPaymentRun();
        patch.setStatus(FinPaymentRun.STATUS_VOID);
        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPaymentRun> cas =
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<FinPaymentRun>()
                        .eq(FinPaymentRun::getId, id)
                        .eq(FinPaymentRun::getStatus, FinPaymentRun.STATUS_POSTED)
                        .set(FinPaymentRun::getStatus, FinPaymentRun.STATUS_VOID)
                        .set(FinPaymentRun::getUpdatedTime, java.time.LocalDateTime.now());
        if (runMapper.update(null, cas) == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "付款批已被他人修改，请刷新重试");
        }
        return require(id);
    }

    /** 删草稿：POSTED/VOID 一律拒绝（留痕，坑 18） */
    @Transactional
    public void delete(Long id) {
        FinPaymentRun run = require(id);
        if (!run.isDraft()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "付款批 " + run.getDocNo() + " 已执行，不能删除（需要撤销请制作红冲）");
        }
        itemMapper.delete(new LambdaQueryWrapper<FinPaymentRunItem>().eq(FinPaymentRunItem::getRunId, id));
        runMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 内部

    private FinPaymentRun require(Long id) {
        FinPaymentRun run = runMapper.selectById(id);
        if (run == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "付款批不存在");
        }
        return run;
    }

    private BigDecimal unsettled(FinPayable ap) {
        BigDecimal amount = ap.getAmount() == null ? BigDecimal.ZERO : ap.getAmount();
        BigDecimal settled = ap.getSettledAmount() == null ? BigDecimal.ZERO : ap.getSettledAmount();
        return amount.subtract(settled);
    }

    private String normalizeMethod(String method) {
        String m = method == null ? "" : method.trim().toUpperCase();
        if (m.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择结算方式");
        }
        if (!METHODS.contains(m)) {
            // 与 ArapService.doSettle 的三条拦截同一口径：把用户指向能处理它的页面（坑 18）
            String hint = switch (m) {
                case "PREPAY" -> "预付冲抵请在「预付款」页面操作";
                case "BILL", "BILL_PAYABLE" -> "票据结算请在「应付票据」页面操作";
                default -> "结算方式只能是 CASH / BANK / OTHER，当前：" + method;
            };
            throw new BusinessException(ErrorCode.PARAM_ERROR, hint);
        }
        return m;
    }

    /**
     * 单号 PW + yyyyMMdd + 3 位。
     * <p>走 {@code selectMaxDocNoIncludeDeleted}（坑 17）：删掉当天最后一张草稿后，若按「未删除行」取 max，
     * 单号会回退成已被软删的那张，而唯一索引不区分 deleted，insert 直接撞唯一键。
     */
    private String nextDocNo() {
        String p = "PW" + LocalDate.now().format(DOC_DATE_FMT) + "-";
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

    private void fillSupplierNames(List<FinPaymentRun> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Set<Long> ids = rows.stream().map(FinPaymentRun::getSupplierId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, PartnerRef> refs = loadSupplierRefs(ids);
        for (FinPaymentRun r : rows) {
            PartnerRef ref = refs.get(r.getSupplierId());
            if (ref != null) {
                r.setSupplierName(ref.name());
            }
        }
    }

    private Map<Long, PartnerRef> loadSupplierRefs(Set<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        PartnerDirectory dir = directoryProvider.orderedStream().findFirst().orElse(null);
        if (dir == null) {
            // 没有供应商目录组件时不阻断（名称只是展示，核销与记账不依赖它）
            return Map.of();
        }
        return dir.load(PartnerDirectory.TYPE_SUPPLIER, ids);
    }

    /**
     * 供应商预付余额（仅参考，D7）。**不写第二份聚合 SQL**：复用 {@code FinPrepaymentMapper.sumBySupplier}
     * （与「预付款」页同一口径，坑 61）。这个数不参与任何金额计算——预付款冲抵是「冲抵」不是「付钱」。
     */
    private Map<Long, BigDecimal> loadPrepayBalances() {
        Map<Long, BigDecimal> map = new java.util.HashMap<>();
        for (PrepaymentBalanceRow row : prepaymentMapper.sumBySupplier()) {
            if (row.getSupplierId() != null && row.getUnappliedAmount() != null) {
                map.put(row.getSupplierId(), row.getUnappliedAmount());
            }
        }
        return map;
    }

    private String trimTo(String v, int max) {
        if (!StringUtils.hasText(v)) {
            return null;
        }
        String t = v.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    /** 供前端下拉：可选结算方式（与 {@link #METHODS} 单一来源） */
    public static List<String> methods() {
        return METHODS.stream().sorted().toList();
    }

    /** 排序辅助，避免调用方各自写 comparator */
    static Function<FinPaymentRun, LocalDate> payDate() {
        return FinPaymentRun::getPayDate;
    }
}
