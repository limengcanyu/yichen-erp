package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.PriceDiffAllocPreview;
import com.yichen.finance.dto.PriceDiffAllocRequest;
import com.yichen.finance.dto.PriceDiffAllocView;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPeriod;
import com.yichen.finance.entity.FinPriceDiffAlloc;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinPriceDiffAllocMapper;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 材料成本差异期末分摊（M105，设计见 {@code docs/price-diff-alloc-design.md}）。
 *
 * <p>要解决的问题：M104 把「发票额 ≠ 暂估额」的差额记进 {@code 1404 材料成本差异} 且不重估库存成本，
 * 但**已销售的那部分**价差本该随出库成本进 {@code 6401}——现在一直挂在 1404，而 1404 在资负表
 * 「存货」行内，等于把已实现的差异算成了资产，毛利同时偏离。
 *
 * <p>做法：把 1404 截至期末的余额，按「本期存货被消耗的比例」切一刀转 6401，剩下的留在 1404
 * （在库那部分价差）。<b>科目级分摊，不建差异-批次映射</b>——价差来自发票，系统里没有也不需要
 * 「这笔差异属于哪几个批次」的对应关系（与 M87 批次级重估分工，设计 §2）。
 *
 * <p>三条不可省的约束：
 * <ol>
 *   <li>分母（可供成本）<b>不含 1404 自己</b>，否则分摊改余额、余额改比率，自指无解；</li>
 *   <li>一期只允许一张有效分摊单，靠 DDL 的<b>部分唯一索引</b>兜并发（AGENTS 坑 25），服务层先查只为了给友好文案；</li>
 *   <li>反做凭证必须换 bizType（{@code PRICE_DIFF_ALLOC_REVERSAL}）：{@code FinanceService.post} 的幂等键是
 *       {@code bizType + bizId}，复用同类型会被原样返回结转那张凭证（AGENTS 坑 206）。</li>
 * </ol>
 */
@Service
@RequiredArgsConstructor
public class PriceDiffAllocService {

    private static final Logger log = LoggerFactory.getLogger(PriceDiffAllocService.class);

    /** 材料成本差异 */
    public static final String SUBJECT_PRICE_DIFF = "1404";
    /** 主营业务成本 */
    public static final String SUBJECT_COST = "6401";

    /**
     * 参与周转的存货科目：原材料 / 库存商品 / 发出商品 / 委外加工物资。
     *
     * <p>刻意<b>不含</b>：1404（差异自己，见类注释第 1 条）、1471 存货跌价准备（减项，带上减值会让比率失真）、
     * 5001/5002/5101（在制与差异池，不是「可发出销售的存货」，混进来会拉低比率、少转成本）。
     * 与 {@code BalanceSheetService} 的存货展示清单口径不同，不共用同一常量（AGENTS 坑 71）。
     */
    private static final List<String> STOCK_CODES = List.of("1403", "1405", "1406", "1408");

    /** 分币级忽略阈值：比「分」更小的分摊额不出凭证（坑 42/60 家族，0 金额分录会被 30003 拒） */
    private static final BigDecimal EPS = new BigDecimal("0.005");
    private static final int RATE_SCALE = 6;
    private static final int AMOUNT_SCALE = 4;
    private static final int AMOUNT_DISPLAY_SCALE = 2;

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** 分摊单单号前缀 */
    private static final String DOC_PREFIX = "PD";

    private final FinVoucherMapper voucherMapper;
    private final FinPriceDiffAllocMapper allocMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;

    // ---------------------------------------------------------------- 预览（只读）

    /**
     * 预览：只算不写。用户点「执行分摊」前要能核对分母、比率与预计结转额。
     */
    public PriceDiffAllocPreview preview(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.plusMonths(1).atDay(1).minusDays(1);

        BigDecimal diffBalance = nz(voucherMapper.selectDebitBalanceUntil(SUBJECT_PRICE_DIFF, to));
        BigDecimal opening = nz(voucherMapper.selectNetUntil(STOCK_CODES, from.minusDays(1)));
        BigDecimal debit = nz(voucherMapper.selectDebitBetween(STOCK_CODES, from, to));
        BigDecimal credit = nz(voucherMapper.selectCreditBetween(STOCK_CODES, from, to));
        BigDecimal available = opening.add(debit);

        PriceDiffAllocPreview view = new PriceDiffAllocPreview();
        view.setPeriod(period);
        view.setFromDate(from);
        view.setToDate(to);
        view.setDiffBalance(diffBalance);
        view.setOpeningStock(opening);
        view.setStockDebit(debit);
        view.setStockCredit(credit);
        view.setAvailableStock(available);

        List<String> notes = new ArrayList<>();
        BigDecimal rate;
        if (available.signum() <= 0) {
            // 可供成本为 0 或负数：没有任何可分摊的对象（没有期初、本期也没入库）
            rate = BigDecimal.ZERO.setScale(RATE_SCALE, RoundingMode.HALF_UP);
            notes.add("本期可供成本为 " + money(available) + "，没有可分摊的存货消耗");
        } else {
            rate = credit.divide(available, RATE_SCALE, RoundingMode.HALF_UP);
            if (rate.compareTo(BigDecimal.ONE) > 0) {
                // 出库超可供（口径有漏，例如期初没导入）：全额转，别让比率算出超过余额的分摊额
                rate = BigDecimal.ONE.setScale(RATE_SCALE, RoundingMode.HALF_UP);
                notes.add("本期出库 " + money(credit) + " 超过可供 " + money(available) + "，按 100% 全额分摊");
            }
        }
        view.setAllocRate(rate);

        BigDecimal amount = diffBalance.multiply(rate).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        // 保底：比率即便 clamp 过，金额也不得越过余额方向
        if (amount.abs().compareTo(diffBalance.abs()) > 0) {
            amount = diffBalance;
        }
        view.setAllocAmount(amount);
        view.setRemainAmount(diffBalance.subtract(amount));

        FinPriceDiffAlloc existing = findApplied(period);
        if (existing != null) {
            view.setExistingAllocId(existing.getId());
            view.setExistingDocNo(existing.getDocNo());
            notes.add("本期已分摊（" + existing.getDocNo() + "），如需重算请先反做");
        }
        FinPeriod row = periodService.findByPeriod(period);
        boolean closed = row != null && "CLOSED".equals(row.getStatus());
        view.setClosed(closed);
        if (closed) {
            notes.add("期间已关账，不能分摊");
        }
        BigDecimal balanceAbs = diffBalance.abs();
        if (balanceAbs.compareTo(EPS) < 0) {
            notes.add("1404 本期无余额，无需分摊");
        }
        view.setNote(String.join("；", notes));
        return view;
    }

    // ---------------------------------------------------------------- 执行分摊

    @Transactional
    public PriceDiffAllocView allocate(PriceDiffAllocRequest req) {
        String period = req == null ? null : req.getPeriod();
        PriceDiffAllocPreview p = preview(period);

        if (p.isClosed()) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p.getPeriod() + " 已关账，不能分摊材料成本差异");
        }
        if (p.getExistingAllocId() != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 已有分摊单 " + p.getExistingDocNo() + "，如需重算请先反做");
        }
        if (p.getDiffBalance().abs().compareTo(EPS) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "期间 " + p.getPeriod() + " 的 1404 材料成本差异余额为 0，无需分摊");
        }
        if (p.getAllocRate().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "期间 " + p.getPeriod() + " 没有可分摊的存货消耗（可供成本 " + money(p.getAvailableStock())
                            + "、本期出库 " + money(p.getStockCredit()) + "），不分摊");
        }
        if (p.getAllocAmount().abs().compareTo(EPS) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "按已消耗比 " + p.getAllocRate().toPlainString() + " 计算的分摊额不足 0.005，本期不分摊");
        }

        FinPriceDiffAlloc alloc = new FinPriceDiffAlloc();
        alloc.setDocNo(nextDocNo());
        alloc.setPeriod(p.getPeriod());
        alloc.setFromDate(p.getFromDate());
        alloc.setToDate(p.getToDate());
        alloc.setDiffBalance(p.getDiffBalance());
        alloc.setOpeningStock(p.getOpeningStock());
        alloc.setStockDebit(p.getStockDebit());
        alloc.setStockCredit(p.getStockCredit());
        alloc.setAllocRate(p.getAllocRate());
        alloc.setAllocAmount(p.getAllocAmount());
        alloc.setStatus(FinPriceDiffAlloc.STATUS_APPLIED);
        alloc.setRemark(req.getRemark());
        try {
            allocMapper.insert(alloc);
        } catch (DuplicateKeyException e) {
            // 并发第二次点击：靠 DDL 的部分唯一索引挡住（先查后插在并发下会同时通过）
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p.getPeriod() + " 刚刚已被他人分摊，请刷新后查看");
        }

        FinVoucher voucher = postAllocVoucher(alloc, p.getAllocAmount());
        alloc.setVoucherId(voucher.getId());
        requireUpdated(allocMapper.updateById(alloc), "分摊单");

        log.info("M105 材料成本差异分摊 {}：期间 {} 余额 {} × 已消耗比 {} = 结转 {}（凭证 {}）",
                alloc.getDocNo(), alloc.getPeriod(), p.getDiffBalance().toPlainString(),
                p.getAllocRate().toPlainString(), p.getAllocAmount().toPlainString(), voucher.getDocNo());
        return toView(alloc, voucher.getDocNo(), null);
    }

    // ---------------------------------------------------------------- 反做

    @Transactional
    public PriceDiffAllocView reverse(Long id) {
        FinPriceDiffAlloc alloc = allocMapper.selectById(id);
        if (alloc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "分摊单不存在");
        }
        if (!FinPriceDiffAlloc.STATUS_APPLIED.equals(alloc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "分摊单 " + alloc.getDocNo() + " 已反做，不能重复反做");
        }

        // 反做凭证必须落回**原期间期末**，两个理由：
        // ① 分摊基数是「截至期末的 1404 余额」，红冲落在今天的话，这个余额在期末口径里还是被结转后的数，
        //    再分摊会按缩小的基数重算（100 转 40 → 反做落 12 月 → 期末仍 60 → 再结只得 24，永远补不回 40）；
        // ② 红冲落在期末，等于「这张分摊从未发生」，语义与会计上的「同期间冲销」一致。
        // 代价是原期间必须未关账——已锁账的期间不能用当期红冲改写它的期末状态，标准流程是
        // 「反关账 → 反做 → 重算 → 关账」（AGENTS §7 的既有顺序），所以这里显式拦一次并说明。
        periodService.requireOpen(alloc.getToDate());

        BigDecimal amount = nz(alloc.getAllocAmount());
        FinVoucher voucher = postReversalVoucher(alloc, amount, alloc.getToDate());
        alloc.setStatus(FinPriceDiffAlloc.STATUS_REVERSED);
        alloc.setReversedVoucherId(voucher.getId());
        alloc.setReversedDate(LocalDate.now());
        requireUpdated(allocMapper.updateById(alloc), "分摊单");

        log.info("M105 材料成本差异分摊反做 {}：冲回 {}（凭证 {}）",
                alloc.getDocNo(), amount.toPlainString(), voucher.getDocNo());
        return toView(alloc, voucherNo(alloc.getVoucherId()), voucher.getDocNo());
    }

    // ---------------------------------------------------------------- 查询

    /** 分摊单列表：传期间则只看该期，不传则最近 50 条 */
    public List<PriceDiffAllocView> list(String period) {
        LambdaQueryWrapper<FinPriceDiffAlloc> w = new LambdaQueryWrapper<FinPriceDiffAlloc>()
                .orderByDesc(FinPriceDiffAlloc::getPeriod)
                .orderByDesc(FinPriceDiffAlloc::getId);
        if (StringUtils.hasText(period)) {
            w.eq(FinPriceDiffAlloc::getPeriod, parsePeriod(period).format(PERIOD_FMT));
        } else {
            w.last("LIMIT 50");
        }
        List<FinPriceDiffAlloc> rows = allocMapper.selectList(w);
        if (rows.isEmpty()) {
            return Collections.emptyList();
        }
        Map<Long, String> voucherNos = voucherNos(rows);
        return rows.stream()
                .map(r -> toView(r, voucherNos.get(r.getVoucherId()),
                        r.getReversedVoucherId() == null ? null : voucherNos.get(r.getReversedVoucherId())))
                .collect(Collectors.toList());
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 结转凭证：超支（余额借方）→ 借 6401 / 贷 1404；节约（贷余）→ 借 1404 / 贷 6401。
     * <p>凭证日期固定取期末日：它表达「该期间的期末状态」，落在期末才能被该期报表读到。
     */
    private FinVoucher postAllocVoucher(FinPriceDiffAlloc alloc, BigDecimal amount) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.PRICE_DIFF_ALLOC.name());
        req.setBizId(alloc.getId());
        req.setBizNo(alloc.getDocNo());
        req.setVoucherDate(alloc.getToDate());
        req.setRemark("材料成本差异分摊 " + alloc.getPeriod() + "（已消耗比 "
                + nz(alloc.getAllocRate()).stripTrailingZeros().toPlainString() + "）");
        req.setLines(allocLines(amount, "材料成本差异分摊 " + alloc.getPeriod()));
        return financeService.post(req);
    }

    /** 反做凭证：金额取本单结转额的反向，bizType 必须换（幂等键是 bizType + bizId） */
    private FinVoucher postReversalVoucher(FinPriceDiffAlloc alloc, BigDecimal amount, LocalDate date) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(VoucherBizType.PRICE_DIFF_ALLOC_REVERSAL.name());
        req.setBizId(alloc.getId());
        req.setBizNo(alloc.getDocNo());
        req.setVoucherDate(date);
        req.setRemark("材料成本差异分摊反做 " + alloc.getPeriod());
        req.setLines(allocLines(amount.negate(), "材料成本差异分摊反做 " + alloc.getPeriod()));
        return financeService.post(req);
    }

    /**
     * 按带符号金额拼分录。<b>正数（超支）借 6401、贷 1404；负数（节约）反向。</b>
     * <p>金额一律先 {@code abs()} 再放进借/贷列——0 金额分录会被 {@code FinanceService.post} 以 30003 拒
     * （AGENTS 坑 35/60），调用方已保证 {@code |amount| >= 0.005}。
     */
    private List<VoucherPostRequest.Line> allocLines(BigDecimal amount, String summary) {
        BigDecimal abs = amount.abs();
        VoucherPostRequest.Line cost = new VoucherPostRequest.Line();
        cost.setSummary(summary);
        VoucherPostRequest.Line diff = new VoucherPostRequest.Line();
        diff.setSummary(summary);
        diff.setSubjectCode(SUBJECT_PRICE_DIFF);
        cost.setSubjectCode(SUBJECT_COST);
        if (amount.signum() > 0) {
            cost.setDebitAmount(abs);
            diff.setCreditAmount(abs);
        } else {
            cost.setCreditAmount(abs);
            diff.setDebitAmount(abs);
        }
        return List.of(cost, diff);
    }

    private FinPriceDiffAlloc findApplied(String period) {
        return allocMapper.selectOne(new LambdaQueryWrapper<FinPriceDiffAlloc>()
                .eq(FinPriceDiffAlloc::getPeriod, period)
                .eq(FinPriceDiffAlloc::getStatus, FinPriceDiffAlloc.STATUS_APPLIED)
                .last("LIMIT 1"));
    }

    private String nextDocNo() {
        String p = DOC_PREFIX + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String max = allocMapper.selectMaxDocNoIncludeDeleted(p);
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

    private Map<Long, String> voucherNos(List<FinPriceDiffAlloc> rows) {
        List<Long> ids = new ArrayList<>();
        for (FinPriceDiffAlloc r : rows) {
            if (r.getVoucherId() != null) {
                ids.add(r.getVoucherId());
            }
            if (r.getReversedVoucherId() != null) {
                ids.add(r.getReversedVoucherId());
            }
        }
        if (ids.isEmpty()) {
            return new HashMap<>();
        }
        Map<Long, String> map = new HashMap<>();
        for (FinVoucher v : voucherMapper.selectBatchIds(ids)) {
            map.put(v.getId(), v.getDocNo());
        }
        return map;
    }

    private String voucherNo(Long id) {
        if (id == null) {
            return null;
        }
        FinVoucher v = voucherMapper.selectById(id);
        return v == null ? null : v.getDocNo();
    }

    private PriceDiffAllocView toView(FinPriceDiffAlloc r, String voucherNo, String reversedVoucherNo) {
        PriceDiffAllocView v = new PriceDiffAllocView();
        v.setId(r.getId());
        v.setDocNo(r.getDocNo());
        v.setPeriod(r.getPeriod());
        v.setToDate(r.getToDate());
        v.setDiffBalance(r.getDiffBalance());
        v.setAllocRate(r.getAllocRate());
        v.setAllocAmount(r.getAllocAmount());
        v.setVoucherId(r.getVoucherId());
        v.setVoucherNo(voucherNo);
        v.setStatus(r.getStatus());
        v.setReversedVoucherNo(reversedVoucherNo);
        v.setReversedDate(r.getReversedDate());
        v.setRemark(r.getRemark());
        v.setCreatedTime(r.getCreatedTime());
        return v;
    }

    private YearMonth parsePeriod(String period) {
        if (!StringUtils.hasText(period)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间不能为空（格式 yyyy-MM）");
        }
        try {
            return YearMonth.parse(period.trim(), PERIOD_FMT);
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM");
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String money(BigDecimal v) {
        return nz(v).setScale(AMOUNT_DISPLAY_SCALE, RoundingMode.HALF_UP).toPlainString();
    }
}
