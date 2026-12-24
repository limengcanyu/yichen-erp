package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.ImpairmentDocView;
import com.yichen.finance.dto.ImpairmentItemUpdateRequest;
import com.yichen.finance.dto.ImpairmentItemView;
import com.yichen.finance.dto.ImpairmentOverviewView;
import com.yichen.finance.dto.ImpairmentSkippedView;
import com.yichen.finance.dto.SubjectBalanceRow;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinInventoryImpairment;
import com.yichen.finance.entity.FinInventoryImpairmentItem;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinInventoryImpairmentItemMapper;
import com.yichen.finance.mapper.FinInventoryImpairmentMapper;
import com.yichen.finance.mapper.ImpairmentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 存货跌价准备（M73）：按期间生成计提单 → 记账（借 6702 / 贷 1471）→ 下期倒挤转回。
 *
 * <p>设计见 {@code docs/inventory-impairment-design.md}。这一版最容易被改坏的五处：
 * <ol>
 *   <li><b>取不到估计售价必须跳过，不能当 NRV=0</b>（D5）：后者会把该物料全额打进减值损失，
 *       而每一行看起来都算对了。真机 16 个物料只有 1 个维护了标准售价，所以取价必须四级回退，
 *       且四级都取不到时进 {@code skipped} 并让财务看见。</li>
 *   <li><b>delta 为 0 不出凭证</b>（D6）：{@code FinanceService.post} 会以「每条分录必须有且仅有一个正数金额」拒掉 0 金额。</li>
 *   <li><b>记账前要复核 1471 余额</b>（D6）：生成时快照的 {@code previousProvision} 与此刻实取不一致，
 *       说明期间内有人手工调过账，硬记下去会让 1471 与计提单永久对不上。此时要求重新生成，<b>不自动改 delta</b>。</li>
 *   <li><b>只允许对已结束的期间计提</b>（D10）：{@code FinanceService.post} 不校验「凭证日期不得晚于今天」，
 *       本月未结束时对本月计提，会给出一个还没确定的期末账面价值。</li>
 *   <li><b>一张期间一张有效单</b>（D7）：靠部分唯一索引，不靠「先查后插」——并发下两个请求会同时通过检查（坑 25/52）。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InventoryImpairmentService {

    /** 存货跌价准备（备抵科目，贷方余额） */
    private static final String SUBJECT_PROVISION = "1471";
    /** 资产减值损失 */
    private static final String SUBJECT_IMPAIRMENT_LOSS = "6702";

    private static final String DOC_PREFIX = "IP";
    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final FinInventoryImpairmentMapper impairmentMapper;
    private final FinInventoryImpairmentItemMapper itemMapper;
    private final ImpairmentMapper stockMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;

    // ---------------------------------------------------------------- 生成 / 预演

    /**
     * 生成（或重算）某期间的计提单。已有 {@code DRAFT} 单则<b>全量覆盖</b>明细。
     *
     * <p>重算会把手填的估计售价/费用重置回自动取价结果（D17）——「重新取一次结存」时无法判断
     * 手工参数是否还有效，静默沿用比重新填更危险。前端必须在「重新生成」上加确认。
     */
    @Transactional
    public ImpairmentDocView generate(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate asOf = ym.atEndOfMonth();
        if (asOf.isAfter(LocalDate.now())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "期间 " + period + " 尚未结束，不能计提跌价准备（期末账面价值尚未确定）");
        }
        // 入口守卫：已关账直接拒，别等落完单 + 明细再在记账时才发现（D10）
        periodService.requireOpen(asOf);

        FinInventoryImpairment doc = impairmentMapper.selectOne(new LambdaQueryWrapper<FinInventoryImpairment>()
                .eq(FinInventoryImpairment::getPeriod, period)
                .ne(FinInventoryImpairment::getStatus, FinInventoryImpairment.STATUS_CLOSED)
                .last("LIMIT 1"));
        if (doc != null && FinInventoryImpairment.STATUS_POSTED.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "期间 " + period + " 的计提单已记账（" + doc.getDocNo() + "），如需调整请在下期处理");
        }

        CalcResult calc = calculate(asOf);
        BigDecimal previous = currentProvision(asOf);
        // 期末一行都没有时不能一刀切抛错：**全部卖光但仍挂着跌价准备**必须允许生成一张全额转回单（D8），
        // 否则 1471 永远挂账、清不干净。只有「本来就没有存货且从未计提」才拒绝落空单。
        if (calc.items.isEmpty() && previous.signum() == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    calc.skipped.isEmpty()
                            ? "期间 " + period + " 期末没有存货结余，无需计提"
                            : "没有可计提的物料：全部 " + calc.skipped.size()
                              + " 个物料都取不到估计售价（主数据售价为空且无销售记录）");
        }

        boolean create = doc == null;
        if (create) {
            doc = new FinInventoryImpairment();
            doc.setPeriod(period);
            doc.setAsOfDate(asOf);
            doc.setStatus(FinInventoryImpairment.STATUS_DRAFT);
            doc.setDocNo(nextDocNo());
        } else {
            // 覆盖：旧行逻辑删除，重新插（坑 17：单号不重算，沿用原单号）
            itemMapper.delete(new LambdaQueryWrapper<FinInventoryImpairmentItem>()
                    .eq(FinInventoryImpairmentItem::getImpairmentId, doc.getId()));
        }

        doc.setTotalCostAmount(calc.totalCost);
        doc.setTotalNrvAmount(calc.totalNrv);
        doc.setRequiredProvision(calc.required);
        doc.setPreviousProvision(previous);
        doc.setDeltaAmount(scale(calc.required.subtract(previous)));
        doc.setItemCount(calc.items.size());
        doc.setSkippedCount(calc.skipped.size());
        doc.setVoucherId(null);
        doc.setVoucherNo(null);
        doc.setPostedBy(null);
        doc.setPostedTime(null);
        if (create) {
            impairmentMapper.insert(doc);
        } else {
            impairmentMapper.updateById(doc);
        }

        for (CalcLine line : calc.items) {
            FinInventoryImpairmentItem item = new FinInventoryImpairmentItem();
            item.setImpairmentId(doc.getId());
            item.setMaterialId(line.materialId);
            item.setMaterialCode(line.materialCode);
            item.setMaterialName(line.materialName);
            item.setUnit(line.unit);
            item.setCategory(line.category);
            item.setQty(line.qty);
            item.setUnrestrictedQty(line.unrestrictedQty);
            item.setCostAmount(line.costAmount);
            item.setCostPrice(line.costPrice);
            item.setEstimatedPrice(line.estimatedPrice);
            item.setPriceSource(line.priceSource);
            item.setSellingExpense(line.sellingExpense);
            item.setTaxAmount(line.taxAmount);
            item.setFurtherCost(line.furtherCost);
            item.setNrvPrice(line.nrvPrice);
            item.setNrvAmount(line.nrvAmount);
            item.setImpairmentAmount(line.impairment);
            itemMapper.insert(item);
        }

        log.info("存货跌价计提单 {} 生成：期间 {}，{} 行，应计提 {}，已有 {}，差额 {}，跳过 {}",
                doc.getDocNo(), period, calc.items.size(), calc.required, previous,
                scale(calc.required.subtract(previous)), calc.skipped.size());
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 详情 / 列表 / 总览

    public ImpairmentDocView detail(Long id) {
        FinInventoryImpairment doc = requireDoc(id);
        ImpairmentDocView view = new ImpairmentDocView();
        view.setId(doc.getId());
        view.setDocNo(doc.getDocNo());
        view.setStatus(doc.getStatus());
        view.setPeriod(doc.getPeriod());
        view.setAsOfDate(doc.getAsOfDate());
        view.setTotalCostAmount(doc.getTotalCostAmount());
        view.setTotalNrvAmount(doc.getTotalNrvAmount());
        view.setRequiredProvision(doc.getRequiredProvision());
        view.setPreviousProvision(doc.getPreviousProvision());
        view.setDeltaAmount(doc.getDeltaAmount());
        view.setItemCount(doc.getItemCount());
        view.setSkippedCount(doc.getSkippedCount());
        view.setVoucherId(doc.getVoucherId());
        view.setVoucherNo(doc.getVoucherNo());
        view.setPostedBy(doc.getPostedBy());
        view.setPostedTime(doc.getPostedTime());
        view.setRemark(doc.getRemark());
        view.setCreatedTime(doc.getCreatedTime());

        List<FinInventoryImpairmentItem> items = itemMapper.selectList(
                new LambdaQueryWrapper<FinInventoryImpairmentItem>()
                        .eq(FinInventoryImpairmentItem::getImpairmentId, doc.getId())
                        .orderByDesc(FinInventoryImpairmentItem::getImpairmentAmount)
                        .orderByAsc(FinInventoryImpairmentItem::getMaterialCode));
        view.setItems(items.stream().map(this::toItemView).toList());
        return view;
    }

    public IPage<FinInventoryImpairment> list(String period, String status, int pageNum, int pageSize) {
        return impairmentMapper.selectPage(new Page<>(pageNum, pageSize),
                new LambdaQueryWrapper<FinInventoryImpairment>()
                        .eq(StringUtils.hasText(period), FinInventoryImpairment::getPeriod, period)
                        .eq(StringUtils.hasText(status), FinInventoryImpairment::getStatus, status)
                        .orderByDesc(FinInventoryImpairment::getPeriod)
                        .orderByDesc(FinInventoryImpairment::getId));
    }

    /**
     * 期间总览。**没有单据时也返回一份预演数字**（{@code status=null, docId=null}），
     * 让用户先看见「如果生成会提多少」再决定要不要落单。
     *
     * <p>{@code skipped} 清单：{@code DRAFT} / 无单时实时算（期间内主数据可能已改，实时更准）；
     * {@code POSTED} / {@code CLOSED} 只回头里记的计数，不返回清单——避免「头里的数」与「实时的清单」两处不一致（Q9）。
     */
    public ImpairmentOverviewView overview(String period) {
        YearMonth ym = parsePeriod(period);
        LocalDate asOf = ym.atEndOfMonth();
        FinInventoryImpairment doc = impairmentMapper.selectOne(new LambdaQueryWrapper<FinInventoryImpairment>()
                .eq(FinInventoryImpairment::getPeriod, period)
                .ne(FinInventoryImpairment::getStatus, FinInventoryImpairment.STATUS_CLOSED)
                .last("LIMIT 1"));

        ImpairmentOverviewView view = new ImpairmentOverviewView();
        view.setPeriod(period);
        view.setAsOfDate(asOf);
        if (doc != null) {
            view.setStatus(doc.getStatus());
            view.setDocId(doc.getId());
            view.setDocNo(doc.getDocNo());
            view.setVoucherNo(doc.getVoucherNo());
            view.setTotalCostAmount(doc.getTotalCostAmount());
            view.setTotalNrvAmount(doc.getTotalNrvAmount());
            view.setRequiredProvision(doc.getRequiredProvision());
            view.setPreviousProvision(doc.getPreviousProvision());
            view.setDeltaAmount(doc.getDeltaAmount());
            view.setItemCount(doc.getItemCount());
            view.setSkippedCount(doc.getSkippedCount());
        }

        boolean live = doc == null || FinInventoryImpairment.STATUS_DRAFT.equals(doc.getStatus());
        if (live) {
            CalcResult calc = calculate(asOf);
            view.setTotalCostAmount(calc.totalCost);
            view.setTotalNrvAmount(calc.totalNrv);
            view.setRequiredProvision(calc.required);
            view.setPreviousProvision(currentProvision(asOf));
            view.setDeltaAmount(scale(calc.required.subtract(view.getPreviousProvision())));
            view.setItemCount(calc.items.size());
            view.setSkippedCount(calc.skipped.size());
            view.setSkipped(calc.skipped);
        } else {
            view.setSkipped(List.of());
        }

        view.setCostZeroWarning(view.getTotalCostAmount() != null
                && view.getTotalCostAmount().signum() == 0
                && view.getRequiredProvision() != null);
        return view;
    }

    // ---------------------------------------------------------------- 改行参数

    /**
     * 改一行的可变现净值参数（仅 {@code DRAFT}）。改完立刻重算该行与单据汇总。
     * <p>改「估计售价」会把来源标记成 {@code MANUAL}（D5 第 1 级），且<b>不再回退</b>到自动取价——
     * 财务填了就是他的判断，系统不去推翻。
     */
    @Transactional
    public ImpairmentDocView updateItem(Long id, Long itemId, ImpairmentItemUpdateRequest req) {
        FinInventoryImpairment doc = requireDoc(id);
        if (!FinInventoryImpairment.STATUS_DRAFT.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿状态的计提单可以修改（当前 " + doc.getStatus() + "）");
        }
        FinInventoryImpairmentItem item = itemMapper.selectById(itemId);
        if (item == null || !doc.getId().equals(item.getImpairmentId())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "计提明细不存在：" + itemId);
        }
        if (req.getEstimatedPrice() != null) {
            item.setEstimatedPrice(scale(req.getEstimatedPrice()));
            item.setPriceSource(FinInventoryImpairmentItem.SOURCE_MANUAL);
        }
        if (req.getSellingExpense() != null) {
            item.setSellingExpense(scale(req.getSellingExpense()));
        }
        if (req.getTaxAmount() != null) {
            item.setTaxAmount(scale(req.getTaxAmount()));
        }
        if (req.getFurtherCost() != null) {
            item.setFurtherCost(scale(req.getFurtherCost()));
        }
        if (req.getRemark() != null) {
            item.setRemark(req.getRemark());
        }
        recomputeLine(item);
        itemMapper.updateById(item);
        refreshSummary(doc);
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 记账 / 作废

    /**
     * 记账：按 {@code delta} 出<b>一张</b>凭证。delta = 0 不出凭证但单据照样置 {@code POSTED}
     * （「本期无需计提」本身是一个结论，要留痕）。
     *
     * <p>记账前复核 1471 余额与生成时快照一致；不一致抛 10001 要求重新生成——<b>不自动改 delta</b>，
     * 因为那等于「用户看到的数字」和「实际记的账」不是同一个数。
     */
    @Transactional
    public ImpairmentDocView post(Long id) {
        FinInventoryImpairment doc = requireDoc(id);
        if (FinInventoryImpairment.STATUS_POSTED.equals(doc.getStatus())) {
            // 幂等：已记账直接返回（防止重复点按钮）
            return detail(doc.getId());
        }
        if (!FinInventoryImpairment.STATUS_DRAFT.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿状态的计提单可以记账（当前 " + doc.getStatus() + "）");
        }

        BigDecimal actualPrevious = currentProvision(doc.getAsOfDate());
        BigDecimal snapshot = scale(doc.getPreviousProvision());
        if (actualPrevious.compareTo(snapshot) != 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "期间内 1471 余额已变动（生成时 " + snapshot.toPlainString()
                    + "，当前 " + actualPrevious.toPlainString() + "），请重新生成后再记账");
        }

        BigDecimal delta = scale(doc.getRequiredProvision().subtract(actualPrevious));
        VoucherPostRequest post = null;
        if (delta.signum() > 0) {
            List<VoucherPostRequest.Line> lines = new ArrayList<>();
            lines.add(line("计提存货跌价准备 " + doc.getPeriod(), SUBJECT_IMPAIRMENT_LOSS, delta, null));
            lines.add(line("计提存货跌价准备 " + doc.getPeriod(), SUBJECT_PROVISION, null, delta));
            post = buildPost(doc, lines, "计提存货跌价准备：" + doc.getPeriod());
        } else if (delta.signum() < 0) {
            BigDecimal amount = delta.negate();
            List<VoucherPostRequest.Line> lines = new ArrayList<>();
            lines.add(line("转回存货跌价准备 " + doc.getPeriod(), SUBJECT_PROVISION, amount, null));
            lines.add(line("转回存货跌价准备 " + doc.getPeriod(), SUBJECT_IMPAIRMENT_LOSS, null, amount));
            post = buildPost(doc, lines, "转回存货跌价准备：" + doc.getPeriod());
        }

        if (post == null) {
            // delta = 0：不出凭证（0 金额分录会被 FinanceService.post 拒掉，坑 45/35）
            doc.setDeltaAmount(BigDecimal.ZERO);
            log.info("存货跌价计提单 {} 差额为 0，不出凭证", doc.getDocNo());
        } else {
            FinVoucher voucher = financeService.post(post);
            doc.setVoucherId(voucher.getId());
            doc.setVoucherNo(voucher.getDocNo());
            doc.setDeltaAmount(delta);
        }
        doc.setStatus(FinInventoryImpairment.STATUS_POSTED);
        doc.setPostedBy(currentUserId());
        doc.setPostedTime(java.time.LocalDateTime.now());
        impairmentMapper.updateById(doc);
        return detail(doc.getId());
    }

    /** 作废（仅草稿）：置 CLOSED 并逻辑删除明细，释放该期间以便重新生成。 */
    @Transactional
    public ImpairmentDocView close(Long id, String reason) {
        FinInventoryImpairment doc = requireDoc(id);
        if (!FinInventoryImpairment.STATUS_DRAFT.equals(doc.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿状态的计提单可以作废（当前 " + doc.getStatus() + "）");
        }
        itemMapper.delete(new LambdaQueryWrapper<FinInventoryImpairmentItem>()
                .eq(FinInventoryImpairmentItem::getImpairmentId, doc.getId()));
        doc.setStatus(FinInventoryImpairment.STATUS_CLOSED);
        if (StringUtils.hasText(reason)) {
            doc.setRemark(reason);
        }
        impairmentMapper.updateById(doc);
        return detail(doc.getId());
    }

    // ---------------------------------------------------------------- 计算核心

    /**
     * 期末结存 + 四级取价 + 逐物料 max(0, cost − nrv)。
     * <p>纯计算，不落库、不校验期间——{@link #generate} 与 {@link #overview} 共用（预演与落单必须同一套算法）。
     */
    private CalcResult calculate(LocalDate asOf) {
        LocalDate toDate = asOf.plusDays(1);
        List<ImpairmentMapper.MaterialStockRow> rows = stockMapper.selectMaterialStock(
                toDate.atStartOfDay(), asOf.minusMonths(12), toDate);

        CalcResult result = new CalcResult();
        for (ImpairmentMapper.MaterialStockRow row : rows) {
            BigDecimal qty = scale(row.getQty());
            BigDecimal cost = scale(row.getCostAmount());
            // 期末无结存：正常事实，静默跳过（不进 skipped 清单，否则真机必挂一堆「已发完」噪音）
            if (qty.signum() <= 0) {
                continue;
            }

            PricePick pick = pickPrice(row);
            if (pick == null) {
                ImpairmentSkippedView skipped = new ImpairmentSkippedView();
                skipped.setMaterialId(row.getMaterialId());
                skipped.setMaterialCode(codeOf(row));
                skipped.setMaterialName(nameOf(row));
                skipped.setQty(qty);
                skipped.setCostAmount(cost);
                skipped.setReason(ImpairmentSkippedView.REASON_NO_SALE_PRICE);
                result.skipped.add(skipped);
                continue;
            }

            CalcLine line = new CalcLine();
            line.materialId = row.getMaterialId();
            line.materialCode = codeOf(row);
            line.materialName = nameOf(row);
            line.unit = row.getUnit();
            line.category = row.getCategory();
            line.qty = qty;
            line.unrestrictedQty = scale(row.getUnrestrictedQty());
            line.costAmount = cost;
            line.costPrice = qty.signum() > 0 ? cost.divide(qty, 4, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            line.estimatedPrice = pick.price;
            line.priceSource = pick.source;
            line.sellingExpense = BigDecimal.ZERO;
            line.taxAmount = BigDecimal.ZERO;
            line.furtherCost = BigDecimal.ZERO;
            line.nrvPrice = pick.price;
            line.nrvAmount = scale(pick.price.multiply(qty));
            // 单项计提：本行亏了才提，盈利行不抵亏损行（D3）
            line.impairment = cost.subtract(line.nrvAmount).max(BigDecimal.ZERO).setScale(4, RoundingMode.HALF_UP);

            result.totalCost = result.totalCost.add(cost);
            result.totalNrv = result.totalNrv.add(line.nrvAmount);
            result.required = result.required.add(line.impairment);
            result.items.add(line);
        }
        return result;
    }

    /**
     * 四级取价链（D5）：主数据售价 → 近 12 月加权均价 → 最近一次成交 → 放弃。
     * <p>第 1 级「手工」不在这里——它发生在单据已生成之后（{@link #updateItem}）。
     * <p><b>返回 null 表示取不到价，调用方必须跳过并计数</b>，绝不能拿 0 当 NRV。
     */
    private PricePick pickPrice(ImpairmentMapper.MaterialStockRow row) {
        if (row.getSalePrice() != null && row.getSalePrice().signum() > 0) {
            return new PricePick(scale(row.getSalePrice()), FinInventoryImpairmentItem.SOURCE_SALE_PRICE);
        }
        if (row.getAvgPrice() != null && row.getAvgPrice().signum() > 0) {
            return new PricePick(scale(row.getAvgPrice()), FinInventoryImpairmentItem.SOURCE_DEAL_AVG);
        }
        if (row.getLastPrice() != null && row.getLastPrice().signum() > 0) {
            return new PricePick(scale(row.getLastPrice()), FinInventoryImpairmentItem.SOURCE_DEAL_LAST);
        }
        return null;
    }

    /** 改一项后重算该行的 NRV 与应计提 */
    private void recomputeLine(FinInventoryImpairmentItem item) {
        BigDecimal price = scale(item.getEstimatedPrice());
        BigDecimal nrvPrice = price
                .subtract(scale(item.getSellingExpense()))
                .subtract(scale(item.getTaxAmount()))
                .subtract(scale(item.getFurtherCost()));
        item.setNrvPrice(scale(nrvPrice));
        item.setNrvAmount(scale(nrvPrice.multiply(scale(item.getQty()))));
        item.setImpairmentAmount(scale(item.getCostAmount()).subtract(item.getNrvAmount())
                .max(BigDecimal.ZERO).setScale(4, RoundingMode.HALF_UP));
    }

    /** 改行后重算单据头汇总（成本/NRV/应计提/差额） */
    private void refreshSummary(FinInventoryImpairment doc) {
        List<FinInventoryImpairmentItem> items = itemMapper.selectList(
                new LambdaQueryWrapper<FinInventoryImpairmentItem>()
                        .eq(FinInventoryImpairmentItem::getImpairmentId, doc.getId()));
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalNrv = BigDecimal.ZERO;
        BigDecimal required = BigDecimal.ZERO;
        for (FinInventoryImpairmentItem item : items) {
            totalCost = totalCost.add(scale(item.getCostAmount()));
            totalNrv = totalNrv.add(scale(item.getNrvAmount()));
            required = required.add(scale(item.getImpairmentAmount()));
        }
        doc.setTotalCostAmount(scale(totalCost));
        doc.setTotalNrvAmount(scale(totalNrv));
        doc.setRequiredProvision(scale(required));
        doc.setItemCount(items.size());
        doc.setDeltaAmount(scale(required.subtract(scale(doc.getPreviousProvision()))));
        impairmentMapper.updateById(doc);
    }

    /**
     * 当前 1471 贷方余额（正数）。1471 是 {@code ASSET} 类，{@code subjectBalance} 按「借 − 贷」算余额，
     * 所以贷方余额为负，取负号变成「已计提多少」。
     * <p>{@code subjectBalance} 不剔除结转凭证（坑 67），但期末结转只动 6 开头与 4103、年度结转只动 4103/4104，
     * 都不碰 1471 —— 这里是那段规则的例外情形，不是坑（Q18）。
     */
    private BigDecimal currentProvision(LocalDate asOf) {
        List<SubjectBalanceRow> rows = financeService.subjectBalance(null, asOf);
        for (SubjectBalanceRow row : rows) {
            if (SUBJECT_PROVISION.equals(row.getSubjectCode())) {
                return scale(row.getBalance() == null ? BigDecimal.ZERO : row.getBalance().negate());
            }
        }
        return BigDecimal.ZERO;
    }

    // ---------------------------------------------------------------- 辅助

    private ImpairmentItemView toItemView(FinInventoryImpairmentItem item) {
        ImpairmentItemView view = new ImpairmentItemView();
        view.setId(item.getId());
        view.setMaterialId(item.getMaterialId());
        view.setMaterialCode(item.getMaterialCode());
        view.setMaterialName(item.getMaterialName());
        view.setUnit(item.getUnit());
        view.setCategory(item.getCategory());
        view.setQty(item.getQty());
        view.setUnrestrictedQty(item.getUnrestrictedQty());
        view.setCostAmount(item.getCostAmount());
        view.setCostPrice(item.getCostPrice());
        view.setEstimatedPrice(item.getEstimatedPrice());
        view.setPriceSource(item.getPriceSource());
        view.setSellingExpense(item.getSellingExpense());
        view.setTaxAmount(item.getTaxAmount());
        view.setFurtherCost(item.getFurtherCost());
        view.setNrvPrice(item.getNrvPrice());
        view.setNrvAmount(item.getNrvAmount());
        view.setImpairmentAmount(item.getImpairmentAmount());
        return view;
    }

    private VoucherPostRequest buildPost(FinInventoryImpairment doc, List<VoucherPostRequest.Line> lines, String remark) {
        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(FinanceService.BIZ_TYPE_INVENTORY_IMPAIRMENT);
        post.setBizId(doc.getId());
        post.setBizNo(doc.getDocNo());
        post.setVoucherDate(doc.getAsOfDate());
        post.setRemark(remark);
        post.setLines(lines);
        return post;
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subjectCode);
        l.setDebitAmount(debit);
        l.setCreditAmount(credit);
        return l;
    }

    private FinInventoryImpairment requireDoc(Long id) {
        FinInventoryImpairment doc = impairmentMapper.selectById(id);
        if (doc == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "存货跌价计提单不存在：" + id);
        }
        return doc;
    }

    private YearMonth parsePeriod(String period) {
        if (!StringUtils.hasText(period)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间不能为空");
        }
        try {
            return YearMonth.parse(period, PERIOD_FMT);
        } catch (RuntimeException e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式应为 yyyy-MM：" + period);
        }
    }

    /**
     * 当天计提单号：{@code IP + yyyyMMdd + 3 位流水}。
     * <p>取号必须走「含已删行」的查询（坑 17）：删掉当天最后一张后 max 会回退，新号与已删行重号。
     */
    private String nextDocNo() {
        String prefix = DOC_PREFIX + LocalDate.now().format(DOC_DATE_FMT);
        String max = impairmentMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (max != null) {
            try {
                seq = Integer.parseInt(max.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 编号异常从 1 重来，唯一索引会兜住真正的冲突
            }
        }
        return prefix + String.format("%03d", seq);
    }

    /** 物料已逻辑删除时主数据为空：用 #id 兜底，不能因为改名/删除就少提一个物料 */
    private String codeOf(ImpairmentMapper.MaterialStockRow row) {
        return StringUtils.hasText(row.getMaterialCode()) ? row.getMaterialCode() : "#" + row.getMaterialId();
    }

    private String nameOf(ImpairmentMapper.MaterialStockRow row) {
        return StringUtils.hasText(row.getMaterialName()) ? row.getMaterialName() : "（物料已删除）";
    }

    private BigDecimal scale(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(4, RoundingMode.HALF_UP);
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }

    // ---------------------------------------------------------------- 内部结构

    /** 取价结果：单价 + 来源 */
    private record PricePick(BigDecimal price, String source) {
    }

    /** 一行计算结果 */
    private static class CalcLine {
        Long materialId;
        String materialCode;
        String materialName;
        String unit;
        String category;
        BigDecimal qty;
        BigDecimal unrestrictedQty;
        BigDecimal costAmount;
        BigDecimal costPrice;
        BigDecimal estimatedPrice;
        String priceSource;
        BigDecimal sellingExpense;
        BigDecimal taxAmount;
        BigDecimal furtherCost;
        BigDecimal nrvPrice;
        BigDecimal nrvAmount;
        BigDecimal impairment;
    }

    /** 一次计算的汇总 */
    private static class CalcResult {
        final List<CalcLine> items = new ArrayList<>();
        final List<ImpairmentSkippedView> skipped = new ArrayList<>();
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalNrv = BigDecimal.ZERO;
        BigDecimal required = BigDecimal.ZERO;
    }
}
