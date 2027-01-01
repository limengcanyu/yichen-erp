package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.AgingSummary;
import com.yichen.finance.dto.AgingTotal;
import com.yichen.finance.dto.BadDebtBucketRow;
import com.yichen.finance.dto.BadDebtDocView;
import com.yichen.finance.dto.BadDebtPreviewView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinBadDebtProvision;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinBadDebtProvisionMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 应收坏账准备计提（M142，设计见 {@code docs/bad-debt-provision-design.md}）。
 *
 * <p>要解决的问题：12 开头科目只有 {@code 1221 其他应收款}，{@code 1231 坏账准备} 压根不存在，
 * 资产负债表「应收账款」行只有 1122（总额列示）。财务月结的标准动作「计提坏账准备」在本系统里做不了，
 * 只能账外手工算、手工录凭证——那会绕开「凭证必有业务载体」的约束。
 *
 * <p>做法：按账龄四档金额 × 四档比例算<b>目标准备</b>，与 1231 当前贷方余额比较，差额补提或冲回。
 *
 * <p>四条不可省的约束：
 * <ol>
 *   <li>分档金额<b>直接调 {@code AgingService}</b>，不自己写 SQL（D1）——账龄表刚在 M62 做过时点重放修正，
 *       另写一份就会给出第二个数字（AGENTS 坑 62）；</li>
 *   <li>按<b>目标余额</b>而不是「本期新增 × 比例」计提（D4）——否则已收回的应收对应的准备永远挂在账上；</li>
 *   <li>同一期间只允许一张有效单，靠 DDL 的<b>部分唯一索引</b>兜并发（AGENTS 坑 25），服务层先查只为友好文案；</li>
 *   <li>作废凭证必须换 bizType（{@code BAD_DEBT_PROVISION_REVERSAL}）：{@code FinanceService.post} 的幂等键是
 *       {@code bizType + bizId}，复用同类型会被原样返回计提那张凭证（AGENTS 坑 206）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class BadDebtProvisionService {

    private static final Logger log = LoggerFactory.getLogger(BadDebtProvisionService.class);

    /** 坏账准备（备抵科目，贷方增） */
    public static final String SUBJECT_PROVISION = "1231";
    /** 资产减值损失 */
    public static final String SUBJECT_LOSS = "6702";

    /** 四档默认比例：0~30 天 1%、31~60 天 5%、61~90 天 20%、90 天以上 50% */
    public static final BigDecimal DEFAULT_RATE_0_30 = new BigDecimal("0.01");
    public static final BigDecimal DEFAULT_RATE_31_60 = new BigDecimal("0.05");
    public static final BigDecimal DEFAULT_RATE_61_90 = new BigDecimal("0.20");
    public static final BigDecimal DEFAULT_RATE_OVER_90 = new BigDecimal("0.50");

    /** 分币级忽略阈值：比「分」更小的差额不出凭证（0 金额分录会被 FinanceService.post 拒，坑 35/45） */
    private static final BigDecimal EPS = new BigDecimal("0.005");
    private static final int RATE_SCALE = 6;
    private static final int AMOUNT_SCALE = 4;
    private static final int MONEY_SCALE = 2;

    /** 比例上限 100%：超过就是「全额计提」，多半是手误（打成了 1 而不是 0.01） */
    private static final BigDecimal MAX_RATE = BigDecimal.ONE;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 计提单单号前缀 */
    private static final String DOC_PREFIX = "BP";

    private final FinBadDebtProvisionMapper provisionMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;
    private final AgingService agingService;

    // ---------------------------------------------------------------- 预览（只读）

    /**
     * 预览：只算不写。四档金额来自账龄服务，比例可调（页面即时重算），并给出能否直接生成的结论。
     */
    public BadDebtPreviewView preview(LocalDate asOf, BigDecimal r0, BigDecimal r1,
                                      BigDecimal r2, BigDecimal r3) {
        return compute(asOf, rates(r0, r1, r2, r3), true);
    }

    // ---------------------------------------------------------------- 生成

    /**
     * 生成计提单 + 凭证。差额不足 1 分时单据照常落库但不出凭证（页面显示「差额不足 1 分，未生成凭证」）。
     */
    @Transactional
    public BadDebtDocView generate(LocalDate asOf, BigDecimal r0, BigDecimal r1,
                                   BigDecimal r2, BigDecimal r3, String remark) {
        List<BigDecimal> rates = rates(r0, r1, r2, r3);
        BadDebtPreviewView p = compute(asOf, rates, true);
        if (p.isExistingDoc()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有有效计提单 " + p.getExistingDocNo()
                            + "，请先作废再重新计提");
        }
        if (p.isPeriodClosed()) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p.getPeriod() + " 已关账，不能再计提坏账准备");
        }

        FinBadDebtProvision doc = new FinBadDebtProvision();
        doc.setId(com.baomidou.mybatisplus.core.toolkit.IdWorker.getId());
        doc.setDocNo(nextDocNo());
        doc.setPeriod(p.getPeriod());
        doc.setAsOfDate(p.getAsOfDate());
        doc.setBucket0To30(p.getRows().get(0).getAmount());
        doc.setBucket31To60(p.getRows().get(1).getAmount());
        doc.setBucket61To90(p.getRows().get(2).getAmount());
        doc.setBucketOver90(p.getRows().get(3).getAmount());
        doc.setRate0To30(rates.get(0));
        doc.setRate31To60(rates.get(1));
        doc.setRate61To90(rates.get(2));
        doc.setRateOver90(rates.get(3));
        doc.setTargetAmount(p.getTargetAmount());
        doc.setOpeningBalance(p.getOpeningBalance());
        doc.setDiffAmount(p.getDiffAmount());
        doc.setStatus(FinBadDebtProvision.STATUS_POSTED);
        doc.setRemark(StringUtils.hasText(remark) ? remark.trim() : null);

        if (!BadDebtPreviewView.ACTION_NONE.equals(p.getAction())) {
            FinVoucher voucher = postVoucher(doc, p.getDiffAmount(), remark);
            doc.setVoucherId(voucher.getId());
        }

        try {
            provisionMapper.insert(doc);
        } catch (DuplicateKeyException e) {
            // 并发第二次点击：部分唯一索引兜住（AGENTS 坑 25/52）
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有有效计提单，请刷新后查看");
        }

        log.info("M142 坏账准备计提 {}：期间 {} 目标 {} 期初 {} 差额 {}（凭证 {}）",
                doc.getDocNo(), doc.getPeriod(), p.getTargetAmount().toPlainString(),
                p.getOpeningBalance().toPlainString(), p.getDiffAmount().toPlainString(),
                doc.getVoucherId() == null ? "无" : String.valueOf(doc.getVoucherId()));
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 作废（红冲）

    /**
     * 作废：红冲凭证落<b>原期间期末</b>（与 M105 同款）——红冲落在今天的话，账龄基准日的账又回到计提前的数，
     * 但今天再算一次的账龄已经变了，两个数字对不上。代价是原期间必须未关账。
     */
    @Transactional
    public BadDebtDocView reverse(Long id, String reason) {
        FinBadDebtProvision doc = requireDoc(id);
        if (!FinBadDebtProvision.STATUS_POSTED.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "计提单 " + doc.getDocNo() + " 已作废，不能重复作废");
        }
        periodService.requireOpen(doc.getAsOfDate());

        if (doc.getVoucherId() != null && nz(doc.getDiffAmount()).abs().compareTo(EPS) > 0) {
            FinVoucher voucher = postReversalVoucher(doc, reason);
            doc.setReversedVoucherId(voucher.getId());
        }
        doc.setStatus(FinBadDebtProvision.STATUS_REVERSED);
        doc.setReversedDate(LocalDate.now());
        if (StringUtils.hasText(reason)) {
            doc.setRemark(truncate((StringUtils.hasText(doc.getRemark()) ? doc.getRemark() + "；" : "")
                    + "作废：" + reason.trim(), 500));
        }
        requireUpdated(provisionMapper.updateById(doc), "计提单");

        log.info("M142 坏账准备计提作废 {}：差额 {}（红冲凭证 {}）",
                doc.getDocNo(), nz(doc.getDiffAmount()).toPlainString(),
                doc.getReversedVoucherId() == null ? "无" : String.valueOf(doc.getReversedVoucherId()));
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 查询

    public IPage<FinBadDebtProvision> list(String period, String status, int pageNum, int pageSize) {
        LambdaQueryWrapper<FinBadDebtProvision> w = new LambdaQueryWrapper<FinBadDebtProvision>()
                .eq(StringUtils.hasText(period), FinBadDebtProvision::getPeriod, period)
                .eq(StringUtils.hasText(status), FinBadDebtProvision::getStatus, status)
                .orderByDesc(FinBadDebtProvision::getPeriod)
                .orderByDesc(FinBadDebtProvision::getId);
        return provisionMapper.selectPage(new Page<>(pageNum, pageSize), w);
    }

    public BadDebtDocView detail(Long id) {
        FinBadDebtProvision doc = requireDoc(id);
        BadDebtDocView v = new BadDebtDocView();
        v.setId(doc.getId());
        v.setDocNo(doc.getDocNo());
        v.setPeriod(doc.getPeriod());
        v.setAsOfDate(doc.getAsOfDate());
        v.setStatus(doc.getStatus());
        v.setRows(List.of(
                bucketRow("0_30", "0~30 天", doc.getBucket0To30(), doc.getRate0To30()),
                bucketRow("31_60", "31~60 天", doc.getBucket31To60(), doc.getRate31To60()),
                bucketRow("61_90", "61~90 天", doc.getBucket61To90(), doc.getRate61To90()),
                bucketRow("OVER_90", "90 天以上", doc.getBucketOver90(), doc.getRateOver90())));
        v.setOutstandingTotal(nz(doc.getBucket0To30()).add(nz(doc.getBucket31To60()))
                .add(nz(doc.getBucket61To90())).add(nz(doc.getBucketOver90())));
        v.setTargetAmount(doc.getTargetAmount());
        v.setOpeningBalance(doc.getOpeningBalance());
        v.setDiffAmount(doc.getDiffAmount());
        v.setAction(actionOf(nz(doc.getDiffAmount())));
        v.setVoucherId(doc.getVoucherId());
        v.setVoucherNo(voucherNo(doc.getVoucherId()));
        v.setReversedVoucherId(doc.getReversedVoucherId());
        v.setReversedVoucherNo(voucherNo(doc.getReversedVoucherId()));
        v.setReversedDate(doc.getReversedDate());
        v.setRemark(doc.getRemark());
        v.setCreatedBy(doc.getCreatedBy());
        v.setCreatedTime(doc.getCreatedTime());
        return v;
    }

    // ---------------------------------------------------------------- 计算

    /**
     * @param checkFuture 是否校验「基准日不能晚于今天」。**只有入口（preview / generate）为 true**，
     *                    关账检查复用本方法时必须为 false —— 当期关账要问的正是「月末那一天够不够」，
     *                    期末日必然晚于今天，硬校验会让检查项永远「未完成」并把事务标成 rollback-only
     *                    （AGENTS 坑 70：入口层规则被别的服务复用就成硬伤）
     */
    private BadDebtPreviewView compute(LocalDate asOf, List<BigDecimal> rates, boolean checkFuture) {
        LocalDate day = normalizeAsOf(asOf, checkFuture);
        String period = YearMonth.from(day).format(PERIOD_FMT);

        // 分档金额直接取账龄服务（D1）：账龄基准用业务日期，与账龄表「按业务日期」口径同一个入口
        AgingSummary aging = agingService.summary(AgingService.TYPE_RECEIVABLE, day,
                AgingService.BASIS_BIZ_DATE, null, null, null, null, checkFuture);
        AgingTotal total = aging.getTotal();

        List<BadDebtBucketRow> rows = List.of(
                bucketRow("0_30", "0~30 天", nz(total.getBucket0To30()), rates.get(0)),
                bucketRow("31_60", "31~60 天", nz(total.getBucket31To60()), rates.get(1)),
                bucketRow("61_90", "61~90 天", nz(total.getBucket61To90()), rates.get(2)),
                bucketRow("OVER_90", "90 天以上", nz(total.getBucketOver90()), rates.get(3)));

        BigDecimal outstanding = BigDecimal.ZERO;
        BigDecimal target = BigDecimal.ZERO;
        for (BadDebtBucketRow r : rows) {
            outstanding = outstanding.add(r.getAmount());
            target = target.add(r.getProvision());
        }
        // 1231 是贷方科目：subjectBalance 口径借正贷负，贷方余额取正数
        BigDecimal opening = nz(voucherMapper.selectDebitBalanceUntil(SUBJECT_PROVISION, day)).negate();
        BigDecimal diff = target.subtract(opening).setScale(MONEY_SCALE, RoundingMode.HALF_UP);

        BadDebtPreviewView v = new BadDebtPreviewView();
        v.setPeriod(period);
        v.setAsOfDate(day);
        v.setRows(rows);
        v.setOutstandingTotal(outstanding.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));
        v.setTargetAmount(target);
        v.setOpeningBalance(opening.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));
        v.setDiffAmount(diff);
        v.setAction(actionOf(diff));

        // 已有有效单（D9）
        FinBadDebtProvision existing = provisionMapper.selectOne(
                new LambdaQueryWrapper<FinBadDebtProvision>()
                        .eq(FinBadDebtProvision::getPeriod, period)
                        .eq(FinBadDebtProvision::getStatus, FinBadDebtProvision.STATUS_POSTED)
                        .last("LIMIT 1"));
        if (existing != null) {
            v.setExistingDoc(true);
            v.setExistingDocNo(existing.getDocNo());
            v.getBlockers().add("期间 " + period + " 已有有效计提单 " + existing.getDocNo() + "，请先作废");
        }
        v.setPeriodClosed(periodService.closedPeriods().contains(period));
        if (v.isPeriodClosed()) {
            v.getBlockers().add("期间 " + period + " 已关账，不能计提");
        }
        v.setGeneratable(v.getBlockers().isEmpty());

        if (outstanding.signum() == 0) {
            v.getNotes().add("该基准日没有未结应收，目标准备为 0"
                    + (opening.signum() > 0 ? "，本次将冲回全部已计提准备" : ""));
        }
        if (BadDebtPreviewView.ACTION_NONE.equals(v.getAction())) {
            v.getNotes().add("差额不足 1 分，无需调整（不会生成凭证）");
        }
        if (rates.stream().allMatch(r -> r.signum() == 0)) {
            v.getNotes().add("四档比例均为 0，目标准备为 0");
        }
        return v;
    }

    private List<BigDecimal> rates(BigDecimal r0, BigDecimal r1, BigDecimal r2, BigDecimal r3) {
        return List.of(checkRate(r0, DEFAULT_RATE_0_30, "0~30 天"),
                checkRate(r1, DEFAULT_RATE_31_60, "31~60 天"),
                checkRate(r2, DEFAULT_RATE_61_90, "61~90 天"),
                checkRate(r3, DEFAULT_RATE_OVER_90, "90 天以上"));
    }

    private BigDecimal checkRate(BigDecimal rate, BigDecimal dft, String label) {
        BigDecimal r = rate == null ? dft : rate;
        if (r.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "计提比例不能为负数");
        }
        if (r.compareTo(MAX_RATE) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    label + "计提比例不能超过 100%（1 = 100%）");
        }
        return r.setScale(RATE_SCALE, RoundingMode.HALF_UP);
    }

    private LocalDate normalizeAsOf(LocalDate asOf, boolean checkFuture) {
        LocalDate day = asOf == null ? LocalDate.now() : asOf;
        // 未来日期直接拒（不做 cap）：cap 会把用户选的 6 月 30 日悄悄改成今天，
        // 落账日期与用户意图不符、审计上看就是错账（与坑 68 的「快捷区间右端点」不同场景）
        if (checkFuture && day.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "计提基准日不能晚于今天");
        }
        return day;
    }

    private BadDebtBucketRow bucketRow(String key, String label, BigDecimal amount, BigDecimal rate) {
        BadDebtBucketRow r = new BadDebtBucketRow();
        r.setBucketKey(key);
        r.setBucketLabel(label);
        r.setAmount(amount.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));
        r.setRate(rate);
        // 逐档四舍五入到分再相加：先加总再舍入会让「目标 = Σ 档计提」这条恒等式在页面上差 1 分
        r.setProvision(amount.multiply(rate).setScale(MONEY_SCALE, RoundingMode.HALF_UP));
        return r;
    }

    private String actionOf(BigDecimal diff) {
        if (diff.compareTo(EPS) > 0) return BadDebtPreviewView.ACTION_PROVISION;
        if (diff.compareTo(EPS.negate()) < 0) return BadDebtPreviewView.ACTION_RELEASE;
        return BadDebtPreviewView.ACTION_NONE;
    }

    // ---------------------------------------------------------------- 凭证

    private FinVoucher postVoucher(FinBadDebtProvision doc, BigDecimal diff, String remark) {
        boolean provision = diff.signum() > 0;
        BigDecimal amount = diff.abs().setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        String summary = (provision ? "计提坏账准备 " : "冲回坏账准备 ") + doc.getPeriod();

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.BAD_DEBT_PROVISION.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(remark) ? remark.trim() : summary);
        req.setLines(provision
                // 补提：借 6702 资产减值损失 / 贷 1231 坏账准备
                ? List.of(line(summary, SUBJECT_LOSS, amount, BigDecimal.ZERO),
                          line(summary, SUBJECT_PROVISION, BigDecimal.ZERO, amount))
                // 冲回：借 1231 / 贷 6702
                : List.of(line(summary, SUBJECT_PROVISION, amount, BigDecimal.ZERO),
                          line(summary, SUBJECT_LOSS, BigDecimal.ZERO, amount)));
        return financeService.post(req);
    }

    private FinVoucher postReversalVoucher(FinBadDebtProvision doc, String reason) {
        BigDecimal amount = nz(doc.getDiffAmount()).abs().setScale(MONEY_SCALE, RoundingMode.HALF_UP);
        boolean wasProvision = nz(doc.getDiffAmount()).signum() > 0;
        String summary = "坏账准备计提作废 " + doc.getPeriod();

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.BAD_DEBT_PROVISION_REVERSAL.name());
        req.setBizId(doc.getId());
        req.setBizNo(doc.getDocNo());
        // 红冲落原期间期末：与 M105 同款理由，落在今天会让账龄基准日的账对不上
        req.setVoucherDate(doc.getAsOfDate());
        req.setRemark(StringUtils.hasText(reason) ? reason.trim() : summary);
        req.setLines(wasProvision
                // 原来补提过 → 反向：借 1231 / 贷 6702
                ? List.of(line(summary, SUBJECT_PROVISION, amount, BigDecimal.ZERO),
                          line(summary, SUBJECT_LOSS, BigDecimal.ZERO, amount))
                // 原来冲回过 → 反向：借 6702 / 贷 1231
                : List.of(line(summary, SUBJECT_LOSS, amount, BigDecimal.ZERO),
                          line(summary, SUBJECT_PROVISION, BigDecimal.ZERO, amount)));
        return financeService.post(req);
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode,
                                        BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subjectCode);
        l.setDebitAmount(debit);
        l.setCreditAmount(credit);
        return l;
    }

    // ---------------------------------------------------------------- 杂项

    private FinBadDebtProvision requireDoc(Long id) {
        FinBadDebtProvision doc = provisionMapper.selectById(id);
        if (doc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "坏账准备计提单不存在：" + id);
        }
        return doc;
    }

    private String voucherNo(Long voucherId) {
        if (voucherId == null) return null;
        FinVoucher v = voucherMapper.selectById(voucherId);
        return v == null ? null : v.getDocNo();
    }

    private String nextDocNo() {
        String p = DOC_PREFIX + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String max = provisionMapper.selectMaxDocNoIncludeDeleted(p);
        int seq = 1;
        if (StringUtils.hasText(max) && max.length() > p.length()) {
            try {
                seq = Integer.parseInt(max.substring(p.length())) + 1;
            } catch (NumberFormatException ignored) {
                seq = 1;
            }
        }
        return p + String.format("%03d", seq);
    }

    private void requireUpdated(int rows, String what) {
        // updateById 更新 0 行不抛异常（AGENTS 坑 52），并发被抢时必须自己拦
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, what + "已被他人修改，请刷新重试");
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 供关账检查复用：某基准日的目标准备（不写库） */
    public BigDecimal targetAmountAt(LocalDate asOf) {
        return compute(asOf, rates(null, null, null, null), false).getTargetAmount();
    }

    /** 供关账检查复用：某基准日 1231 贷方余额（正数） */
    public BigDecimal provisionBalanceAt(LocalDate asOf) {
        return nz(voucherMapper.selectDebitBalanceUntil(SUBJECT_PROVISION, asOf)).negate()
                .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    /** 供关账检查复用：某期间是否存在有效计提单 */
    public FinBadDebtProvision findActive(String period) {
        return provisionMapper.selectOne(new LambdaQueryWrapper<FinBadDebtProvision>()
                .eq(FinBadDebtProvision::getPeriod, period)
                .eq(FinBadDebtProvision::getStatus, FinBadDebtProvision.STATUS_POSTED)
                .last("LIMIT 1"));
    }

    /** 供测试与页面展示：当前四档默认比例 */
    public static List<BigDecimal> defaultRates() {
        return List.of(DEFAULT_RATE_0_30, DEFAULT_RATE_31_60, DEFAULT_RATE_61_90, DEFAULT_RATE_OVER_90);
    }

    /** 供关账检查复用：未结应收合计 */
    public BigDecimal outstandingAt(LocalDate asOf) {
        // 关账检查复用：不拒未来截止日（当期关账问的是月末那天，见 AgingService#summary 的 checkFuture）
        AgingSummary aging = agingService.summary(AgingService.TYPE_RECEIVABLE, asOf,
                AgingService.BASIS_BIZ_DATE, null, null, null, null, false);
        AgingTotal t = aging.getTotal();
        return nz(t.getBucket0To30()).add(nz(t.getBucket31To60()))
                .add(nz(t.getBucket61To90())).add(nz(t.getBucketOver90()));
    }

}
