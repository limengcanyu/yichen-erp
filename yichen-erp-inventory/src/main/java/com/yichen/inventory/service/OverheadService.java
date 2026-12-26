package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.OverheadVoucherPort;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.OverheadAllocationLineView;
import com.yichen.inventory.dto.OverheadAllocationRequest;
import com.yichen.inventory.dto.OverheadAllocationView;
import com.yichen.inventory.dto.OverheadItemView;
import com.yichen.inventory.dto.OverheadPeriodView;
import com.yichen.inventory.dto.OverheadSaveRequest;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.entity.InvOverheadAllocation;
import com.yichen.inventory.entity.InvOverheadAllocationLine;
import com.yichen.inventory.entity.InvOverheadItem;
import com.yichen.inventory.entity.InvOverheadPeriod;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvOverheadAllocationLineMapper;
import com.yichen.inventory.mapper.InvOverheadAllocationMapper;
import com.yichen.inventory.mapper.InvOverheadItemMapper;
import com.yichen.inventory.mapper.InvOverheadPeriodMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 制造费用归集与期末分配（M59-B，设计见 {@code docs/production-cost-accounting-design.md} §3 D4–D18）。
 *
 * <p>三件事：<b>归集</b>（一期间一张单，借 5101 / 贷 各费用科目）→ <b>分配</b>（按材料成本 / 数量 / 工时
 * 分摊到每一条完工入库流水，借 5002 / 贷 5101）→ <b>反分配</b>（逐流水回到原目标 + 冲销凭证）。
 *
 * <p>为什么分配要落到<b>入库流水</b>而不是工单：库存成本按批次桶存放，一个工单分批入库时，
 * 按工单分摊再把钱压在最后一张上会让那批单价虚高、前几批虚低（M22-B 的同款坑，M59-A 已修过一次）。
 *
 * <p>记账出口走 common 的 {@link OverheadVoucherPort}（finance 实现）：inventory 不依赖 finance，
 * 与 M54 库存期初同一个范式。
 */
@Service
@RequiredArgsConstructor
public class OverheadService {

    public static final String BASE_MATERIAL = "MATERIAL";
    public static final String BASE_QTY = "QTY";
    public static final String BASE_LABOR_MINUTES = "LABOR_MINUTES";

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_POSTED = "POSTED";
    public static final String STATUS_REVERSED = "REVERSED";
    public static final String ALLOC_APPLIED = "APPLIED";
    public static final String ALLOC_REVERSED = "REVERSED";

    /** 5101 制造费用：归集借方、分配贷方，期末应为 0 */
    private static final String SUBJECT_OVERHEAD = "5101";
    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private final InvOverheadPeriodMapper periodMapper;
    private final InvOverheadItemMapper itemMapper;
    private final InvOverheadAllocationMapper allocationMapper;
    private final InvOverheadAllocationLineMapper lineMapper;
    private final InvTransactionMapper transactionMapper;
    private final BaseMaterialMapper materialMapper;
    private final InvCostAdjustService costAdjustService;
    /** 记账出口：finance 提供实现；单独跑 inventory 时为空 */
    private final ObjectProvider<OverheadVoucherPort> voucherPortProvider;

    // ---------------------------------------------------------------- 归集单

    /** 某期间的归集 + 分配状态 + 5101 余额对照（页面首屏就调它） */
    public OverheadPeriodView view(String period) {
        YearMonth ym = parsePeriod(period);
        String p = ym.format(PERIOD_FMT);
        InvOverheadPeriod entity = findPeriod(p);
        OverheadVoucherPort port = port();

        OverheadPeriodView view = new OverheadPeriodView();
        view.setPeriod(p);
        view.setGlBalance(nz(port.periodDebitBalance(SUBJECT_OVERHEAD, p)));
        boolean closed = port.periodClosed(p);
        view.setPeriodClosed(closed);
        view.setTotalAmount(BigDecimal.ZERO.setScale(4));
        view.setItems(List.of());

        if (entity != null) {
            view.setId(entity.getId());
            view.setDocNo(entity.getDocNo());
            view.setStatus(entity.getStatus());
            view.setRemark(entity.getRemark());
            view.setTotalAmount(nz(entity.getTotalAmount()));
            view.setVoucherNo(entity.getVoucherNo());
            view.setVoucherId(entity.getVoucherId());
            view.setItems(itemsOf(entity.getId()).stream().map(this::toItemView).toList());
        }

        List<InvTransaction> inbounds = loadInbounds(ym);
        int excluded = 0;
        BigDecimal excludedAmount = BigDecimal.ZERO;
        int eligible = 0;
        for (InvTransaction t : inbounds) {
            if (hasMesOverhead(t)) {
                excluded++;
                excludedAmount = excludedAmount.add(nz(t.getOverheadCostAmount()));
            } else {
                eligible++;
            }
        }
        view.setEligibleCount(eligible);
        view.setExcludedCount(excluded);
        view.setExcludedAmount(excludedAmount.setScale(4, RoundingMode.HALF_UP));

        InvOverheadAllocation allocation = latestAllocation(p);
        if (allocation != null) {
            view.setAllocationId(allocation.getId());
            view.setAllocationDocNo(allocation.getDocNo());
            view.setAllocationStatus(allocation.getStatus());
            view.setAllocationTotal(nz(allocation.getTotalAmount()));
        }

        boolean posted = entity != null && STATUS_POSTED.equals(entity.getStatus());
        boolean hasApplied = allocation != null && ALLOC_APPLIED.equals(allocation.getStatus());
        // glDiff 的口径是「账面 5101 余额 − 还挂在该科目上的金额」：过账让它 +合计，分配让它 −合计，
        // 所以分配后应比 0，不是比归集单合计。拿合计硬比会让「已分配」的期间永远报 −8000 的假差额
        BigDecimal stillOnSubject = (posted ? nz(view.getTotalAmount()) : BigDecimal.ZERO)
                .subtract(hasApplied ? nz(view.getAllocationTotal()) : BigDecimal.ZERO);
        view.setGlDiff(nz(view.getGlBalance()).subtract(stillOnSubject));
        view.setCanSave(!closed && (entity == null || !STATUS_POSTED.equals(entity.getStatus())));
        view.setCanPost(!closed && entity != null && STATUS_DRAFT.equals(entity.getStatus())
                && nz(entity.getTotalAmount()).signum() > 0);
        view.setCanReverse(!closed && posted && !hasApplied);
        view.setCanAllocate(!closed && posted && !hasApplied && eligible > 0);
        return view;
    }

    /**
     * 保存归集单（草稿）：全量替换明细，同一期间只有一张。
     * <p>明细金额必须为正、科目必须 6 开头（设计 D15）——车间费用先记 6 开头，月末重分类进 5101。
     */
    @Transactional
    public OverheadPeriodView save(OverheadSaveRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求不能为空");
        }
        YearMonth ym = parsePeriod(req.getPeriod());
        String p = ym.format(PERIOD_FMT);
        if (port().periodClosed(p)) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED, "期间 " + p + " 已关账，不能维护归集单");
        }
        InvOverheadPeriod entity = findPeriod(p);
        if (entity != null && STATUS_POSTED.equals(entity.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "归集单已过账，修改请先红冲");
        }
        List<OverheadSaveRequest.Item> items = req.getItems() == null ? List.of() : req.getItems();
        BigDecimal total = BigDecimal.ZERO;
        List<InvOverheadItem> rows = new ArrayList<>();
        int lineNo = 0;
        for (OverheadSaveRequest.Item item : items) {
            String code = item.getSubjectCode() == null ? "" : item.getSubjectCode().trim();
            if (!StringUtils.hasText(code)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + (lineNo + 1) + " 行科目不能为空");
            }
            if (!code.startsWith("6")) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + (lineNo + 1) + " 行科目 " + code + " 不是损益类费用科目：制造费用归集只收 6 开头的明细");
            }
            BigDecimal amount = nz(item.getAmount());
            if (amount.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + (lineNo + 1) + " 行金额必须大于 0");
            }
            InvOverheadItem row = new InvOverheadItem();
            row.setLineNo(++lineNo);
            row.setSubjectCode(code);
            row.setSubjectName(StringUtils.hasText(item.getSubjectName()) ? item.getSubjectName().trim() : code);
            row.setAmount(amount.setScale(4, RoundingMode.HALF_UP));
            row.setSummary(item.getSummary());
            rows.add(row);
            total = total.add(row.getAmount());
        }

        if (entity == null) {
            entity = new InvOverheadPeriod();
            entity.setDocNo(generatePeriodDocNo(p));
            entity.setPeriod(p);
            entity.setStatus(STATUS_DRAFT);
            entity.setTotalAmount(total.setScale(4, RoundingMode.HALF_UP));
            entity.setRemark(req.getRemark());
            periodMapper.insert(entity);
        } else {
            entity.setTotalAmount(total.setScale(4, RoundingMode.HALF_UP));
            entity.setRemark(req.getRemark());
            entity.setStatus(STATUS_DRAFT);
            requireUpdated(periodMapper.updateById(entity), "归集单");
        }
        // 全量替换：老明细逻辑删除后重建（保留历史痕迹，报表只读未删的）
        itemMapper.delete(new LambdaQueryWrapper<InvOverheadItem>()
                .eq(InvOverheadItem::getPeriodId, entity.getId()));
        for (InvOverheadItem row : rows) {
            row.setPeriodId(entity.getId());
            row.setDocNo(entity.getDocNo());
            itemMapper.insert(row);
        }
        return view(p);
    }

    /** 归集单过账：借 5101 / 贷 明细科目 */
    @Transactional
    public OverheadPeriodView post(Long id) {
        InvOverheadPeriod entity = requirePeriod(id);
        if (!STATUS_DRAFT.equals(entity.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿归集单可以过账（当前 " + entity.getStatus() + "）");
        }
        if (port().periodClosed(entity.getPeriod())) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED, "期间 " + entity.getPeriod() + " 已关账，不能过账");
        }
        List<InvOverheadItem> items = itemsOf(entity.getId());
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "归集单没有明细，不能过账");
        }
        BigDecimal total = BigDecimal.ZERO;
        List<OverheadVoucherPort.CollectLine> lines = new ArrayList<>();
        for (InvOverheadItem item : items) {
            total = total.add(nz(item.getAmount()));
            lines.add(new OverheadVoucherPort.CollectLine(item.getSubjectCode(), nz(item.getAmount()),
                    StringUtils.hasText(item.getSummary()) ? item.getSummary()
                            : "制造费用归集-" + entity.getDocNo()));
        }
        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "归集单合计必须大于 0");
        }
        OverheadVoucherPort.VoucherRef ref = port().postCollect(
                new OverheadVoucherPort.CollectVoucher(entity.getId(), entity.getDocNo(), entity.getPeriod(), lines));
        entity.setTotalAmount(total.setScale(4, RoundingMode.HALF_UP));
        entity.setStatus(STATUS_POSTED);
        entity.setVoucherNo(ref.docNo());
        entity.setVoucherId(ref.voucherId());
        requireUpdated(periodMapper.updateById(entity), "归集单");
        return view(entity.getPeriod());
    }

    /** 归集单红冲：冲销凭证，状态回 REVERSED；已分配时先反分配 */
    @Transactional
    public OverheadPeriodView reverse(Long id) {
        InvOverheadPeriod entity = requirePeriod(id);
        if (!STATUS_POSTED.equals(entity.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有已过账的归集单可以红冲（当前 " + entity.getStatus() + "）");
        }
        boolean applied = allocationMapper.selectCount(new LambdaQueryWrapper<InvOverheadAllocation>()
                .eq(InvOverheadAllocation::getCollectId, entity.getId())
                .eq(InvOverheadAllocation::getStatus, ALLOC_APPLIED)) > 0;
        if (applied) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该期间已分配制造费用，请先反分配再红冲归集单");
        }
        if (entity.getVoucherId() != null) {
            port().voidVoucher(entity.getVoucherId());
        }
        entity.setStatus(STATUS_REVERSED);
        requireUpdated(periodMapper.updateById(entity), "归集单");
        return view(entity.getPeriod());
    }

    // ---------------------------------------------------------------- 分配

    /** 试算：只算不落库，返回每条入库流水的基数与分摊额（设计 D16 的 glBalance / glDiff 一并回） */
    public OverheadAllocationView preview(OverheadAllocationRequest req) {
        YearMonth ym = parsePeriod(req == null ? null : req.getPeriod());
        String baseType = normalizeBaseType(req == null ? null : req.getBaseType());
        InvOverheadPeriod collect = requirePostedCollect(ym);
        List<Candidate> candidates = candidates(ym);
        BigDecimal total = nz(collect.getTotalAmount());

        OverheadAllocationView view = toPreview(ym, collect, baseType, total, candidates);
        view.setGlBalance(nz(port().periodDebitBalance(SUBJECT_OVERHEAD, ym.format(PERIOD_FMT))));
        view.setGlDiff(view.getGlBalance().subtract(view.getCollectTotal()));
        return view;
    }

    /** 应用分配：落批次 + 明细 → 逐条入库流水重估 → 借 5002 / 贷 5101 */
    @Transactional
    public OverheadAllocationView apply(OverheadAllocationRequest req) {
        YearMonth ym = parsePeriod(req == null ? null : req.getPeriod());
        String p = ym.format(PERIOD_FMT);
        String baseType = normalizeBaseType(req == null ? null : req.getBaseType());
        if (port().periodClosed(p)) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED, "期间 " + p + " 已关账，不能分配制造费用");
        }
        InvOverheadPeriod collect = requirePostedCollect(ym);
        InvOverheadAllocation existing = latestAllocation(p);
        if (existing != null && ALLOC_APPLIED.equals(existing.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "本期已分配（" + existing.getDocNo() + "），一个期间只允许一次分配，请先反分配");
        }
        List<Candidate> candidates = candidates(ym);
        BigDecimal total = nz(collect.getTotalAmount());
        if (candidates.stream().noneMatch(c -> !c.excluded())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "本期没有可参与分配的完工入库单");
        }
        OverheadAllocationView preview = toPreview(ym, collect, baseType, total, candidates);

        InvOverheadAllocation allocation = new InvOverheadAllocation();
        allocation.setDocNo(generateAllocationDocNo(p));
        allocation.setPeriod(p);
        allocation.setCollectId(collect.getId());
        allocation.setBaseType(baseType);
        allocation.setBaseTotal(nz(preview.getBaseTotal()));
        allocation.setTotalAmount(total.setScale(4, RoundingMode.HALF_UP));
        allocation.setExcludedCount(preview.getExcludedCount());
        allocation.setExcludedAmount(nz(preview.getExcludedAmount()));
        allocation.setStatus(ALLOC_APPLIED);
        allocation.setRemark("按" + baseTypeName(baseType) + "分摊归集单 " + collect.getDocNo());
        allocationMapper.insert(allocation);

        LocalDate voucherDate = voucherDateOf(ym);
        int lineNo = 0;
        for (OverheadAllocationLineView row : preview.getLines()) {
            InvOverheadAllocationLine line = new InvOverheadAllocationLine();
            line.setAllocationId(allocation.getId());
            line.setLineNo(++lineNo);
            line.setTransId(row.getTransId());
            line.setWorkOrderNo(row.getWorkOrderNo());
            line.setMaterialId(row.getMaterialId());
            line.setMaterialName(row.getMaterialName());
            line.setQuantity(nz(row.getQuantity()));
            line.setBaseValue(nz(row.getBaseValue()));
            line.setShareAmount(nz(row.getShareAmount()));
            line.setOldTargetAmount(nz(row.getOldTargetAmount()));
            line.setNewTargetAmount(nz(row.getNewTargetAmount()));
            line.setStatus(ALLOC_APPLIED);
            if (line.getShareAmount().signum() > 0) {
                // 逐条入库流水把金额设成「原目标 + 本批分摊」：库存成本按批次桶存，
                // 分到流水的钱才是真正落到那个批次的单价上（设计 D8）
                InvCostAdjust adjust = costAdjustService.adjustByInbound(line.getTransId(),
                        line.getNewTargetAmount(), null, null, null, voucherDate);
                line.setAdjustDocNo(adjust.getDocNo());
            }
            lineMapper.insert(line);
            row.setLineNo(lineNo);
            row.setAdjustDocNo(line.getAdjustDocNo());
            row.setStatus(ALLOC_APPLIED);
        }

        OverheadVoucherPort.VoucherRef ref = port().postAllocation(
                new OverheadVoucherPort.AllocationVoucher(allocation.getId(), allocation.getDocNo(), p,
                        nz(allocation.getTotalAmount()), voucherDate));
        allocation.setVoucherNo(ref.docNo());
        allocation.setVoucherId(ref.voucherId());
        requireUpdated(allocationMapper.updateById(allocation), "分配批次");

        preview.setId(allocation.getId());
        preview.setDocNo(allocation.getDocNo());
        preview.setVoucherNo(ref.docNo());
        preview.setStatus(ALLOC_APPLIED);
        preview.setCreatedTime(allocation.getCreatedTime());
        return preview;
    }

    /** 反分配：逐条流水回到分配前的目标金额，冲销分配凭证，状态 REVERSED */
    @Transactional
    public OverheadAllocationView reverseAllocation(Long id) {
        InvOverheadAllocation allocation = allocationMapper.selectById(id);
        if (allocation == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "分配批次不存在");
        }
        if (!ALLOC_APPLIED.equals(allocation.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有已分配的批次可以反分配（当前 " + allocation.getStatus() + "）");
        }
        if (port().periodClosed(allocation.getPeriod())) {
            throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                    "期间 " + allocation.getPeriod() + " 已关账，不能反分配");
        }
        YearMonth ym = parsePeriod(allocation.getPeriod());
        LocalDate voucherDate = voucherDateOf(ym);
        List<InvOverheadAllocationLine> lines = allocationMapperLines(allocation.getId());
        for (InvOverheadAllocationLine line : lines) {
            if (nz(line.getShareAmount()).signum() == 0) {
                line.setStatus(ALLOC_REVERSED);
                requireUpdated(lineMapper.updateById(line), "分配明细");
                continue;
            }
            // 反分配是「设回原目标」而不是「减掉差额」——重估可逆，所以不用记差额（设计 D9）
            costAdjustService.adjustByInbound(line.getTransId(), nz(line.getOldTargetAmount()),
                    null, null, null, voucherDate);
            line.setStatus(ALLOC_REVERSED);
            requireUpdated(lineMapper.updateById(line), "分配明细");
        }
        if (allocation.getVoucherId() != null) {
            port().voidVoucher(allocation.getVoucherId());
        }
        allocation.setStatus(ALLOC_REVERSED);
        requireUpdated(allocationMapper.updateById(allocation), "分配批次");
        return allocationView(allocation);
    }

    /** 某期间最新一个分配批次（含明细）；没有则 null */
    public OverheadAllocationView latestAllocationView(String period) {
        YearMonth ym = parsePeriod(period);
        InvOverheadAllocation allocation = latestAllocation(ym.format(PERIOD_FMT));
        return allocation == null ? null : allocationView(allocation);
    }

    // ---------------------------------------------------------------- 内部

    /** 一条待分摊的完工入库流水（试算与应用共用，保证两边算出来一模一样） */
    private record Candidate(InvTransaction trans, boolean excluded, BigDecimal baseValue,
                             BigDecimal oldTarget, BigDecimal shareAmount, String materialName) {
    }

    private List<Candidate> candidates(YearMonth ym) {
        List<InvTransaction> inbounds = loadInbounds(ym);
        Map<Long, BigDecimal> adjusted = effectiveAdjustments(inbounds);
        Map<Long, String> names = materialNames(inbounds);
        List<Candidate> list = new ArrayList<>();
        for (InvTransaction t : inbounds) {
            BigDecimal oldTarget = nz(t.getCostAmount())
                    .add(adjusted.getOrDefault(t.getId(), BigDecimal.ZERO));
            list.add(new Candidate(t, hasMesOverhead(t), baseValueOf(t, BASE_MATERIAL),
                    oldTarget, BigDecimal.ZERO, names.get(t.getMaterialId())));
        }
        return list;
    }

    private OverheadAllocationView toPreview(YearMonth ym, InvOverheadPeriod collect, String baseType,
                                             BigDecimal total, List<Candidate> candidates) {
        List<Candidate> eligible = new ArrayList<>();
        int excludedCount = 0;
        BigDecimal excludedAmount = BigDecimal.ZERO;
        for (Candidate c : candidates) {
            if (c.excluded()) {
                excludedCount++;
                excludedAmount = excludedAmount.add(nz(c.trans().getOverheadCostAmount()));
            } else {
                eligible.add(c);
            }
        }
        // 分摊标准由调用方选：candidates() 默认按材料算基数，这里按选中的口径重取
        List<Candidate> weighted = new ArrayList<>();
        BigDecimal baseTotal = BigDecimal.ZERO;
        for (Candidate c : eligible) {
            BigDecimal base = baseValueOf(c.trans(), baseType);
            baseTotal = baseTotal.add(base);
            weighted.add(new Candidate(c.trans(), false, base, c.oldTarget(), BigDecimal.ZERO, c.materialName()));
        }
        if (weighted.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "本期没有可参与分配的完工入库单");
        }
        if (baseTotal.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "按「" + baseTypeName(baseType) + "」分摊的基数为 0：本期入库单没有可用的"
                            + baseTypeName(baseType) + "，请换一种分摊标准");
        }
        // 前 N-1 条按比例舍入，最后一条（基数 > 0 的）取剩余，保证 Σ分摊 = 总额（设计 D14）
        int lastIndex = -1;
        for (int i = 0; i < weighted.size(); i++) {
            if (weighted.get(i).baseValue().signum() > 0) {
                lastIndex = i;
            }
        }
        BigDecimal allocated = BigDecimal.ZERO;
        List<OverheadAllocationLineView> lines = new ArrayList<>();
        int lineNo = 0;
        for (int i = 0; i < weighted.size(); i++) {
            Candidate c = weighted.get(i);
            BigDecimal share;
            if (i == lastIndex) {
                share = total.subtract(allocated).setScale(4, RoundingMode.HALF_UP);
            } else if (c.baseValue().signum() <= 0) {
                share = BigDecimal.ZERO.setScale(4);
            } else {
                share = total.multiply(c.baseValue())
                        .divide(baseTotal, 4, RoundingMode.HALF_UP);
            }
            allocated = allocated.add(share);

            OverheadAllocationLineView line = new OverheadAllocationLineView();
            line.setLineNo(++lineNo);
            line.setTransId(c.trans().getId());
            line.setWorkOrderNo(c.trans().getBizNo());
            line.setMaterialId(c.trans().getMaterialId());
            line.setMaterialName(c.materialName());
            line.setQuantity(nz(c.trans().getQuantity()));
            line.setBaseValue(c.baseValue());
            line.setShareAmount(share);
            line.setOldTargetAmount(c.oldTarget());
            line.setNewTargetAmount(c.oldTarget().add(share).setScale(4, RoundingMode.HALF_UP));
            line.setZeroBase(c.baseValue().signum() <= 0);
            lines.add(line);
        }
        OverheadAllocationView view = new OverheadAllocationView();
        view.setPeriod(ym.format(PERIOD_FMT));
        view.setBaseType(baseType);
        view.setBaseTotal(baseTotal.setScale(4, RoundingMode.HALF_UP));
        view.setTotalAmount(total.setScale(4, RoundingMode.HALF_UP));
        view.setCollectTotal(nz(collect.getTotalAmount()));
        view.setExcludedCount(excludedCount);
        view.setExcludedAmount(excludedAmount.setScale(4, RoundingMode.HALF_UP));
        view.setLines(lines);
        return view;
    }

    private OverheadAllocationView allocationView(InvOverheadAllocation allocation) {
        OverheadAllocationView view = new OverheadAllocationView();
        view.setId(allocation.getId());
        view.setDocNo(allocation.getDocNo());
        view.setPeriod(allocation.getPeriod());
        view.setBaseType(allocation.getBaseType());
        view.setBaseTotal(nz(allocation.getBaseTotal()));
        view.setTotalAmount(nz(allocation.getTotalAmount()));
        view.setExcludedCount(allocation.getExcludedCount() == null ? 0 : allocation.getExcludedCount());
        view.setExcludedAmount(nz(allocation.getExcludedAmount()));
        view.setVoucherNo(allocation.getVoucherNo());
        view.setStatus(allocation.getStatus());
        view.setCreatedTime(allocation.getCreatedTime());
        InvOverheadPeriod collect = periodMapper.selectById(allocation.getCollectId());
        view.setCollectTotal(collect == null ? BigDecimal.ZERO : nz(collect.getTotalAmount()));
        List<OverheadAllocationLineView> lines = new ArrayList<>();
        for (InvOverheadAllocationLine line : allocationMapperLines(allocation.getId())) {
            OverheadAllocationLineView row = new OverheadAllocationLineView();
            row.setLineNo(line.getLineNo());
            row.setTransId(line.getTransId());
            row.setWorkOrderNo(line.getWorkOrderNo());
            row.setMaterialId(line.getMaterialId());
            row.setMaterialName(line.getMaterialName());
            row.setQuantity(nz(line.getQuantity()));
            row.setBaseValue(nz(line.getBaseValue()));
            row.setShareAmount(nz(line.getShareAmount()));
            row.setOldTargetAmount(nz(line.getOldTargetAmount()));
            row.setNewTargetAmount(nz(line.getNewTargetAmount()));
            row.setAdjustDocNo(line.getAdjustDocNo());
            row.setStatus(line.getStatus());
            row.setZeroBase(nz(line.getBaseValue()).signum() <= 0);
            lines.add(row);
        }
        view.setLines(lines);
        return view;
    }

    /**
     * 本期完工入库流水：{@code MES_IN} + {@code MES_WORK_ORDER} + 非退料（{@code source_biz_no IS NULL}）。
     * <p>退料（MES 退料会带原领料单号）不是完工，不参与费用分摊——与 M59-A 的工单成本表同一口径（设计 D3）。
     */
    private List<InvTransaction> loadInbounds(YearMonth ym) {
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.plusMonths(1).atDay(1);
        return transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getTransType, "MES_IN")
                .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                .isNull(InvTransaction::getSourceBizNo)
                .gt(InvTransaction::getQuantity, BigDecimal.ZERO)
                .apply("COALESCE(trans_time, created_time) >= {0}", from.atStartOfDay())
                .apply("COALESCE(trans_time, created_time) < {0}", to.atStartOfDay())
                .orderByAsc(InvTransaction::getId));
    }

    /** 已含 MES 附加费的入库单（> 0 才算）：这部分再分配一次就是重复计费（设计 D6） */
    private static boolean hasMesOverhead(InvTransaction t) {
        return nz(t.getOverheadCostAmount()).signum() > 0;
    }

    private static BigDecimal baseValueOf(InvTransaction t, String baseType) {
        return switch (baseType) {
            case BASE_QTY -> nz(t.getQuantity());
            case BASE_LABOR_MINUTES -> t.getLaborMinutes() == null
                    ? BigDecimal.ZERO : BigDecimal.valueOf(t.getLaborMinutes());
            default -> nz(t.getMaterialCostAmount());
        };
    }

    /**
     * 每条入库流水已生效的重估差额累计（key = 入库流水 id），取数走重估流水的 biz_id。
     *
     * <p>M89：{@code COST_ADJ}（在库差额）与 {@code COST_REALIZED}（已实现差额）都要认。
     * 本方法在仓库里有三份副本（另两处：{@code InvCostAdjustService} / {@code CostVarianceCloseService}），必须同改。
     */
    private Map<Long, BigDecimal> effectiveAdjustments(List<InvTransaction> inbounds) {
        Map<Long, BigDecimal> map = new HashMap<>();
        if (inbounds.isEmpty()) {
            return map;
        }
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

    private InvOverheadPeriod findPeriod(String period) {
        return periodMapper.selectOne(new LambdaQueryWrapper<InvOverheadPeriod>()
                .eq(InvOverheadPeriod::getPeriod, period).last("LIMIT 1"));
    }

    private InvOverheadPeriod requirePeriod(Long id) {
        InvOverheadPeriod entity = periodMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "归集单不存在");
        }
        return entity;
    }

    private InvOverheadPeriod requirePostedCollect(YearMonth ym) {
        InvOverheadPeriod collect = findPeriod(ym.format(PERIOD_FMT));
        if (collect == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "期间 " + ym.format(PERIOD_FMT) + " 还没有归集单");
        }
        if (!STATUS_POSTED.equals(collect.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "归集单 " + collect.getDocNo() + " 还没过账，不能分配");
        }
        return collect;
    }

    private List<InvOverheadItem> itemsOf(Long periodId) {
        return itemMapper.selectList(new LambdaQueryWrapper<InvOverheadItem>()
                .eq(InvOverheadItem::getPeriodId, periodId)
                .orderByAsc(InvOverheadItem::getLineNo));
    }

    private OverheadItemView toItemView(InvOverheadItem item) {
        OverheadItemView view = new OverheadItemView();
        view.setLineNo(item.getLineNo());
        view.setSubjectCode(item.getSubjectCode());
        view.setSubjectName(item.getSubjectName());
        view.setAmount(nz(item.getAmount()));
        view.setSummary(item.getSummary());
        return view;
    }

    private InvOverheadAllocation latestAllocation(String period) {
        List<InvOverheadAllocation> list = allocationMapper.selectList(new LambdaQueryWrapper<InvOverheadAllocation>()
                .eq(InvOverheadAllocation::getPeriod, period)
                .orderByDesc(InvOverheadAllocation::getCreatedTime)
                .last("LIMIT 1"));
        return list.isEmpty() ? null : list.get(0);
    }

    private List<InvOverheadAllocationLine> allocationMapperLines(Long allocationId) {
        return lineMapper.selectList(new LambdaQueryWrapper<InvOverheadAllocationLine>()
                .eq(InvOverheadAllocationLine::getAllocationId, allocationId)
                .orderByAsc(InvOverheadAllocationLine::getLineNo));
    }

    private static String normalizeBaseType(String baseType) {
        if (!StringUtils.hasText(baseType)) {
            return BASE_MATERIAL;
        }
        String t = baseType.trim().toUpperCase();
        if (!BASE_QTY.equals(t) && !BASE_LABOR_MINUTES.equals(t) && !BASE_MATERIAL.equals(t)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "分摊标准只能是 MATERIAL（材料成本）/ QTY（完工数量）/ LABOR_MINUTES（报工工时）");
        }
        return t;
    }

    private static String baseTypeName(String baseType) {
        return switch (baseType) {
            case BASE_QTY -> "完工数量";
            case BASE_LABOR_MINUTES -> "报工工时";
            default -> "直接材料成本";
        };
    }

    /**
     * 分配/反分配的凭证日期：期间最后一天，且不超过今天。
     * <p>给 11 月补分配时凭证若落 12 月，就成「5002 借在 12 月、5101 贷在 11 月」的跨期错配（设计 D10）。
     */
    private static LocalDate voucherDateOf(YearMonth ym) {
        LocalDate end = ym.atEndOfMonth();
        LocalDate today = LocalDate.now();
        return end.isAfter(today) ? today : end;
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

    private OverheadVoucherPort port() {
        OverheadVoucherPort port = voucherPortProvider.getIfAvailable();
        if (port == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "财务模块未启用，无法记账");
        }
        return port;
    }

    /**
     * 并发兜底（坑 52）：{@code updateById} 更新 0 行只返回 0、不抛异常，
     * 同一期间两人同时过账/分配时后提交的一方必须自己发现。
     */
    private static void requireUpdated(int rows, String what) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, what + "已被他人修改，请刷新重试");
        }
    }

    /** 归集单号 OH + yyyyMM + '-' + 3 位（含已删行取号，坑 17） */
    private String generatePeriodDocNo(String period) {
        String prefix = "OH" + period.replace("-", "") + "-";
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        String max = periodMapper.selectMaxDocNoIncludeDeleted(tenantId, prefix + "%");
        return prefix + String.format("%03d", seqOf(max, prefix));
    }

    /** 分配单号 OA + yyyyMMdd + '-' + 3 位 */
    private String generateAllocationDocNo(String period) {
        String prefix = "OA" + period.replace("-", "") + "-";
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        String max = allocationMapper.selectMaxDocNoIncludeDeleted(tenantId, prefix + "%");
        return prefix + String.format("%03d", seqOf(max, prefix));
    }

    private static int seqOf(String max, String prefix) {
        if (max != null && max.length() > prefix.length()) {
            try {
                return Integer.parseInt(max.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 单号被人改过：退回 1，唯一索引会兜住
            }
        }
        return 1;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    /** 供报表/检查项判断「本期有没有归集但没分配」时复用 */
    public InvOverheadPeriod findByPeriod(String period) {
        return findPeriod(period);
    }

    /** 供检查项使用：某期间是否已有 APPLIED 的分配批次 */
    public boolean hasAppliedAllocation(String period) {
        return allocationMapper.selectCount(new LambdaQueryWrapper<InvOverheadAllocation>()
                .eq(InvOverheadAllocation::getPeriod, period)
                .eq(InvOverheadAllocation::getStatus, ALLOC_APPLIED)) > 0;
    }
}
