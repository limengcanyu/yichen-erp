package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.CostAdjustVoucherPort;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.CostVarianceBalanceBreakdownView;
import com.yichen.inventory.dto.CostVarianceBalanceItemView;
import com.yichen.inventory.dto.CostVarianceCloseLineView;
import com.yichen.inventory.dto.CostVarianceCloseRequest;
import com.yichen.inventory.dto.CostVarianceCloseView;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.entity.InvCostVarianceClose;
import com.yichen.inventory.entity.InvCostVarianceCloseLine;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvCostVarianceCloseLineMapper;
import com.yichen.inventory.mapper.InvCostVarianceCloseMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 生产成本差异期末结转（M87，设计见 {@code docs/production-variance-close-design.md}）。
 *
 * <p>要解决的问题：M86 之后完工凭证把工费贷记 5002，而 5002 的借方只有制造费用分配；5 开头科目又不参与
 * 期末结转损益（判据「编码 6 开头」），于是 5002 的残额会永久挂在资负表「存货」行里（M76 报表的
 * {@code VARIANCE_UNSETTLED} 就是在报这件事，但没有解法）。
 *
 * <p>做法：把 5002 截至期末的余额按「各批当前成本」比例摊回<strong>完工入库流水</strong>，逐条走既有的
 * 成本重估链路（{@link InvCostAdjustService#adjustByInbound}）——
 * 在库批次改 1405、已全部出库的批次由 {@code adjustFullyRealized} 自动进 6401，
 * 5002 逐条被对冲掉后自然归零。<b>不新写分摊公式</b>：在库/已销的划分本来就在重估链路里（M59 §8 第 7 条）。
 *
 * <p>为什么不能「一张凭证借 5002 / 贷 6401」：5002 在资负表里是存货行的减项，抹平它会让存货与利润
 * 同时凭空增加（设计 §3.1 的推导）。差异金额只来自 5002 账面余额，分摊方式只有一条重估链路。
 */
@Service
@RequiredArgsConstructor
public class CostVarianceCloseService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(CostVarianceCloseService.class);

    /** 5002 生产成本差异：差异的落账科目（M41 起 5001 只做在制归集） */
    public static final String SUBJECT_VARIANCE = "5002";
    public static final String STATUS_APPLIED = "APPLIED";
    public static final String STATUS_REVERSED = "REVERSED";

    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    /** 结转后 5002 残额容差：逐批四舍五入的累计尾差（见 close 里的注释） */
    private static final BigDecimal CLOSE_TOLERANCE = new BigDecimal("0.05");

    private static final BigDecimal EPS = new BigDecimal("0.01");
    /** 冲减时每批目标金额的保留下限（重估硬校验要求目标 > 0，D6） */
    private static final BigDecimal MIN_TARGET = new BigDecimal("0.0001");
    /** 水位法最大轮次：批次数量级下不会超过几轮，纯属死循环兜底 */
    private static final int MAX_ROUNDS = 20;

    private final InvCostVarianceCloseMapper closeMapper;
    private final InvCostVarianceCloseLineMapper lineMapper;
    private final InvTransactionMapper transactionMapper;
    private final BaseMaterialMapper materialMapper;
    private final InventoryService inventoryService;
    private final InvCostAdjustService costAdjustService;
    /** 记账出口：finance 实现；单独跑 inventory 时为空（此时无法取余额，结转直接拒绝） */
    private final ObjectProvider<CostAdjustVoucherPort> voucherPortProvider;

    // ---------------------------------------------------------------- 对外

    /** 试算：不落库，只回答「会发生什么」 */
    public CostVarianceCloseView preview(String period) {
        YearMonth ym = parsePeriod(period);
        String p = ym.format(PERIOD_FMT);
        LocalDate asOf = voucherDateOf(ym);
        InvCostVarianceClose existing = findApplied(p);
        List<Candidate> candidates = candidates(ym);

        CostVarianceCloseView view = new CostVarianceCloseView();
        view.setPeriod(p);
        view.setBalance(balanceOf(asOf));
        view.setBalanceBreakdown(balanceBreakdownOf(asOf, view.getBalance()));
        view.setForced(existing == null ? null : existing.getForced());
        view.setForceReason(existing == null ? null : existing.getForceReason());
        view.setCandidateCount(candidates.size());
        view.setCandidateCost(scale(sumBase(candidates)));
        view.setMaxClosable(scale(sumBase(candidates)));
        view.setVoucherDate(asOf);
        view.setPeriodClosed(portOrNull() != null && portOrNull().periodClosed(p));
        view.setAlreadyClosed(existing != null);
        view.setLines(estimate(view.getBalance(), candidates));
        applyTotals(view, view.getLines());
        if (existing != null) {
            view.setStatus(STATUS_APPLIED);
            view.setDocNo(existing.getDocNo());
            view.setAdjustDocNos(adjustDocNosOf(existing.getId()));
        }
        return view;
    }

    /** 结转：把 5002 余额摊回批次，逐条重估后 5002 必须归零 */
    @Transactional
    public CostVarianceCloseView close(String period) {
        return close(period, false, null);
    }

    /**
     * 结转（M127 带口径闸门）：账面余额含非差异时默认拒绝，{@code force=true} 才放行并留痕。
     *
     * <p>为什么要拦：结转拿的是**账面余额**，而它可能含「重估凭证多记 / 完工未拆行 / 口径订正」
     * 三块（真机 2026-12 共 −1,095.1853）。把这笔钱按比例摊回存货，等于把错账摊进成本，
     * 方向还可能相反（真机账面 −195.51 是贷方、结转会冲减存货；而理想口径应留借方 899.68）。
     *
     * <p>为什么不「按理想额结转」：理想额是「该留存多少」，不是「该摊多少」。拿它去摊会让 5002
     * 越来越贷、永远归不了零——归零只能摊账面余额。所以药方是先把账修对，不是改摊多少。
     */
    @Transactional
    public CostVarianceCloseView close(String period, boolean force, String forceReason) {
        YearMonth ym = parsePeriod(period);
        String p = ym.format(PERIOD_FMT);
        if (port().periodClosed(p)) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p + " 已关账，不能结转生产成本差异");
        }
        InvCostVarianceClose existing = findApplied(p);
        if (existing != null) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "本期已结转（" + existing.getDocNo() + "），请先反做再重结");
        }
        LocalDate asOf = voucherDateOf(ym);
        BigDecimal balance = balanceOf(asOf);
        if (balance.abs().compareTo(EPS) < 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "5002 截至 " + asOf + " 无余额可结转（当前 " + balance.stripTrailingZeros().toPlainString() + "）");
        }
        CostVarianceBalanceBreakdownView breakdown = balanceBreakdownOf(asOf, balance);
        if (!Boolean.TRUE.equals(breakdown.getClean()) && !force) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, gateMessage(breakdown));
        }
        List<Candidate> candidates = candidates(ym);
        if (candidates.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "截至 " + asOf + " 没有可参与分摊的完工入库批次，5002 余额 "
                            + balance.stripTrailingZeros().toPlainString() + " 无法结转");
        }
        // 分摊（D4 比例 + D6 水位法）；同时算出每批的新目标金额
        Map<Long, BigDecimal> shares = allocate(candidates, balance.abs(), balance.signum() < 0);
        // 水位法算的是「额度」（正数），真正落到目标上要跟余额同向：借方余额加、贷方余额减
        BigDecimal sign = balance.signum() < 0 ? BigDecimal.ONE.negate() : BigDecimal.ONE;
        BigDecimal total = scale(balance.abs());
        BigDecimal stockTotal = BigDecimal.ZERO;
        BigDecimal realizedTotal = BigDecimal.ZERO;
        BigDecimal candidateCost = sumBase(candidates);
        for (Candidate c : candidates) {
            BigDecimal share = shares.getOrDefault(c.transId(), BigDecimal.ZERO).multiply(sign);
            stockTotal = stockTotal.add(estimateStock(c, share));
            realizedTotal = realizedTotal.add(estimateRealized(c, share));
        }

        InvCostVarianceClose close = new InvCostVarianceClose();
        close.setDocNo(generateDocNo(p));
        close.setPeriod(p);
        close.setBalanceAmount(scale(balance));
        close.setTotalAmount(total);
        close.setStockAmount(scale(stockTotal));
        close.setRealizedAmount(scale(realizedTotal));
        close.setCandidateCount(candidates.size());
        close.setCandidateCost(scale(candidateCost));
        close.setVoucherDate(asOf);
        close.setStatus(STATUS_APPLIED);
        if (force && !Boolean.TRUE.equals(breakdown.getClean())) {
            close.setForced(true);
            close.setForceReason(trimTo(forceReason == null || forceReason.isBlank()
                    ? "未填写原因（余额含需先修账错 " + nz(breakdown.getBlockingAmount()).toPlainString() + "）"
                    : forceReason, 500));
        }
        close.setRemark("按完工入库当前成本分摊 5002 余额 " + balance.stripTrailingZeros().toPlainString()
                + "（在库 " + scale(stockTotal).toPlainString() + " / 已销 " + scale(realizedTotal).toPlainString() + "）");
        closeMapper.insert(close);

        int lineNo = 0;
        BigDecimal stockActual = BigDecimal.ZERO;
        BigDecimal realizedActual = BigDecimal.ZERO;
        BigDecimal sumCurrent = BigDecimal.ZERO;
        BigDecimal sumShare = BigDecimal.ZERO;
        BigDecimal sumDiff = BigDecimal.ZERO;
        for (Candidate c : candidates) {
            BigDecimal share = shares.getOrDefault(c.transId(), BigDecimal.ZERO).multiply(sign);
            if (share.signum() == 0) {
                continue;
            }
            BigDecimal newTarget = c.current().add(share).setScale(4, RoundingMode.HALF_UP);
            InvCostAdjust adjust = costAdjustService.adjustByInbound(c.transId(), newTarget,
                    null, null, null, asOf);
            InvCostVarianceCloseLine line = new InvCostVarianceCloseLine();
            line.setDocNo(close.getDocNo());
            line.setCloseId(close.getId());
            line.setLineNo(++lineNo);
            line.setTransId(c.transId());
            line.setWorkOrderNo(c.workOrderNo());
            line.setMaterialId(c.materialId());
            line.setMaterialName(c.materialName());
            line.setQuantity(c.quantity());
            line.setBaseValue(scale(c.current()));
            line.setShareAmount(scale(share));
            line.setOldTargetAmount(scale(c.current()));
            line.setNewTargetAmount(scale(newTarget));
            line.setRealizedQty(scale(nz(adjust.getRealizedQty())));
            line.setRealizedAmount(scale(nz(adjust.getRealizedDiffAmount())));
            line.setStockAmount(scale(share.subtract(nz(adjust.getRealizedDiffAmount()))));
            line.setAdjustDocNo(adjust.getDocNo());
            line.setStatus(STATUS_APPLIED);
            lineMapper.insert(line);
            stockActual = stockActual.add(line.getStockAmount());
            realizedActual = realizedActual.add(line.getRealizedAmount());
            sumCurrent = sumCurrent.add(nz(c.current()));
            sumShare = sumShare.add(nz(share));
            sumDiff = sumDiff.add(nz(adjust.getDiffAmount()));
        }
        close.setStockAmount(scale(stockActual));
        close.setRealizedAmount(scale(realizedActual));
        requireUpdated(closeMapper.updateById(close), "差异结转单");

        // D16：结转后 5002 必须归零。不归零说明批次集合或余额口径出了问题，必须暴露（记录保留便于排查）
        //
        // 容差取 0.05 而不是 EPS(0.0001)：每条明细都要「目标金额 → 单价 → 库存差额 → 凭证净额」转一圈，
        // 每批 4 位小数各舍一次，几十批（真机 64 批）累加会留下厘级尾差（实测 0.0029 / 0.0106）。
        // 这笔尾差不影响任何一张报表的两位数展示，卡在 0.0001 只会让「已经摊平的期间永远结不过去」。
        // 真正该拦的是「批次集合不全」造成的大额残留，0.05 的线照样拦得住。
        // D16 第一道：分摊额与「凭证实际净额」必须相等。不等只有一个已知原因——某批库存单价已经触底
        // （历史重估把它压到 0 / 极小），InventoryService.adjustCost 会把 diff 收敛成「吃掉剩余库存金额」，
        // 于是凭证净额 ≠ 本次该摊的金额，结转完 5002 反而多出一截。这种情况必须先重建库存成本，
        // 硬结只会把差额变成「账实不符」。真机 M87 首轮就撞到这个（前两轮旧版反做把批次成本压塌了）。
        BigDecimal netActual = scale(sumDiff.add(realizedActual));
        if (netActual.subtract(sumShare).abs().compareTo(CLOSE_TOLERANCE) >= 0) {
            log.warn("M87 结转分摊不一致：balance={} Σcurrent={} Σshare={} ΣadjustDiff={} realized={} "
                            + "netActual={}", balance, sumCurrent, sumShare, sumDiff, realizedActual, netActual);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "分摊额 " + sumShare.stripTrailingZeros().toPlainString() + " 与凭证实际净额 "
                            + netActual.stripTrailingZeros().toPlainString()
                            + " 不一致（差 " + netActual.subtract(sumShare).stripTrailingZeros().toPlainString()
                            + "）：有完工批次的库存单价已触底，库存差额被收敛。"
                            + "请先按估值重建这些批次的库存成本再结转（或反做历史重估后重结）");
        }
        BigDecimal after = balanceOf(asOf);
        if (after.abs().compareTo(CLOSE_TOLERANCE) >= 0) {
            log.warn("M87 结转后仍有余额：balance={} after={} Σshare={}", balance, after, sumShare);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "结转后 5002 仍有余额 " + after.stripTrailingZeros().toPlainString()
                            + "（应接近 0，容差 0.05），请检查本期完工入库批次是否完整");
        }
        return view(p);
    }

    /** 反做：逐条把批次目标设回原值（重估可逆），差异由反向凭证自动回到 5002 */
    @Transactional
    public CostVarianceCloseView rollback(String period) {
        YearMonth ym = parsePeriod(period);
        String p = ym.format(PERIOD_FMT);
        if (port().periodClosed(p)) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + p + " 已关账，不能反做差异结转");
        }
        InvCostVarianceClose close = findApplied(p);
        if (close == null) {
            InvCostVarianceClose last = findLatest(p);
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + p + " 没有已结转的差异（当前 " + (last == null ? "无记录" : last.getStatus()) + "）");
        }
        LocalDate asOf = close.getVoucherDate() == null ? voucherDateOf(ym) : close.getVoucherDate();
        for (InvCostVarianceCloseLine line : linesOf(close.getId())) {
            if (nz(line.getShareAmount()).signum() == 0) {
                line.setStatus(STATUS_REVERSED);
                requireUpdated(lineMapper.updateById(line), "差异结转明细");
                continue;
            }
            // 设回原目标而不是「减掉分摊额」：重估本身是「设成目标值」语义，精确可逆（M59-B D9）
            costAdjustService.adjustByInbound(line.getTransId(), nz(line.getOldTargetAmount()),
                    null, null, null, asOf);
            line.setStatus(STATUS_REVERSED);
            requireUpdated(lineMapper.updateById(line), "差异结转明细");
        }
        close.setStatus(STATUS_REVERSED);
        requireUpdated(closeMapper.updateById(close), "差异结转单");
        return view(p);
    }

    /**
     * 5002 余额分解（M127 设计 §4 D1，M128 按可修性分级）。
     *
     * <p>硬等式（真机逐分验证过，容差 {@code CLOSE_TOLERANCE}）：
     * <pre>
     * ideal     = ALLOC_DR − REVAL_FLOW − FEE_SEGMENT
     * book      = ideal + gap + coverageGap + unexplained
     *   gap          = REVAL_FLOW − REVAL_VOUCHER_NET_CR               凭证与流水不一致（账错）
     *   coverageGap  = FEE_SEGMENT − (RECEIPT_CREDITED + SPLIT_FIX_CR) 工费两种估算不可比（口径差）
     * </pre>
     *
     * <p><b>M128 把 M127 的 unsplit 与 fix 合并成 coverageGap</b>：M127 把「完工该拆未拆」与
     * 「订正已经贷了」同时列进污染并相加，等于把同一笔工费算两遍（真机 +821.7128 与 −1081.5604
     * 是同一枚硬币的两面）。合并后真机 −259.8476，正是「订正按全量估算 1081.5604、按分项只能
     * 核实 821.7128」的差额（{@code docs/variance-breakdown-regroup-design.md} §2.3）。
     *
     * <p><b>两类差的性质不同，混在一起会拦死能结的账</b>：
     * <ul>
     *   <li>{@code gap} 是凭证多记了没有业务对应的贷方，结转会把存货做小 → {@code FIXABLE}，必须拦；</li>
     *   <li>{@code coverageGap} 是工费在 5001/5002 之间怎么摆的问题，M86 §1.3 已证存货合计不变，
     *       且订正没有工单明细可切、修不了 → {@code ABSORBED}，摊掉它正是 M87 的本意，不拦。</li>
     * </ul>
     *
     * <p><b>残差单列、不许倒挤</b>：{@code unexplained = contaminated − Σitems}。它非 0 说明 5002 上还有
     * 本方法未认的 {@code biz_type} 在记账，这是诊断信号不是可抹平的量（AGENTS.md 坑 73 / 220）。
     */
    private CostVarianceBalanceBreakdownView balanceBreakdownOf(LocalDate asOf, BigDecimal balance) {
        BigDecimal allocDebit = subjectAmount("OVERHEAD_ALLOC", asOf, false);
        BigDecimal revalVoucherNetCr = subjectNetCr("COST_ADJUST", asOf);
        BigDecimal receiptCredited = subjectNetCr("PROD_RECEIPT", asOf);
        BigDecimal splitFixNetCr = subjectNetCr("PROD_SPLIT_FIX", asOf);

        LocalDateTime to = asOf.plusDays(1).atStartOfDay();
        BigDecimal revalFlow = nz(transactionMapper.selectReceiptRevaluationUntil(to));
        BigDecimal feeSegment = nz(transactionMapper.selectReceiptFeeSegmentUntil(to));

        BigDecimal ideal = scale(allocDebit.subtract(revalFlow).subtract(feeSegment));

        List<CostVarianceBalanceItemView> items = new ArrayList<>();
        BigDecimal gap = scale(revalFlow.subtract(revalVoucherNetCr));
        items.add(item(CostVarianceBalanceItemView.REVALUATION_VOUCHER_GAP, "重估凭证比流水多记",
                gap, CostVarianceBalanceItemView.SEVERITY_FIXABLE,
                "重估已按流水改成本，但凭证按旧口径多记了 5002 贷方；"
                        + "核对 CA 开头重估凭证的对方科目与金额（不应记 5002 的部分改记 5001）"));
        // 完工凭证自己拆的（PROD_RECEIPT）+ M86 订正补的（PROD_SPLIT_FIX）都是「已经贷进 5002 的工费」
        BigDecimal splitCredited = scale(receiptCredited.add(splitFixNetCr));
        BigDecimal coverageGap = scale(feeSegment.subtract(splitCredited));
        items.add(item(CostVarianceBalanceItemView.SPLIT_ESTIMATE_DIFF, "工费两种估算不可比",
                coverageGap, CostVarianceBalanceItemView.SEVERITY_ABSORBED,
                "已贷进 5002 的工费合计 " + splitCredited.toPlainString()
                        + "（完工凭证自己拆的 " + receiptCredited.toPlainString()
                        + " + 订正补的 " + splitFixNetCr.toPlainString()
                        + "），按分项能核实的是 " + feeSegment.toPlainString()
                        + "：差额属两种估算对象不同，修不了，结转时一并摊掉"));

        BigDecimal contaminated = scale(balance.subtract(ideal));
        BigDecimal itemSum = items.stream()
                .map(i -> nz(i.getAmount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal unexplained = scale(contaminated.subtract(itemSum));

        // 只有 FIXABLE 项与残差拦结转；ABSORBED 项是「该摊掉的差异」本身
        BigDecimal blocking = scale(items.stream()
                .filter(i -> CostVarianceBalanceItemView.SEVERITY_FIXABLE.equals(i.getSeverity()))
                .map(i -> nz(i.getAmount()).abs())
                .reduce(unexplained.abs(), BigDecimal::add));
        BigDecimal absorbed = scale(items.stream()
                .filter(i -> CostVarianceBalanceItemView.SEVERITY_ABSORBED.equals(i.getSeverity()))
                .map(i -> nz(i.getAmount()))
                .reduce(BigDecimal.ZERO, BigDecimal::add));

        CostVarianceBalanceBreakdownView view = new CostVarianceBalanceBreakdownView();
        view.setBalance(scale(balance));
        view.setIdealBalance(ideal);
        view.setContaminatedAmount(contaminated);
        view.setUnexplainedAmount(unexplained);
        view.setBlockingAmount(blocking);
        view.setAbsorbedAmount(absorbed);
        view.setClean(blocking.compareTo(CLOSE_TOLERANCE) < 0);
        view.setItems(items);
        return view;
    }

    private CostVarianceBalanceItemView item(String code, String label, BigDecimal amount,
                                             String severity, String hint) {
        CostVarianceBalanceItemView view = new CostVarianceBalanceItemView();
        view.setCode(code);
        view.setLabel(label);
        view.setAmount(amount);
        view.setSign(amount.signum() < 0 ? "MINUS" : "PLUS");
        view.setSeverity(severity);
        view.setHint(hint);
        return view;
    }

    /** 拦截时给出的说明：只点名「需要先修的账错」+ 说明口径差为什么会一并摊掉 */
    private String gateMessage(CostVarianceBalanceBreakdownView b) {
        StringBuilder sb = new StringBuilder();
        sb.append("5002 余额 ").append(b.getBalance().toPlainString())
                .append(" 里有 ").append(nz(b.getBlockingAmount()).toPlainString())
                .append(" 需要先修的账错，直接结转会把它固化进存货与销售成本，已拒绝。");
        for (CostVarianceBalanceItemView i : b.getItems()) {
            if (!CostVarianceBalanceItemView.SEVERITY_FIXABLE.equals(i.getSeverity())) {
                continue;
            }
            if (nz(i.getAmount()).abs().compareTo(CLOSE_TOLERANCE) >= 0) {
                sb.append("【").append(i.getLabel()).append(" ").append(i.getAmount().toPlainString())
                        .append("】").append(i.getHint()).append("；");
            }
        }
        if (nz(b.getUnexplainedAmount()).abs().compareTo(CLOSE_TOLERANCE) >= 0) {
            sb.append("另有 ").append(b.getUnexplainedAmount().toPlainString())
                    .append(" 无法归因（5002 上存在本口径未覆盖的凭证类型），请查期间内 5002 的全部分录；");
        }
        BigDecimal absorbed = nz(b.getAbsorbedAmount());
        if (absorbed.abs().compareTo(CLOSE_TOLERANCE) >= 0) {
            sb.append("另有 ").append(absorbed.toPlainString())
                    .append(" 属工费估算口径差（两种估算对象不同，没有工单明细可切），不需要处理，")
                    .append("修完账后结转会把它一并摊掉。");
        }
        sb.append("先修账再结转；确认要带着这些账错结转，请勾选强制并填写原因。");
        return sb.toString();
    }

    /** 某科目某业务类型的累计借方（{@code credit=false}）或净贷方（{@code credit=true}） */
    private BigDecimal subjectAmount(String bizType, LocalDate asOf, boolean credit) {
        CostAdjustVoucherPort.SubjectAmount amount = port().subjectAmountUntil(SUBJECT_VARIANCE, bizType, asOf);
        if (amount == null) {
            // 缺实现就拒绝结转，而不是当成 0：当 0 会让闸门误判「账是干净的」（AGENTS.md 坑 45 同族）
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "未接入凭证端口 subjectAmountUntil，无法核对 5002 余额口径，结转已中止");
        }
        return nz(credit ? amount.credit() : amount.debit());
    }

    /** 某业务类型在 5002 上的「贷 − 借」（贷方为正） */
    private BigDecimal subjectNetCr(String bizType, LocalDate asOf) {
        CostAdjustVoucherPort.SubjectAmount amount = port().subjectAmountUntil(SUBJECT_VARIANCE, bizType, asOf);
        if (amount == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "未接入凭证端口 subjectAmountUntil，无法核对 5002 余额口径，结转已中止");
        }
        return nz(amount.credit()).subtract(nz(amount.debit()));
    }

    private static String trimTo(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }


    public CostVarianceCloseView view(String period) {
        YearMonth ym = parsePeriod(period);
        String p = ym.format(PERIOD_FMT);
        InvCostVarianceClose close = findApplied(p);
        if (close == null) {
            CostVarianceCloseView preview = preview(p);
            InvCostVarianceClose last = findLatest(p);
            preview.setStatus(last == null ? null : STATUS_REVERSED);
            preview.setDocNo(last == null ? null : last.getDocNo());
            return preview;
        }
        CostVarianceCloseView view = new CostVarianceCloseView();
        view.setPeriod(p);
        view.setBalance(scale(close.getBalanceAmount()));
        view.setTotalAmount(scale(close.getTotalAmount()));
        view.setStockAmount(scale(close.getStockAmount()));
        view.setRealizedAmount(scale(close.getRealizedAmount()));
        view.setCandidateCount(close.getCandidateCount());
        view.setCandidateCost(scale(close.getCandidateCost()));
        view.setMaxClosable(scale(close.getCandidateCost()));
        view.setStatus(close.getStatus());
        view.setDocNo(close.getDocNo());
        view.setVoucherDate(close.getVoucherDate());
        view.setAlreadyClosed(true);
        view.setPeriodClosed(portOrNull() != null && portOrNull().periodClosed(p));
        // 落库时的余额是历史快照，当前的分解按「现在」重算：已结转的单子也要能看见当时摊了多少错账
        view.setBalanceBreakdown(balanceBreakdownOf(voucherDateOf(ym), balanceOf(voucherDateOf(ym))));
        view.setForced(close.getForced());
        view.setForceReason(close.getForceReason());
        List<InvCostVarianceCloseLine> lines = linesOf(close.getId());
        view.setLines(lines.stream().map(this::toLineView).toList());
        view.setAdjustDocNos(lines.stream().map(InvCostVarianceCloseLine::getAdjustDocNo)
                .filter(StringUtils::hasText).distinct().toList());
        return view;
    }

    /** 供关账检查项使用：某期间是否已有 APPLIED 的结转单 */
    public boolean hasAppliedClose(String period) {
        return findApplied(period) != null;
    }

    // ---------------------------------------------------------------- 试算（不落库）

    /** 按与正式结转完全相同的比例算一遍「每批摊多少、进存货/销售成本各多少」 */
    private List<CostVarianceCloseLineView> estimate(BigDecimal balance, List<Candidate> candidates) {
        List<CostVarianceCloseLineView> list = new ArrayList<>();
        if (balance == null || balance.abs().compareTo(EPS) < 0 || candidates.isEmpty()) {
            return list;
        }
        Map<Long, BigDecimal> shares;
        try {
            shares = allocate(candidates, balance.abs(), balance.signum() < 0);
        } catch (BusinessException e) {
            // 试算不该因为「摊不下」而报错：返回空明细，页面靠 maxClosable 与 balance 提示
            return list;
        }
        BigDecimal sign = balance.signum() < 0 ? BigDecimal.ONE.negate() : BigDecimal.ONE;
        int lineNo = 0;
        for (Candidate c : candidates) {
            BigDecimal share = shares.getOrDefault(c.transId(), BigDecimal.ZERO);
            if (share.signum() == 0) {
                continue;
            }
            BigDecimal signed = share.multiply(sign);
            CostVarianceCloseLineView row = new CostVarianceCloseLineView();
            row.setLineNo(++lineNo);
            row.setTransId(c.transId());
            row.setWorkOrderNo(c.workOrderNo());
            row.setMaterialId(c.materialId());
            row.setMaterialName(c.materialName());
            row.setQuantity(c.quantity());
            row.setBaseValue(scale(c.current()));
            row.setShareAmount(scale(signed));
            row.setOldTargetAmount(scale(c.current()));
            row.setNewTargetAmount(scale(c.current().add(signed)));
            row.setRealizedQty(scale(c.quantity().subtract(c.onHand())));
            row.setStockAmount(scale(estimateStock(c, signed)));
            row.setRealizedAmount(scale(estimateRealized(c, signed)));
            row.setStatus(null);
            list.add(row);
        }
        return list;
    }

    /** 该批的「在库成本」：按当前在手比例把当前成本拆开 */
    private static BigDecimal estimateStock(Candidate c, BigDecimal share) {
        BigDecimal inStock = inStockRatio(c).multiply(share).setScale(4, RoundingMode.HALF_UP);
        return inStock;
    }

    /** 该批的「已销成本」：分摊额减去在库部分 */
    private static BigDecimal estimateRealized(Candidate c, BigDecimal share) {
        return share.subtract(estimateStock(c, share));
    }

    private static BigDecimal inStockRatio(Candidate c) {
        if (c.quantity().signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal ratio = c.onHand().divide(c.quantity(), 6, RoundingMode.HALF_UP);
        return ratio.max(BigDecimal.ZERO).min(BigDecimal.ONE);
    }

    private static void applyTotals(CostVarianceCloseView view, List<CostVarianceCloseLineView> lines) {
        BigDecimal stock = BigDecimal.ZERO;
        BigDecimal realized = BigDecimal.ZERO;
        for (CostVarianceCloseLineView row : lines) {
            stock = stock.add(nz(row.getStockAmount()));
            realized = realized.add(nz(row.getRealizedAmount()));
        }
        view.setStockAmount(scale(stock));
        view.setRealizedAmount(scale(realized));
        view.setTotalAmount(lines.isEmpty() ? BigDecimal.ZERO.setScale(4)
                : scale(stock.add(realized)));
    }

    // ---------------------------------------------------------------- 分摊（D4 + D6）

    /**
     * 把 {@code amount}（正数）按各批当前成本比例分摊，返回 transId → 分摊额（正数）。
     *
     * <p>冲减（5002 为贷方余额）时每批有上限 {@code 当前成本 − 0.0001}：超过会让目标金额为 0 或负数，
     * 重估会直接拒绝。用**水位法**：一轮按比例分，触顶批次固定、剩余额度在其余批次间再按比例分，
     * 重复到摊完；全部触顶仍有剩余 → 报「余额超过可分摊上限」（D6）。
     */
    private Map<Long, BigDecimal> allocate(List<Candidate> candidates, BigDecimal amount, boolean decreasing) {
        Map<Long, BigDecimal> out = new LinkedHashMap<>();
        if (amount == null || amount.signum() <= 0) {
            return out;
        }
        BigDecimal remain = amount.setScale(4, RoundingMode.HALF_UP);
        List<Candidate> pool = new ArrayList<>(candidates);
        for (int round = 0; round < MAX_ROUNDS && remain.signum() > 0 && !pool.isEmpty(); round++) {
            BigDecimal poolBase = sumBase(pool);
            List<Candidate> next = new ArrayList<>();
            BigDecimal assigned = BigDecimal.ZERO;
            boolean capped = false;
            for (int i = 0; i < pool.size(); i++) {
                Candidate c = pool.get(i);
                BigDecimal raw = (i == pool.size() - 1)
                        ? remain.subtract(assigned)
                        : (poolBase.signum() == 0 ? BigDecimal.ZERO
                        : remain.multiply(c.current()).divide(poolBase, 4, RoundingMode.HALF_UP));
                if (raw.signum() <= 0) {
                    continue;
                }
                BigDecimal cap = decreasing ? c.maxDecrease() : null;
                BigDecimal give = raw;
                if (cap != null && raw.compareTo(cap) >= 0) {
                    give = cap;
                    capped = true;
                }
                if (give.signum() <= 0) {
                    continue;
                }
                out.merge(c.transId(), give, BigDecimal::add);
                assigned = assigned.add(give);
                if (cap == null || give.compareTo(cap) < 0) {
                    next.add(c);
                }
            }
            if (!capped) {
                // 本轮无人触顶：最后一条已吸收尾差，分摊完成
                remain = BigDecimal.ZERO;
                break;
            }
            remain = remain.subtract(assigned);
            pool = next;
        }
        if (remain.compareTo(EPS) >= 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "5002 余额超过可分摊上限：尚有 " + remain.stripTrailingZeros().toPlainString()
                            + " 摊不下去（每批目标金额不能减到 0.0001 以下），请先核对本期完工入库批次");
        }
        return out;
    }

    private static BigDecimal sumBase(List<Candidate> list) {
        BigDecimal sum = BigDecimal.ZERO;
        for (Candidate c : list) {
            sum = sum.add(c.current());
        }
        return sum;
    }

    // ---------------------------------------------------------------- 候选批次

    /**
     * 截至期末的全部完工入库流水（D3）：
     * {@code MES_IN + MES_WORK_ORDER + source_biz_no IS NULL}（退料不入）+ 数量 > 0。
     * 不限于本期——5002 的余额是累计的，批次集合也必须累计。
     */
    private List<Candidate> candidates(YearMonth ym) {
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.plusMonths(1).atDay(1);
        List<InvTransaction> inbounds = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getTransType, "MES_IN")
                .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                .isNull(InvTransaction::getSourceBizNo)
                .gt(InvTransaction::getQuantity, BigDecimal.ZERO)
                .apply("COALESCE(trans_time, created_time) < {0}", to.atStartOfDay())
                .orderByAsc(InvTransaction::getId));
        if (inbounds.isEmpty()) {
            return List.of();
        }
        Map<Long, BigDecimal> adjustments = effectiveAdjustments(inbounds);
        Map<Long, String> names = materialNames(inbounds);
        List<Candidate> list = new ArrayList<>(inbounds.size());
        for (InvTransaction t : inbounds) {
            BigDecimal current = nz(t.getCostAmount())
                    .add(adjustments.getOrDefault(t.getId(), BigDecimal.ZERO));
            if (current.signum() <= 0) {
                // 成本为 0 的批次没有分摊基数，也减不到负数：直接排除
                continue;
            }
            InvStock stock = inventoryService.getStock(t.getMaterialId(), t.getWarehouseId(), t.getBatchNo());
            BigDecimal onHand = stock == null ? BigDecimal.ZERO
                    : nz(stock.getQuantity()).add(nz(stock.getQcQty())).add(nz(stock.getBlockedQty()));
            BigDecimal cap = current.subtract(MIN_TARGET);
            list.add(new Candidate(t.getId(), t.getBizNo(), t.getMaterialId(),
                    names.get(t.getMaterialId()), nz(t.getQuantity()), current,
                    onHand.max(BigDecimal.ZERO).min(nz(t.getQuantity())),
                    cap.signum() > 0 ? cap : BigDecimal.ZERO));
        }
        return list;
    }

    /**
     * 每条入库流水已生效的重估差额累计（key = 入库流水 id），走重估流水的 biz_id（M59-A 偏差 2）。
     *
     * <p>M89：{@code COST_ADJ}（在库差额）与 {@code COST_REALIZED}（已实现差额）都要认，
     * 两者相加才是这条入库流水金额的完整变动。本方法在仓库里有三份副本
     * （另两处：{@code InvCostAdjustService} / {@code OverheadService}），必须同改。
     */
    private Map<Long, BigDecimal> effectiveAdjustments(List<InvTransaction> inbounds) {
        Map<Long, BigDecimal> map = new HashMap<>();
        List<Long> ids = inbounds.stream().map(InvTransaction::getId).toList();
        List<InvTransaction> adjs = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .in(InvTransaction::getTransType, "COST_ADJ", "COST_REALIZED")
                .in(InvTransaction::getBizId, ids));
        for (InvTransaction adj : adjs) {
            if (adj.getBizId() != null) {
                map.merge(adj.getBizId(), nz(adj.getCostAmount()), BigDecimal::add);
            }
        }
        return map;
    }

    private Map<Long, String> materialNames(List<InvTransaction> inbounds) {
        Map<Long, String> map = new LinkedHashMap<>();
        List<Long> ids = inbounds.stream().map(InvTransaction::getMaterialId).distinct().toList();
        if (ids.isEmpty()) {
            return map;
        }
        for (BaseMaterial m : materialMapper.selectBatchIds(ids)) {
            map.put(m.getId(), m.getName());
        }
        return map;
    }

    // ---------------------------------------------------------------- 余额 / 单据

    private BigDecimal balanceOf(LocalDate asOf) {
        BigDecimal balance = port().debitBalanceUntil(SUBJECT_VARIANCE, asOf);
        if (balance == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "无法取得 " + SUBJECT_VARIANCE + " 余额（财务模块未提供实现），不能结转");
        }
        return scale(balance);
    }

    /** 该期间生效中的结转单（APPLIED）；反做后不再返回 */
    private InvCostVarianceClose findApplied(String period) {
        List<InvCostVarianceClose> list = closeMapper.selectList(new LambdaQueryWrapper<InvCostVarianceClose>()
                .eq(InvCostVarianceClose::getPeriod, period)
                .eq(InvCostVarianceClose::getStatus, STATUS_APPLIED)
                .orderByDesc(InvCostVarianceClose::getCreatedTime)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    /** 该期间最新一张结转单（任意状态），用于页面显示「已反做」 */
    private InvCostVarianceClose findLatest(String period) {
        List<InvCostVarianceClose> list = closeMapper.selectList(new LambdaQueryWrapper<InvCostVarianceClose>()
                .eq(InvCostVarianceClose::getPeriod, period)
                .orderByDesc(InvCostVarianceClose::getCreatedTime)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    private List<InvCostVarianceCloseLine> linesOf(Long closeId) {
        return lineMapper.selectList(new LambdaQueryWrapper<InvCostVarianceCloseLine>()
                .eq(InvCostVarianceCloseLine::getCloseId, closeId)
                .orderByAsc(InvCostVarianceCloseLine::getLineNo));
    }

    private List<String> adjustDocNosOf(Long closeId) {
        return linesOf(closeId).stream().map(InvCostVarianceCloseLine::getAdjustDocNo)
                .filter(StringUtils::hasText).distinct().toList();
    }

    private CostVarianceCloseLineView toLineView(InvCostVarianceCloseLine line) {
        CostVarianceCloseLineView row = new CostVarianceCloseLineView();
        row.setLineNo(line.getLineNo());
        row.setTransId(line.getTransId());
        row.setWorkOrderNo(line.getWorkOrderNo());
        row.setMaterialId(line.getMaterialId());
        row.setMaterialName(line.getMaterialName());
        row.setQuantity(scale(line.getQuantity()));
        row.setBaseValue(scale(line.getBaseValue()));
        row.setShareAmount(scale(line.getShareAmount()));
        row.setOldTargetAmount(scale(line.getOldTargetAmount()));
        row.setNewTargetAmount(scale(line.getNewTargetAmount()));
        row.setRealizedQty(scale(line.getRealizedQty()));
        row.setStockAmount(scale(line.getStockAmount()));
        row.setRealizedAmount(scale(line.getRealizedAmount()));
        row.setAdjustDocNo(line.getAdjustDocNo());
        row.setStatus(line.getStatus());
        return row;
    }

    /**
     * 凭证日期：期间最后一天，且不超过今天（D10）。
     * <p>期末日是未来时凭证落未来，会让「截至今天」的资负表看不见它；但也不能因此拒绝结转
     * ——本月未结束也要能跑（M86 坑 159 的正面应用）。
     */
    private static LocalDate voucherDateOf(YearMonth ym) {
        LocalDate end = ym.atEndOfMonth();
        LocalDate today = LocalDate.now();
        return end.isAfter(today) ? today : end;
    }

    private CostAdjustVoucherPort port() {
        CostAdjustVoucherPort port = voucherPortProvider.getIfAvailable();
        if (port == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "财务模块未启用，无法结转生产成本差异");
        }
        return port;
    }

    private CostAdjustVoucherPort portOrNull() {
        return voucherPortProvider.getIfAvailable();
    }

    private static void requireUpdated(int rows, String what) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, what + "已被他人修改，请刷新重试");
        }
    }

    /** 结转单号 CG + yyyyMM + '-' + 3 位（含已删行取号，坑 17） */
    private String generateDocNo(String period) {
        String prefix = "CG" + period.replace("-", "") + "-";
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        String max = closeMapper.selectMaxDocNoIncludeDeleted(tenantId, prefix + "%");
        if (max != null && max.length() > prefix.length()) {
            try {
                return prefix + String.format("%03d", Integer.parseInt(max.substring(prefix.length())) + 1);
            } catch (NumberFormatException ignored) {
                // 单号被人改过：退回 001，唯一索引会兜住
            }
        }
        return prefix + "001";
    }

    private static YearMonth parsePeriod(String period) {
        if (!StringUtils.hasText(period)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间不能为空（格式 yyyy-MM）");
        }
        try {
            return YearMonth.parse(period.trim(), PERIOD_FMT);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式错误，应为 yyyy-MM：" + period);
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return nz(v).setScale(4, RoundingMode.HALF_UP);
    }

    /**
     * 参与分摊的批次快照。
     *
     * @param current  该批当前成本 = 入库金额 + 已生效重估差额（分摊基数，也是反做要设回的原目标）
     * @param onHand   该批当前在手数量（已按入库数量封顶）
     * @param maxDecrease 冲减（余额为负）时该批最多能减多少 = 当前成本 − 0.0001；补记时不用它
     */
    private record Candidate(Long transId, String workOrderNo, Long materialId, String materialName,
                             BigDecimal quantity, BigDecimal current, BigDecimal onHand,
                             BigDecimal maxDecrease) {
    }
}
