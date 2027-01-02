package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.service.SupplierService;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.finance.dto.ArapCreateRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.dto.IssueResult;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.SubcontractComponentView;
import com.yichen.purchase.dto.SubcontractDocView;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractIssueView;
import com.yichen.purchase.dto.SubcontractItemView;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractReturnRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.dto.SubcontractView;
import com.yichen.purchase.entity.PurSubcontract;
import com.yichen.purchase.entity.PurSubcontractComponent;
import com.yichen.purchase.entity.PurSubcontractIssue;
import com.yichen.purchase.entity.PurSubcontractIssueItem;
import com.yichen.purchase.entity.PurSubcontractItem;
import com.yichen.purchase.entity.PurSubcontractReceipt;
import com.yichen.purchase.entity.PurSubcontractReceiptItem;
import com.yichen.purchase.entity.PurSubcontractReturn;
import com.yichen.purchase.entity.PurSubcontractReturnItem;
import com.yichen.purchase.mapper.PurSubcontractComponentMapper;
import com.yichen.purchase.mapper.PurSubcontractIssueItemMapper;
import com.yichen.purchase.mapper.PurSubcontractIssueMapper;
import com.yichen.purchase.mapper.PurSubcontractItemMapper;
import com.yichen.purchase.mapper.PurSubcontractMapper;
import com.yichen.purchase.mapper.PurSubcontractReceiptItemMapper;
import com.yichen.purchase.mapper.PurSubcontractReceiptMapper;
import com.yichen.purchase.mapper.PurSubcontractReturnItemMapper;
import com.yichen.purchase.mapper.PurSubcontractReturnMapper;
import com.yichen.purchase.support.PaymentTerms;
import com.yichen.workflow.service.ApprovalEngine;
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
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 委外加工（M60）：我方供料 → 供应商加工 → 收回成品付加工费。
 *
 * <p>三张凭证（docs/subcontracting-design.md §3 D3）：
 * 发料 借 1408 / 贷 1405；退料 借 1405 / 贷 1408；
 * 收货 借 1405（组件 + 加工费）/ 贷 1408（组件）/ 贷 2202（加工费）。</p>
 *
 * <p>组件成本按「本行已发料金额 × 本次收货量 ÷ 订单数量」转出，<b>最后一次收货吸收尾差</b>
 * （与折旧「总额 ÷ 期数」同范式，AGENTS.md 坑 36）。</p>
 */
@Service
@RequiredArgsConstructor
public class SubcontractService {

    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_SUBMITTED = "SUBMITTED";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_CLOSED = "CLOSED";

    private static final String BIZ = ApprovalBizType.SUBCONTRACT;

    private static final String SUBJECT_STOCK = "1405";
    private static final String SUBJECT_SUBCON = "1408";
    private static final String SUBJECT_AP = "2202";

    private static final String BIZ_TYPE_ISSUE = "PURCHASE_SUBCONTRACT_ISSUE";
    private static final String BIZ_TYPE_RECEIPT = "PURCHASE_SUBCONTRACT_RECEIPT";
    private static final String BIZ_TYPE_RETURN = "PURCHASE_SUBCONTRACT_RETURN";
    /** 应付的业务类型（只对加工费生成，料钱不产生应付） */
    public static final String ARAP_BIZ_RECEIPT = "SUBCONTRACT_RECEIPT";

    /** 单次提交的行数上限（D15，防止一次塞几千行把前端拖死） */
    private static final int MAX_ITEMS = 50;
    private static final int MAX_LINES = 200;

    private final PurSubcontractMapper subcontractMapper;
    private final PurSubcontractItemMapper itemMapper;
    private final PurSubcontractComponentMapper componentMapper;
    private final PurSubcontractIssueMapper issueMapper;
    private final PurSubcontractIssueItemMapper issueItemMapper;
    private final PurSubcontractReceiptMapper receiptMapper;
    private final PurSubcontractReceiptItemMapper receiptItemMapper;
    private final PurSubcontractReturnMapper returnMapper;
    private final PurSubcontractReturnItemMapper returnItemMapper;
    private final BaseSupplierMapper supplierMapper;
    /** 供应商准入（M138） */
    private final SupplierService supplierService;
    private final BaseWarehouseMapper warehouseMapper;
    private final PaymentTerms paymentTerms;
    private final BaseMaterialMapper materialMapper;
    private final InventoryService inventoryService;
    private final FinanceService financeService;
    private final ArapService arapService;
    private final ApprovalEngine approvalEngine;

    // ------------------------------------------------------------------ 查询

    public IPage<PurSubcontract> page(long pageNum, long pageSize, String keyword, String status,
                                      Long supplierId) {
        LambdaQueryWrapper<PurSubcontract> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(PurSubcontract::getDocNo, keyword).or().like(PurSubcontract::getRemark, keyword));
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurSubcontract::getStatus, status);
        }
        if (supplierId != null) {
            wrapper.eq(PurSubcontract::getSupplierId, supplierId);
        }
        wrapper.orderByDesc(PurSubcontract::getCreatedTime);
        IPage<PurSubcontract> page = subcontractMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillHeadNames(page.getRecords());
        fillItemSummaries(page.getRecords());
        return page;
    }

    public SubcontractView detail(Long id) {
        PurSubcontract sub = requireSub(id);
        return buildView(sub);
    }

    /**
     * 按跨系统业务键查委外单（M118）：MES 工单号 + 工序序号。
     * 同一工单同一工序只应有一张在途单，找到即返回（供开放接口幂等判定）。
     */
    public PurSubcontract findByExternal(String externalNo, String sourceRef) {
        if (!StringUtils.hasText(externalNo) || !StringUtils.hasText(sourceRef)) {
            return null;
        }
        return subcontractMapper.selectOne(new LambdaQueryWrapper<PurSubcontract>()
                .eq(PurSubcontract::getExternalNo, externalNo)
                .eq(PurSubcontract::getSourceRef, sourceRef)
                .orderByDesc(PurSubcontract::getId)
                .last("LIMIT 1"));
    }

    /** 按委外单号查单据（M119 开放发料）：MES 只拿到 bizNo，用这个定位 */
    public PurSubcontract findByDocNo(String docNo) {
        if (!StringUtils.hasText(docNo)) {
            return null;
        }
        return subcontractMapper.selectOne(new LambdaQueryWrapper<PurSubcontract>()
                .eq(PurSubcontract::getDocNo, docNo)
                .last("LIMIT 1"));
    }

    /** 按外部单号批量查委外单（M118 状态回查）：空集合返回空列表 */
    public List<PurSubcontract> listByExternalNos(List<String> externalNos) {        if (externalNos == null || externalNos.isEmpty()) {
            return List.of();
        }
        return subcontractMapper.selectList(new LambdaQueryWrapper<PurSubcontract>()
                .in(PurSubcontract::getExternalNo, externalNos)
                .orderByAsc(PurSubcontract::getSourceRef));
    }

    // ------------------------------------------------------------------ 建单 / 改单

    @Transactional
    public Long create(SubcontractSaveRequest req) {
        validate(req);
        PurSubcontract sub = new PurSubcontract();
        sub.setDocNo(nextDocNo());
        sub.setStatus(STATUS_DRAFT);
        applyHead(sub, req);
        subcontractMapper.insert(sub);
        saveItems(sub, req);
        return sub.getId();
    }

    @Transactional
    public void update(Long id, SubcontractSaveRequest req) {
        PurSubcontract sub = requireSub(id);
        if (!editable(sub)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿或已驳回的委外单才能修改；已提交/已批准的单请关单后重开");
        }
        validate(req);
        applyHead(sub, req);
        subcontractMapper.updateById(sub);
        // 全量替换：明细行没有独立业务含义，改动一律重建（与归集单同一做法）
        itemMapper.delete(new LambdaQueryWrapper<PurSubcontractItem>().eq(PurSubcontractItem::getSubcontractId, id));
        componentMapper.delete(new LambdaQueryWrapper<PurSubcontractComponent>()
                .eq(PurSubcontractComponent::getSubcontractId, id));
        saveItems(sub, req);
    }

    @Transactional
    public void deleteSubcontract(Long id) {
        PurSubcontract sub = requireSub(id);
        if (!editable(sub)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿或已驳回的委外单才能删除；已批准的单请关单");
        }
        if (issueMapper.selectCount(new LambdaQueryWrapper<PurSubcontractIssue>()
                .eq(PurSubcontractIssue::getSubcontractId, id)) > 0
                || receiptMapper.selectCount(new LambdaQueryWrapper<PurSubcontractReceipt>()
                .eq(PurSubcontractReceipt::getSubcontractId, id)) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "已经有发料/收货记录的委外单不能删除");
        }
        subcontractMapper.deleteById(id);
        itemMapper.delete(new LambdaQueryWrapper<PurSubcontractItem>().eq(PurSubcontractItem::getSubcontractId, id));
        componentMapper.delete(new LambdaQueryWrapper<PurSubcontractComponent>()
                .eq(PurSubcontractComponent::getSubcontractId, id));
    }

    // ------------------------------------------------------------------ 审批

    @Transactional
    public void submit(Long id) {
        PurSubcontract sub = requireSub(id);
        if (!editable(sub)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或已驳回的委外单才能提交");
        }
        if (itemMapper.selectCount(new LambdaQueryWrapper<PurSubcontractItem>()
                .eq(PurSubcontractItem::getSubcontractId, id)) == 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外单没有成品行");
        }
        boolean started = approvalEngine.start(BIZ, id, sub.getDocNo(), nz(sub.getTotalProcessingAmount()),
                ApprovalBizType.SOURCE_MANUAL);
        // 先落 SUBMITTED 再走 markApproved：没配规则时是「提交即通过」，markApproved 只接受 SUBMITTED（坑 31）
        sub.setStatus(STATUS_SUBMITTED);
        subcontractMapper.updateById(sub);
        if (!started) {
            markApproved(id);
        }
    }

    /** 审核按钮：已在审批流里就走引擎，否则「草稿 → 提交 → 通过」一次完成（与其他单据同一手势） */
    @Transactional
    public void approve(Long id) {
        PurSubcontract sub = requireSub(id);
        if (STATUS_SUBMITTED.equals(sub.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!editable(sub)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或已驳回的委外单才能审核");
        }
        submit(id);
    }

    @Transactional
    public void reject(Long id, String comment) {
        if (approvalEngine.findRunning(BIZ, id) != null) {
            approvalEngine.reject(BIZ, id, comment);
        } else {
            markRejected(id, comment);
        }
    }

    @Transactional
    public void markApproved(Long id) {
        PurSubcontract sub = requireSub(id);
        if (!STATUS_SUBMITTED.equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "单据状态为 " + sub.getStatus() + "，不允许流转到 APPROVED");
        }
        sub.setStatus(STATUS_APPROVED);
        sub.setAuditorId(currentUserId());
        sub.setAuditTime(LocalDateTime.now());
        subcontractMapper.updateById(sub);
    }

    @Transactional
    public void markRejected(Long id, String comment) {
        PurSubcontract sub = requireSub(id);
        if (!STATUS_SUBMITTED.equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的委外单才能驳回");
        }
        sub.setStatus(STATUS_REJECTED);
        sub.setRejectReason(comment);
        sub.setAuditorId(currentUserId());
        sub.setAuditTime(LocalDateTime.now());
        subcontractMapper.updateById(sub);
    }

    /** 关单：不拦「料还在供应商处」，但把数量与金额写进提示（D12） */
    @Transactional
    public SubcontractView close(Long id) {
        PurSubcontract sub = requireSub(id);
        if (STATUS_CLOSED.equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该委外单已关单，请勿重复关闭");
        }
        if (!STATUS_APPROVED.equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已批准的委外单才能关单");
        }
        SubcontractView before = buildView(sub);
        sub.setStatus(STATUS_CLOSED);
        subcontractMapper.updateById(sub);
        SubcontractView after = buildView(requireSub(id));
        after.setCloseNotice(before.getCloseNotice());
        return after;
    }

    // ------------------------------------------------------------------ 发料

    @Transactional
    public SubcontractView issue(Long id, SubcontractIssueRequest req) {
        PurSubcontract sub = requireApproved(id);
        List<SubcontractIssueRequest.Line> lines = req.getLines() == null ? List.of() : req.getLines();
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发料明细不能为空");
        }
        if (lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一次最多发 " + MAX_LINES + " 行");
        }
        LocalDate issueDate = req.getIssueDate() != null ? req.getIssueDate() : LocalDate.now();

        PurSubcontractIssue issue = new PurSubcontractIssue();
        issue.setDocNo(nextIssueDocNo());
        issue.setSubcontractId(id);
        // M124：对方单号落库，是「按 MES 单号回填成本 / 对账」的唯一精确键
        issue.setExternalNo(StringUtils.hasText(req.getExternalNo()) ? req.getExternalNo().trim() : null);
        issue.setIssueDate(issueDate);
        issue.setStatus("POSTED");
        issue.setTotalCostAmount(BigDecimal.ZERO);
        issueMapper.insert(issue);

        BigDecimal totalCost = BigDecimal.ZERO;
        int lineNo = 0;
        for (SubcontractIssueRequest.Line line : lines) {
            BigDecimal qty = positive(line.getQuantity(), "发料数量");
            PurSubcontractComponent comp = requireComponent(line.getComponentId(), id);

            BigDecimal pending = nz(comp.getRequiredQty()).subtract(nz(comp.getIssuedQty()));
            if (pending.compareTo(qty) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "发料数量超过应发数量（物料 " + materialLabel(comp.getMaterialId()) + " 还可发 "
                                + trim(pending) + "）");
            }

            // 库存出库：拿实际成本（可能跨多个批次，成本按批分别算）
            IssueResult result = inventoryService.issueForLine(comp.getMaterialId(), sub.getWarehouseId(),
                    line.getBatchNo(), line.getSerialNos(), qty,
                    "SUBCON_OUT", BIZ_TYPE_ISSUE, issue.getId(), issue.getDocNo());
            BigDecimal cost = nz(result.getTotalCostAmount());

            PurSubcontractIssueItem item = new PurSubcontractIssueItem();
            item.setIssueId(issue.getId());
            item.setSubcontractId(id);
            item.setLineNo(++lineNo);
            item.setComponentId(comp.getId());
            item.setMaterialId(comp.getMaterialId());
            item.setBatchNo(StringUtils.hasText(line.getBatchNo()) ? line.getBatchNo() : result.batchNos());
            item.setSerialNos(line.getSerialNos());
            item.setQuantity(qty);
            item.setCostAmount(cost);
            item.setUnitCost(result.averageUnitCost());
            item.setDocNo(issue.getDocNo());
            issueItemMapper.insert(item);

            accumulateComponentIssued(comp.getId(), qty);
            accumulateItemIssued(comp.getItemId(), cost);
            totalCost = totalCost.add(cost);
        }

        issue.setTotalCostAmount(totalCost);
        FinVoucher voucher = postVoucher(BIZ_TYPE_ISSUE, issue.getId(), issue.getDocNo(), issueDate,
                "委外发料 " + issue.getDocNo(), SUBJECT_SUBCON, SUBJECT_STOCK, totalCost, "委外发料");
        if (voucher != null) {
            issue.setVoucherNo(voucher.getDocNo());
            issue.setVoucherId(voucher.getId());
        }
        issueMapper.updateById(issue);
        SubcontractView view = buildView(requireSub(id));
        // 本次发料单号显式回填：issues 列表是倒序，调用方拿「最后一条」会取到最旧的一张
        view.setLastIssueNo(issue.getDocNo());
        return view;
    }

    /**
     * 委外发料单明细（M124）：头 + 行级成本。
     *
     * <p>为什么需要它：MES 发料时只能拿到整单合计（M119 契约），要按行落成本必须知道
     * 每行的 {@code cost_amount}——这一列 ERP 发料过账时就写好了，之前只是没开放。
     * 现在按单号取，MES 不用分摊、没有尾差。</p>
     */
    public List<SubcontractIssueView> listIssues(Long subcontractId) {
        List<PurSubcontractIssue> heads = issueMapper.selectList(new LambdaQueryWrapper<PurSubcontractIssue>()
                .eq(PurSubcontractIssue::getSubcontractId, subcontractId)
                .orderByAsc(PurSubcontractIssue::getIssueDate)
                .orderByAsc(PurSubcontractIssue::getId));
        return assembleIssues(heads);
    }

    /** 按发料单号查明细（M124）：MES 回填时手里只有「自己那张单」，按对方单号查更直接 */
    public List<SubcontractIssueView> listIssuesByExternalNo(List<String> externalNos) {
        if (externalNos == null || externalNos.isEmpty()) {
            return new ArrayList<>();
        }
        List<PurSubcontractIssue> heads = issueMapper.selectList(new LambdaQueryWrapper<PurSubcontractIssue>()
                .in(PurSubcontractIssue::getExternalNo, externalNos)
                .orderByAsc(PurSubcontractIssue::getId));
        return assembleIssues(heads);
    }

    private List<SubcontractIssueView> assembleIssues(List<PurSubcontractIssue> heads) {
        List<SubcontractIssueView> out = new ArrayList<>();
        if (heads.isEmpty()) {
            return out;
        }
        Map<Long, PurSubcontractIssue> byId = heads.stream()
                .collect(Collectors.toMap(PurSubcontractIssue::getId, h -> h, (a, b) -> a, LinkedHashMap::new));
        List<PurSubcontractIssueItem> lines = issueItemMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractIssueItem>()
                        .in(PurSubcontractIssueItem::getIssueId, byId.keySet())
                        .orderByAsc(PurSubcontractIssueItem::getLineNo));
        Map<Long, BaseMaterial> materials = materialMap(
                lines.stream().map(PurSubcontractIssueItem::getMaterialId).toList(), List.of());
        Map<Long, List<PurSubcontractIssueItem>> linesByIssue = lines.stream()
                .collect(Collectors.groupingBy(PurSubcontractIssueItem::getIssueId));

        for (PurSubcontractIssue head : heads) {
            SubcontractIssueView iv = new SubcontractIssueView();
            iv.setId(head.getId());
            iv.setDocNo(head.getDocNo());
            iv.setExternalNo(head.getExternalNo());
            iv.setIssueDate(head.getIssueDate());
            iv.setStatus(head.getStatus());
            iv.setTotalCostAmount(nz(head.getTotalCostAmount()));
            iv.setVoucherNo(head.getVoucherNo());
            for (PurSubcontractIssueItem line : linesByIssue.getOrDefault(head.getId(), List.of())) {
                SubcontractIssueView.Line lv = new SubcontractIssueView.Line();
                lv.setLineNo(line.getLineNo());
                lv.setComponentId(line.getComponentId());
                lv.setMaterialId(line.getMaterialId());
                BaseMaterial m = materials.get(line.getMaterialId());
                if (m != null) {
                    lv.setMaterialCode(m.getCode());
                }
                lv.setQuantity(nz(line.getQuantity()));
                lv.setCostAmount(nz(line.getCostAmount()));
                lv.setUnitCost(nz(line.getUnitCost()));
                lv.setBatchNo(line.getBatchNo());
                iv.getLines().add(lv);
            }
            out.add(iv);
        }
        return out;
    }

    // ------------------------------------------------------------------ 退料

    @Transactional
    public SubcontractView returnComponents(Long id, SubcontractReturnRequest req) {
        PurSubcontract sub = requireApproved(id);
        List<SubcontractReturnRequest.Line> lines = req.getLines() == null ? List.of() : req.getLines();
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退料明细不能为空");
        }
        LocalDate returnDate = req.getReturnDate() != null ? req.getReturnDate() : LocalDate.now();

        PurSubcontractReturn ret = new PurSubcontractReturn();
        ret.setDocNo(nextReturnDocNo());
        ret.setSubcontractId(id);
        ret.setReturnDate(returnDate);
        ret.setStatus("POSTED");
        ret.setTotalCostAmount(BigDecimal.ZERO);
        returnMapper.insert(ret);

        BigDecimal totalCost = BigDecimal.ZERO;
        int lineNo = 0;
        for (SubcontractReturnRequest.Line line : lines) {
            BigDecimal qty = positive(line.getQuantity(), "退料数量");
            PurSubcontractComponent comp = requireComponent(line.getComponentId(), id);
            PurSubcontractItem parent = itemMapper.selectById(comp.getItemId());

            BigDecimal consumed = consumedQty(comp, parent);
            BigDecimal returnable = nz(comp.getIssuedQty()).subtract(nz(comp.getReturnedQty())).subtract(consumed);
            if (returnable.signum() < 0) {
                returnable = BigDecimal.ZERO;
            }
            if (returnable.compareTo(qty) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退料数量超过可退数量（物料 " + materialLabel(comp.getMaterialId()) + " 可退 "
                                + trim(returnable) + "）");
            }

            BigDecimal unitCost = componentUnitCost(comp.getId());
            BigDecimal cost = unitCost.multiply(qty).setScale(4, RoundingMode.HALF_UP);

            // 退回仓库：按原发料加权单位成本入库，批次沿用原批次（不指定则回到 DEFAULT）
            inventoryService.increase(comp.getMaterialId(), sub.getWarehouseId(), line.getBatchNo(), qty, unitCost,
                    "SUBCON_RET", BIZ_TYPE_RETURN, ret.getId(), ret.getDocNo());

            PurSubcontractReturnItem item = new PurSubcontractReturnItem();
            item.setReturnId(ret.getId());
            item.setSubcontractId(id);
            item.setLineNo(++lineNo);
            item.setComponentId(comp.getId());
            item.setMaterialId(comp.getMaterialId());
            item.setBatchNo(line.getBatchNo());
            item.setQuantity(qty);
            item.setCostAmount(cost);
            item.setUnitCost(unitCost);
            item.setDocNo(ret.getDocNo());
            returnItemMapper.insert(item);

            accumulateComponentReturned(comp.getId(), qty);
            reduceItemIssued(comp.getItemId(), cost);
            totalCost = totalCost.add(cost);
        }

        ret.setTotalCostAmount(totalCost);
        FinVoucher voucher = postVoucher(BIZ_TYPE_RETURN, ret.getId(), ret.getDocNo(), returnDate,
                "委外退料 " + ret.getDocNo(), SUBJECT_STOCK, SUBJECT_SUBCON, totalCost, "委外退料");
        if (voucher != null) {
            ret.setVoucherNo(voucher.getDocNo());
            ret.setVoucherId(voucher.getId());
        }
        returnMapper.updateById(ret);
        SubcontractView view = buildView(requireSub(id));
        // M121：returns 是倒序，调用方按「最后一条」会拿到最旧的一张，必须显式回填本次单号
        view.setLastReturnNo(ret.getDocNo());
        return view;
    }

    // ------------------------------------------------------------------ 收货

    @Transactional
    public SubcontractView receive(Long id, SubcontractReceiptRequest req) {
        PurSubcontract sub = requireApproved(id);
        List<SubcontractReceiptRequest.Line> lines = req.getLines() == null ? List.of() : req.getLines();
        if (lines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收货明细不能为空");
        }
        if (lines.size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一次最多收 " + MAX_LINES + " 行");
        }
        LocalDate receiptDate = req.getReceiptDate() != null ? req.getReceiptDate() : LocalDate.now();

        PurSubcontractReceipt receipt = new PurSubcontractReceipt();
        receipt.setDocNo(nextReceiptDocNo());
        receipt.setSubcontractId(id);
        receipt.setReceiptDate(receiptDate);
        receipt.setStatus("POSTED");
        receipt.setComponentCostAmount(BigDecimal.ZERO);
        receipt.setProcessingAmount(BigDecimal.ZERO);
        receipt.setTotalAmount(BigDecimal.ZERO);
        receiptMapper.insert(receipt);

        BigDecimal componentTotal = BigDecimal.ZERO;
        BigDecimal processingTotal = BigDecimal.ZERO;
        BigDecimal processingNetTotal = BigDecimal.ZERO;
        BigDecimal processingTaxTotal = BigDecimal.ZERO;
        int lineNo = 0;
        for (SubcontractReceiptRequest.Line line : lines) {
            BigDecimal qty = positive(line.getQuantity(), "收货数量");
            PurSubcontractItem parent = requireItem(line.getItemId(), id);

            BigDecimal ordered = nz(parent.getQuantity());
            BigDecimal already = nz(parent.getReceivedQty());
            BigDecimal pending = ordered.subtract(already);
            if (pending.compareTo(qty) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "收货数量超过订单数量（物料 " + materialLabel(parent.getMaterialId()) + " 还可收 "
                                + trim(pending) + "）");
            }

            BigDecimal issued = nz(parent.getIssuedComponentAmount());
            BigDecimal returned = nz(parent.getReturnedComponentAmount());
            BigDecimal transferred = nz(parent.getReceivedComponentAmount());
            // 1408 还能转出多少（退货已经把料钱退出去了，这里只认净余额，不能超转）
            BigDecimal remainingComponent = issued.subtract(transferred);
            // 分摊基数：按订单数量应摊的总料钱——已退料也是这批成品该摊的料钱，只是退出去过
            BigDecimal allocatedBase = issued.add(returned);
            boolean lastReceipt = already.add(qty).compareTo(ordered) == 0;
            BigDecimal componentCost;
            if (lastReceipt) {
                // 最后一次收货吸收尾差：料钱全摊到收回来的成品上（正常损耗自然进成本）
                componentCost = remainingComponent;
            } else if (ordered.signum() > 0) {
                componentCost = allocatedBase.multiply(qty).divide(ordered, 4, RoundingMode.HALF_UP);
            } else {
                componentCost = BigDecimal.ZERO;
            }
            if (componentCost.compareTo(remainingComponent) > 0) {
                componentCost = remainingComponent;
            }
            if (componentCost.signum() < 0) {
                componentCost = BigDecimal.ZERO;
            }

            BigDecimal processing = qty.multiply(nz(parent.getUnitPrice())).setScale(4, RoundingMode.HALF_UP);
            // 价税分离（M144）：只有加工费涉税（供应商就加工劳务开票），按<b>成品物料</b>税率价内拆；
            // 组件成本是我方发出去的料钱，不涉税。必须在算 unitCost 之前拆——成品入库成本也要用净额（判据 8）。
            BigDecimal taxRate = com.yichen.common.util.TaxSplit.rateOf(taxRateOf(parent.getMaterialId()));
            com.yichen.common.util.TaxSplit.Split procSplit =
                    com.yichen.common.util.TaxSplit.of(processing, taxRate);
            BigDecimal unitCost = componentCost.add(procSplit.net()).divide(qty, 4, RoundingMode.HALF_UP);

            // 成品入库：成本自带料钱（不能只写加工费，否则出库结转 COGS 会漏）
            String bucket = inventoryService.increaseForLine(parent.getMaterialId(), sub.getWarehouseId(),
                    line.getBatchNo(), line.getSerialNos(), qty, unitCost,
                    "SUBCON_IN", BIZ_TYPE_RECEIPT, receipt.getId(), receipt.getDocNo(), null, null);

            PurSubcontractReceiptItem item = new PurSubcontractReceiptItem();
            item.setReceiptId(receipt.getId());
            item.setSubcontractId(id);
            item.setLineNo(++lineNo);
            item.setItemId(parent.getId());
            item.setMaterialId(parent.getMaterialId());
            item.setBatchNo(org.springframework.util.StringUtils.hasText(line.getSerialNos()) ? bucket : line.getBatchNo());
            item.setSerialNos(line.getSerialNos());
            item.setQuantity(qty);
            item.setComponentCostAmount(componentCost);
            item.setProcessingAmount(processing);
            item.setUnitCost(unitCost);
            // 行 net = 组件 + 加工费净额，net + tax = 组件 + 加工费（拆分见上方 procSplit）
            item.setTaxRate(taxRate);
            // 价税模式（M146 D7）：委外收货**固定价内**——没有订单行可继承，且加工费报价
            // 在国内惯例谈的是含税价，所以一期不开开关，落库值显式写成 INCLUSIVE 以便后续翻开关时能区分。
            item.setTaxMode(com.yichen.common.util.TaxMode.INCLUSIVE);
            item.setNetAmount(componentCost.add(procSplit.net()));
            item.setTaxAmount(procSplit.tax());
            item.setDocNo(receipt.getDocNo());
            receiptItemMapper.insert(item);

            accumulateItemReceived(parent.getId(), qty, componentCost);
            componentTotal = componentTotal.add(componentCost);
            processingTotal = processingTotal.add(processing);
            processingNetTotal = processingNetTotal.add(procSplit.net());
            processingTaxTotal = processingTaxTotal.add(procSplit.tax());
        }

        receipt.setComponentCostAmount(componentTotal);
        receipt.setProcessingAmount(processingTotal);
        receipt.setTotalAmount(componentTotal.add(processingTotal));

        // 凭证（M144 价税分离）：借 1405（组件 + 加工费净额）/ 借 2221-01（加工费进项税）/
        // 贷 1408（组件）/ 贷 2202（加工费含税）；金额为 0 的分录不加行（坑 35）
        List<VoucherPostRequest.Line> voucherLines = new ArrayList<>();
        if (receipt.getTotalAmount().signum() > 0) {
            BigDecimal stockDebit = componentTotal.add(processingNetTotal);
            if (stockDebit.signum() > 0) {
                voucherLines.add(voucherLine(SUBJECT_STOCK, "委外收货-" + receipt.getDocNo(), stockDebit, null));
            }
            if (processingTaxTotal.signum() > 0) {
                voucherLines.add(voucherLine("2221-01", "委外加工费进项税-" + receipt.getDocNo(),
                        processingTaxTotal, null));
            }
            if (componentTotal.signum() > 0) {
                voucherLines.add(voucherLine(SUBJECT_SUBCON, "委外收货组件-" + receipt.getDocNo(),
                        null, componentTotal));
            }
            if (processingTotal.signum() > 0) {
                voucherLines.add(voucherLine(SUBJECT_AP, "委外加工费-" + receipt.getDocNo(),
                        null, processingTotal));
            }
            FinVoucher voucher = doPost(BIZ_TYPE_RECEIPT, receipt.getId(), receipt.getDocNo(), receiptDate,
                    "委外收货自动记账：" + receipt.getDocNo(), voucherLines);
            if (voucher != null) {
                receipt.setVoucherNo(voucher.getDocNo());
                receipt.setVoucherId(voucher.getId());
            }
        }

        // 应付只对加工费生成：料钱是我方的东西，不欠供应商（加工费为 0 时不生成，坑 60）
        if (processingTotal.signum() > 0) {
            ArapCreateRequest arap = new ArapCreateRequest();
            arap.setPartnerId(sub.getSupplierId());
            arap.setBizType(ARAP_BIZ_RECEIPT);
            arap.setBizId(receipt.getId());
            arap.setBizNo(receipt.getDocNo());
            arap.setAmount(processingTotal);
            // 价税拆分只落库做分析（M144）：应付余额/结算/账龄仍用含税 amount
            arap.setNetAmount(processingNetTotal);
            arap.setTaxAmount(processingTaxTotal);
            arap.setBizDate(receiptDate);
            // 到期日 = 收货日 + 供应商账期（M62 补齐 M60 的漏项，口径与采购入库 M38 一致）
            arap.setDueDate(receiptDate.plusDays(paymentTerms.creditDays(sub.getSupplierId())));
            arap.setRemark("委外加工费 " + sub.getDocNo());
            FinPayable payable = arapService.ensurePayable(arap);
            receipt.setPayableId(payable.getId());
        }
        receiptMapper.updateById(receipt);
        SubcontractView view = buildView(requireSub(id));
        // 本次收货单号显式回填：receipts 列表倒序，取末条会拿到最旧的一张（与 lastIssueNo 同因）
        view.setLastReceiptNo(receipt.getDocNo());
        return view;
    }

    // ------------------------------------------------------------------ 视图

    private SubcontractView buildView(PurSubcontract sub) {
        SubcontractView view = new SubcontractView();
        view.setId(sub.getId());
        view.setDocNo(sub.getDocNo());
        view.setSupplierId(sub.getSupplierId());
        view.setWarehouseId(sub.getWarehouseId());
        view.setSubcontractDate(sub.getSubcontractDate());
        view.setStatus(sub.getStatus());
        view.setTotalProcessingAmount(nz(sub.getTotalProcessingAmount()));
        view.setRejectReason(sub.getRejectReason());
        view.setRemark(sub.getRemark());
        view.setAuditorId(sub.getAuditorId());
        view.setAuditTime(sub.getAuditTime());
        view.setExternalNo(sub.getExternalNo());
        view.setSourceType(sub.getSourceType());
        view.setSourceRef(sub.getSourceRef());
        view.setSupplierName(supplierName(sub.getSupplierId()));
        view.setWarehouseName(warehouseName(sub.getWarehouseId()));

        List<PurSubcontractItem> items = itemMapper.selectList(new LambdaQueryWrapper<PurSubcontractItem>()
                .eq(PurSubcontractItem::getSubcontractId, sub.getId())
                .orderByAsc(PurSubcontractItem::getLineNo));
        List<PurSubcontractComponent> components = componentMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractComponent>()
                        .eq(PurSubcontractComponent::getSubcontractId, sub.getId())
                        .orderByAsc(PurSubcontractComponent::getLineNo));

        Map<Long, BaseMaterial> materials = materialMap(items.stream().map(PurSubcontractItem::getMaterialId).toList(),
                components.stream().map(PurSubcontractComponent::getMaterialId).toList());

        List<PurSubcontractIssueItem> issueItems = issueItemMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractIssueItem>()
                        .eq(PurSubcontractIssueItem::getSubcontractId, sub.getId()));
        Map<Long, BigDecimal> issuedCostByComponent = new HashMap<>();
        for (PurSubcontractIssueItem it : issueItems) {
            issuedCostByComponent.merge(it.getComponentId(), nz(it.getCostAmount()), BigDecimal::add);
        }

        Map<Long, List<PurSubcontractComponent>> componentsByItem = components.stream()
                .collect(Collectors.groupingBy(PurSubcontractComponent::getItemId));

        BigDecimal orderedQty = BigDecimal.ZERO;
        BigDecimal receivedQty = BigDecimal.ZERO;
        BigDecimal issuedAmount = BigDecimal.ZERO;
        BigDecimal receivedComponentTotal = BigDecimal.ZERO;
        for (PurSubcontractItem item : items) {
            SubcontractItemView iv = new SubcontractItemView();
            iv.setId(item.getId());
            iv.setLineNo(item.getLineNo());
            iv.setMaterialId(item.getMaterialId());
            BaseMaterial m = materials.get(item.getMaterialId());
            if (m != null) {
                iv.setMaterialCode(m.getCode());
                iv.setMaterialName(m.getName());
            }
            iv.setQuantity(nz(item.getQuantity()));
            iv.setUnitPrice(nz(item.getUnitPrice()));
            iv.setReceivedQty(nz(item.getReceivedQty()));
            iv.setPendingQty(nz(item.getQuantity()).subtract(nz(item.getReceivedQty())).max(BigDecimal.ZERO));
            iv.setIssuedComponentAmount(nz(item.getIssuedComponentAmount()));
            iv.setReceivedComponentAmount(nz(item.getReceivedComponentAmount()));
            orderedQty = orderedQty.add(nz(item.getQuantity()));
            receivedQty = receivedQty.add(nz(item.getReceivedQty()));

            for (PurSubcontractComponent comp : componentsByItem.getOrDefault(item.getId(), List.of())) {
                SubcontractComponentView cv = new SubcontractComponentView();
                cv.setId(comp.getId());
                cv.setItemId(comp.getItemId());
                cv.setLineNo(comp.getLineNo());
                cv.setMaterialId(comp.getMaterialId());
                BaseMaterial cm = materials.get(comp.getMaterialId());
                if (cm != null) {
                    cv.setMaterialCode(cm.getCode());
                    cv.setMaterialName(cm.getName());
                }
                cv.setQtyPerUnit(nz(comp.getQtyPerUnit()));
                cv.setRequiredQty(nz(comp.getRequiredQty()));
                cv.setIssuedQty(nz(comp.getIssuedQty()));
                cv.setReturnedQty(nz(comp.getReturnedQty()));
                cv.setPendingQty(nz(comp.getRequiredQty()).subtract(nz(comp.getIssuedQty())).max(BigDecimal.ZERO));
                BigDecimal consumed = consumedQty(comp, item);
                BigDecimal returnable = nz(comp.getIssuedQty()).subtract(nz(comp.getReturnedQty())).subtract(consumed);
                cv.setReturnableQty(returnable.max(BigDecimal.ZERO));
                cv.setIssuedAmount(issuedCostByComponent.getOrDefault(comp.getId(), BigDecimal.ZERO));
                issuedAmount = issuedAmount.add(cv.getIssuedAmount());
                receivedComponentTotal = receivedComponentTotal.add(nz(item.getReceivedComponentAmount()));
                iv.getComponents().add(cv);
            }
            view.getItems().add(iv);
        }

        view.setIssues(issueDocs(sub.getId(), materials));
        view.setReceipts(receiptDocs(sub.getId(), materials));
        view.setReturns(returnDocs(sub.getId(), materials));

        // 加工费三个数（M62）：收货单金额含转出的料钱，只有 processing_amount 是加工费
        List<PurSubcontractReceipt> receipts = receiptMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractReceipt>()
                        .eq(PurSubcontractReceipt::getSubcontractId, sub.getId()));
        BigDecimal accruedProcessing = receipts.stream()
                .map(r -> nz(r.getProcessingAmount())).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<Long> payableIds = receipts.stream().map(PurSubcontractReceipt::getPayableId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, FinPayable> payableById = arapService.payablesByIds(payableIds).stream()
                .collect(Collectors.toMap(FinPayable::getId, p -> p, (a, b) -> a));
        BigDecimal settledProcessing = arapService.settledMap("PAY", payableIds, LocalDate.now())
                .values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal invoicedProcessing = arapService.invoicedMap(payableIds, LocalDate.now())
                .values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal returnedAmount = view.getReturns().stream().map(SubcontractDocView::getAmount)
                .map(SubcontractService::nz).reduce(BigDecimal.ZERO, BigDecimal::add);

        view.setOrderedQty(orderedQty);
        view.setReceivedQty(receivedQty);
        view.setIssuedAmount(issuedAmount);
        // 还在供应商处的料 = 已发料金额 − 已随收货转出的组件成本 − 已退料金额（1408 的应有余额）
        view.setOutsideMaterialAmount(issuedAmount.subtract(receivedComponentTotal).subtract(returnedAmount)
                .max(BigDecimal.ZERO));
        view.setAccruedProcessingAmount(accruedProcessing);
        view.setSettledProcessingAmount(settledProcessing);
        // 未付为负是脏数据（体检抓），页面不抹平——抹平会让「已付超过应计」永远看不见
        view.setUnpaidProcessingAmount(accruedProcessing.subtract(settledProcessing));
        // 票与款是两条线（M63 D6）：已开票 ≠ 已付，两个都按流水重放，都不读当前值
        view.setInvoicedProcessingAmount(invoicedProcessing);
        view.setUninvoicedProcessingAmount(accruedProcessing.subtract(invoicedProcessing));
        view.setEarliestDueDate(receipts.stream()
                .map(r -> payableById.get(r.getPayableId()))
                .filter(Objects::nonNull)
                .map(FinPayable::getDueDate).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null));
        LocalDate earliestDue = view.getEarliestDueDate();
        view.setOverdueDays(earliestDue == null || view.getUnpaidProcessingAmount().signum() <= 0 ? null
                : (int) java.time.temporal.ChronoUnit.DAYS.between(earliestDue, LocalDate.now()));
        view.setPayableNos(payableIds.stream().map(payableById::get).filter(Objects::nonNull)
                .map(FinPayable::getDocNo).limit(3).collect(Collectors.joining("、")));

        boolean approved = STATUS_APPROVED.equals(sub.getStatus());
        view.setCanEdit(editable(sub));
        view.setCanSubmit(editable(sub));
        view.setCanAudit(STATUS_SUBMITTED.equals(sub.getStatus()));
        view.setCanIssue(approved);
        view.setCanReceive(approved);
        view.setCanClose(approved);
        view.setCloseNotice(closeNotice(view));
        return view;
    }

    /** 关单提示：未收完成品 + 还在供应商处的料（不拦关单，只提示财务处理） */
    private String closeNotice(SubcontractView view) {
        if (!STATUS_APPROVED.equals(view.getStatus())) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        BigDecimal pendingQty = view.getOrderedQty().subtract(view.getReceivedQty());
        if (pendingQty.signum() > 0) {
            parts.add("还有 " + trim(pendingQty) + " 件未收回");
        }
        if (view.getOutsideMaterialAmount().signum() > 0) {
            parts.add("还有 ¥" + view.getOutsideMaterialAmount().setScale(2, RoundingMode.HALF_UP).toPlainString()
                    + " 的料在供应商处（关单后需手工处理）");
        }
        return parts.isEmpty() ? null : String.join("；", parts);
    }

    private List<SubcontractDocView> issueDocs(Long subcontractId, Map<Long, BaseMaterial> materials) {
        List<PurSubcontractIssue> heads = issueMapper.selectList(new LambdaQueryWrapper<PurSubcontractIssue>()
                .eq(PurSubcontractIssue::getSubcontractId, subcontractId)
                .orderByDesc(PurSubcontractIssue::getIssueDate)
                .orderByDesc(PurSubcontractIssue::getId));
        if (heads.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, PurSubcontractIssue> byId = heads.stream()
                .collect(Collectors.toMap(PurSubcontractIssue::getId, h -> h, (a, b) -> a, LinkedHashMap::new));
        List<PurSubcontractIssueItem> lines = issueItemMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractIssueItem>()
                        .in(PurSubcontractIssueItem::getIssueId, byId.keySet())
                        .orderByAsc(PurSubcontractIssueItem::getLineNo));
        List<SubcontractDocView> out = new ArrayList<>();
        for (PurSubcontractIssue head : heads) {
            SubcontractDocView doc = new SubcontractDocView();
            doc.setId(head.getId());
            doc.setDocType(SubcontractDocView.TYPE_ISSUE);
            doc.setDocNo(head.getDocNo());
            doc.setBizDate(head.getIssueDate());
            doc.setAmount(nz(head.getTotalCostAmount()));
            doc.setVoucherNo(head.getVoucherNo());
            for (PurSubcontractIssueItem line : lines) {
                if (!Objects.equals(line.getIssueId(), head.getId())) {
                    continue;
                }
                doc.getLines().add(line(line.getMaterialId(), line.getBatchNo(), line.getQuantity(),
                        line.getCostAmount(), line.getUnitCost(), materials));
            }
            out.add(doc);
        }
        return out;
    }

    private List<SubcontractDocView> receiptDocs(Long subcontractId, Map<Long, BaseMaterial> materials) {
        List<PurSubcontractReceipt> heads = receiptMapper.selectList(new LambdaQueryWrapper<PurSubcontractReceipt>()
                .eq(PurSubcontractReceipt::getSubcontractId, subcontractId)
                .orderByDesc(PurSubcontractReceipt::getReceiptDate)
                .orderByDesc(PurSubcontractReceipt::getId));
        if (heads.isEmpty()) {
            return new ArrayList<>();
        }
        List<Long> ids = heads.stream().map(PurSubcontractReceipt::getId).toList();
        List<PurSubcontractReceiptItem> lines = receiptItemMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractReceiptItem>()
                        .in(PurSubcontractReceiptItem::getReceiptId, ids)
                        .orderByAsc(PurSubcontractReceiptItem::getLineNo));
        List<SubcontractDocView> out = new ArrayList<>();
        for (PurSubcontractReceipt head : heads) {
            SubcontractDocView doc = new SubcontractDocView();
            doc.setId(head.getId());
            doc.setDocType(SubcontractDocView.TYPE_RECEIPT);
            doc.setDocNo(head.getDocNo());
            doc.setBizDate(head.getReceiptDate());
            doc.setAmount(nz(head.getTotalAmount()));
            doc.setVoucherNo(head.getVoucherNo());
            // M120：料钱/加工费拆分给开放接口回执用（MES 要展示，不重算）
            doc.setComponentCostAmount(nz(head.getComponentCostAmount()));
            doc.setProcessingAmount(nz(head.getProcessingAmount()));
            for (PurSubcontractReceiptItem line : lines) {
                if (!Objects.equals(line.getReceiptId(), head.getId())) {
                    continue;
                }
                doc.getLines().add(line(line.getMaterialId(), line.getBatchNo(), line.getQuantity(),
                        nz(line.getComponentCostAmount()).add(nz(line.getProcessingAmount())), line.getUnitCost(),
                        materials));
            }
            out.add(doc);
        }
        return out;
    }

    private List<SubcontractDocView> returnDocs(Long subcontractId, Map<Long, BaseMaterial> materials) {
        List<PurSubcontractReturn> heads = returnMapper.selectList(new LambdaQueryWrapper<PurSubcontractReturn>()
                .eq(PurSubcontractReturn::getSubcontractId, subcontractId)
                .orderByDesc(PurSubcontractReturn::getReturnDate)
                .orderByDesc(PurSubcontractReturn::getId));
        if (heads.isEmpty()) {
            return new ArrayList<>();
        }
        List<Long> ids = heads.stream().map(PurSubcontractReturn::getId).toList();
        List<PurSubcontractReturnItem> lines = returnItemMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractReturnItem>()
                        .in(PurSubcontractReturnItem::getReturnId, ids)
                        .orderByAsc(PurSubcontractReturnItem::getLineNo));
        List<SubcontractDocView> out = new ArrayList<>();
        for (PurSubcontractReturn head : heads) {
            SubcontractDocView doc = new SubcontractDocView();
            doc.setId(head.getId());
            doc.setDocType(SubcontractDocView.TYPE_RETURN);
            doc.setDocNo(head.getDocNo());
            doc.setBizDate(head.getReturnDate());
            doc.setAmount(nz(head.getTotalCostAmount()));
            doc.setVoucherNo(head.getVoucherNo());
            for (PurSubcontractReturnItem line : lines) {
                if (!Objects.equals(line.getReturnId(), head.getId())) {
                    continue;
                }
                doc.getLines().add(line(line.getMaterialId(), line.getBatchNo(), line.getQuantity(),
                        line.getCostAmount(), line.getUnitCost(), materials));
            }
            out.add(doc);
        }
        return out;
    }

    private SubcontractDocView.Line line(Long materialId, String batchNo, BigDecimal qty, BigDecimal amount,
                                        BigDecimal unitCost, Map<Long, BaseMaterial> materials) {
        SubcontractDocView.Line l = new SubcontractDocView.Line();
        BaseMaterial m = materials.get(materialId);
        if (m != null) {
            l.setMaterialCode(m.getCode());
            l.setMaterialName(m.getName());
        }
        // M121：开放层要按行回写成本（MES 的 M21-B 成本台账按领料行记账），必须有物料 id
        l.setMaterialId(materialId);
        l.setBatchNo(batchNo);
        l.setQuantity(nz(qty));
        l.setAmount(nz(amount));
        l.setUnitCost(nz(unitCost));
        return l;
    }

    // ------------------------------------------------------------------ 内部

    private void validate(SubcontractSaveRequest req) {
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不能为空且必须存在");
        }
        // M138 准入：委外单也是「向该供应商采购」，开放接口建单同样走这里
        supplierService.requirePurchasable(req.getSupplierId());
        if (req.getWarehouseId() == null || warehouseMapper.selectById(req.getWarehouseId()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不能为空且必须存在");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外单至少要有一行成品");
        }
        if (req.getItems().size() > MAX_ITEMS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一张单最多 " + MAX_ITEMS + " 行成品");
        }
        Set<Long> seen = new LinkedHashSet<>();
        for (SubcontractSaveRequest.Item item : req.getItems()) {
            if (item.getMaterialId() == null || materialMapper.selectById(item.getMaterialId()) == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "成品物料不存在");
            }
            if (!seen.add(item.getMaterialId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "同一成品物料不能重复出现多行");
            }
            if (item.getQuantity() == null || item.getQuantity().signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "成品数量必须大于 0");
            }
            if (item.getUnitPrice() != null && item.getUnitPrice().signum() < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "加工费单价不能为负");
            }
            Set<Long> comps = new LinkedHashSet<>();
            for (SubcontractSaveRequest.Component c : item.getComponents() == null ? List.<SubcontractSaveRequest.Component>of() : item.getComponents()) {
                if (c.getMaterialId() == null || materialMapper.selectById(c.getMaterialId()) == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "组件物料不存在");
                }
                if (!comps.add(c.getMaterialId())) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "同一成品行下的组件物料不能重复");
                }
                if (c.getQtyPerUnit() == null || c.getQtyPerUnit().signum() <= 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "组件单位用量必须大于 0");
                }
            }
        }
    }

    private void applyHead(PurSubcontract sub, SubcontractSaveRequest req) {
        sub.setSupplierId(req.getSupplierId());
        sub.setWarehouseId(req.getWarehouseId());
        sub.setSubcontractDate(req.getSubcontractDate() != null ? req.getSubcontractDate() : LocalDate.now());
        // 全量替换时必须显式 set，remark 改空不能靠 updateById（坑 61）
        sub.setRemark(req.getRemark());
        sub.setExternalNo(req.getExternalNo());
        sub.setSourceType(req.getSourceType());
        sub.setSourceRef(req.getSourceRef());
        BigDecimal total = BigDecimal.ZERO;
        for (SubcontractSaveRequest.Item item : req.getItems()) {
            total = total.add(nz(item.getQuantity()).multiply(nz(item.getUnitPrice())));
        }
        sub.setTotalProcessingAmount(total.setScale(4, RoundingMode.HALF_UP));
    }

    private void saveItems(PurSubcontract sub, SubcontractSaveRequest req) {
        int lineNo = 0;
        int compNo = 0;
        for (SubcontractSaveRequest.Item reqItem : req.getItems()) {
            PurSubcontractItem item = new PurSubcontractItem();
            item.setSubcontractId(sub.getId());
            item.setDocNo(sub.getDocNo());
            item.setLineNo(++lineNo);
            item.setMaterialId(reqItem.getMaterialId());
            item.setQuantity(reqItem.getQuantity());
            item.setUnitPrice(nz(reqItem.getUnitPrice()));
            item.setReceivedQty(BigDecimal.ZERO);
            item.setIssuedComponentAmount(BigDecimal.ZERO);
            item.setReceivedComponentAmount(BigDecimal.ZERO);
            item.setRemark(reqItem.getRemark());
            itemMapper.insert(item);

            for (SubcontractSaveRequest.Component reqComp : reqItem.getComponents() == null
                    ? List.<SubcontractSaveRequest.Component>of() : reqItem.getComponents()) {
                PurSubcontractComponent comp = new PurSubcontractComponent();
                comp.setItemId(item.getId());
                comp.setSubcontractId(sub.getId());
                comp.setDocNo(sub.getDocNo());
                comp.setLineNo(++compNo);
                comp.setMaterialId(reqComp.getMaterialId());
                comp.setQtyPerUnit(reqComp.getQtyPerUnit());
                comp.setRequiredQty(reqComp.getQtyPerUnit().multiply(nz(item.getQuantity()))
                        .setScale(4, RoundingMode.HALF_UP));
                comp.setIssuedQty(BigDecimal.ZERO);
                comp.setReturnedQty(BigDecimal.ZERO);
                comp.setRemark(reqComp.getRemark());
                componentMapper.insert(comp);
            }
        }
    }

    private PurSubcontract requireSub(Long id) {
        PurSubcontract sub = subcontractMapper.selectById(id);
        if (sub == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "委外加工单不存在");
        }
        return sub;
    }

    private PurSubcontract requireApproved(Long id) {
        PurSubcontract sub = requireSub(id);
        if (!STATUS_APPROVED.equals(sub.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有已批准的委外单才能发料/收货/退料（当前 " + sub.getStatus() + "）");
        }
        return sub;
    }

    private PurSubcontractComponent requireComponent(Long componentId, Long subcontractId) {
        if (componentId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "组件行 ID 不能为空");
        }
        PurSubcontractComponent comp = componentMapper.selectById(componentId);
        if (comp == null || !Objects.equals(comp.getSubcontractId(), subcontractId)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "组件行不属于这张委外单");
        }
        return comp;
    }

    private PurSubcontractItem requireItem(Long itemId, Long subcontractId) {
        if (itemId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "成品行 ID 不能为空");
        }
        PurSubcontractItem item = itemMapper.selectById(itemId);
        if (item == null || !Objects.equals(item.getSubcontractId(), subcontractId)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "成品行不属于这张委外单");
        }
        return item;
    }

    private boolean editable(PurSubcontract sub) {
        return STATUS_DRAFT.equals(sub.getStatus()) || STATUS_REJECTED.equals(sub.getStatus());
    }

    /** 已耗用量 = 已发量 × 成品行已收货量 ÷ 订单数量（按数量比例，与收货转成本同口径） */
    private BigDecimal consumedQty(PurSubcontractComponent comp, PurSubcontractItem item) {
        BigDecimal issued = nz(comp.getIssuedQty());
        if (item == null || nz(item.getQuantity()).signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal consumed = issued.multiply(nz(item.getReceivedQty()))
                .divide(item.getQuantity(), 4, RoundingMode.HALF_UP);
        if (consumed.compareTo(issued) > 0) {
            return issued;
        }
        return consumed;
    }

    /** 组件的加权单位成本：该组件所有发料行的 Σ金额 ÷ Σ数量 */
    private BigDecimal componentUnitCost(Long componentId) {
        List<PurSubcontractIssueItem> lines = issueItemMapper.selectList(
                new LambdaQueryWrapper<PurSubcontractIssueItem>()
                        .eq(PurSubcontractIssueItem::getComponentId, componentId));
        BigDecimal qty = BigDecimal.ZERO;
        BigDecimal amount = BigDecimal.ZERO;
        for (PurSubcontractIssueItem line : lines) {
            qty = qty.add(nz(line.getQuantity()));
            amount = amount.add(nz(line.getCostAmount()));
        }
        if (qty.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return amount.divide(qty, 4, RoundingMode.HALF_UP);
    }

    private void accumulateComponentIssued(Long componentId, BigDecimal qty) {
        int rows = componentMapper.update(null, new LambdaUpdateWrapper<PurSubcontractComponent>()
                .eq(PurSubcontractComponent::getId, componentId)
                .apply("COALESCE(issued_qty, 0) + {0} <= required_qty", qty)
                .setSql("issued_qty = COALESCE(issued_qty, 0) + " + qty.toPlainString())
                .set(PurSubcontractComponent::getUpdatedTime, LocalDateTime.now()));
        if (rows == 0) {
            // 并发：另一个人刚发过料，累计会超应发（唯一索引挡不住，坑 52）
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "委外单已被他人修改，请刷新后重试");
        }
    }

    private void accumulateComponentReturned(Long componentId, BigDecimal qty) {
        componentMapper.update(null, new LambdaUpdateWrapper<PurSubcontractComponent>()
                .eq(PurSubcontractComponent::getId, componentId)
                .setSql("returned_qty = COALESCE(returned_qty, 0) + " + qty.toPlainString())
                .set(PurSubcontractComponent::getUpdatedTime, LocalDateTime.now()));
    }

    private void accumulateItemIssued(Long itemId, BigDecimal amount) {
        itemMapper.update(null, new LambdaUpdateWrapper<PurSubcontractItem>()
                .eq(PurSubcontractItem::getId, itemId)
                .setSql("issued_component_amount = COALESCE(issued_component_amount, 0) + " + amount.toPlainString())
                .set(PurSubcontractItem::getUpdatedTime, LocalDateTime.now()));
    }

    /**
     * 退料要减少「可供收货转出的料钱」（否则转出额会超过 1408 实际余额），
     * 同时把这笔金额累计到 returned_component_amount——收货摊料钱的分母是订单数量，
     * 只用净额摊会让「退 2 件后收 4 件」只摊 4/6，剩下的永久挂 1408（M121 真机实测）。
     */
    private void reduceItemIssued(Long itemId, BigDecimal amount) {
        itemMapper.update(null, new LambdaUpdateWrapper<PurSubcontractItem>()
                .eq(PurSubcontractItem::getId, itemId)
                .setSql("issued_component_amount = GREATEST(COALESCE(issued_component_amount, 0) - "
                        + amount.toPlainString() + ", 0)"
                        + ", returned_component_amount = COALESCE(returned_component_amount, 0) + "
                        + amount.toPlainString())
                .set(PurSubcontractItem::getUpdatedTime, LocalDateTime.now()));
    }

    private void accumulateItemReceived(Long itemId, BigDecimal qty, BigDecimal componentCost) {
        int rows = itemMapper.update(null, new LambdaUpdateWrapper<PurSubcontractItem>()
                .eq(PurSubcontractItem::getId, itemId)
                .apply("COALESCE(received_qty, 0) + {0} <= quantity", qty)
                .setSql("received_qty = COALESCE(received_qty, 0) + " + qty.toPlainString()
                        + ", received_component_amount = COALESCE(received_component_amount, 0) + "
                        + componentCost.toPlainString())
                .set(PurSubcontractItem::getUpdatedTime, LocalDateTime.now()));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "委外单已被他人修改，请刷新后重试");
        }
    }

    private FinVoucher postVoucher(String bizType, Long bizId, String bizNo, LocalDate date,
                                   String remark, String debitSubject, String creditSubject,
                                   BigDecimal amount, String summaryPrefix) {
        if (amount == null || amount.signum() <= 0) {
            return null;
        }
        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        lines.add(voucherLine(debitSubject, summaryPrefix + "-" + bizNo, amount, null));
        lines.add(voucherLine(creditSubject, summaryPrefix + "-" + bizNo, null, amount));
        return doPost(bizType, bizId, bizNo, date, remark, lines);
    }

    private FinVoucher doPost(String bizType, Long bizId, String bizNo, LocalDate date,
                              String remark, List<VoucherPostRequest.Line> lines) {
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(bizId);
        req.setBizNo(bizNo);
        req.setVoucherDate(date);
        req.setRemark(remark);
        req.setLines(lines);
        return financeService.post(req);
    }

    /**
     * 物料默认税率（M144）：未维护 / 物料已删 → 0（不征税）。
     * <p>委外加工费按成品物料税率拆——成品是供应商要交付的东西，发票也是按它开的（实现期口径，见设计 D13）。
     */
    private BigDecimal taxRateOf(Long materialId) {
        if (materialId == null) return BigDecimal.ZERO;
        com.yichen.base.entity.BaseMaterial material = materialMapper.selectById(materialId);
        return material == null ? BigDecimal.ZERO
                : com.yichen.common.util.TaxSplit.rateOf(material.getTaxRate());
    }

    private VoucherPostRequest.Line voucherLine(String subject, String summary, BigDecimal debit,
                                                BigDecimal credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSubjectCode(subject);
        line.setSummary(summary);
        line.setDebitAmount(debit);
        line.setCreditAmount(credit);
        return line;
    }

    private String nextDocNo() {
        String prefix = "SC" + period();
        return nextDocNoOf(prefix, subcontractMapper.selectMaxDocNoIncludeDeleted(prefix));
    }

    private String nextIssueDocNo() {
        String prefix = "SCL" + period();
        return nextDocNoOf(prefix, issueMapper.selectMaxDocNoIncludeDeleted(prefix));
    }

    private String nextReceiptDocNo() {
        String prefix = "SCR" + period();
        return nextDocNoOf(prefix, receiptMapper.selectMaxDocNoIncludeDeleted(prefix));
    }

    private String nextReturnDocNo() {
        String prefix = "SCT" + period();
        return nextDocNoOf(prefix, returnMapper.selectMaxDocNoIncludeDeleted(prefix));
    }

    /** 期间段自带结尾连字符（202612-），单号前缀不要再补一次，否则会出现 SCL202612--001（坑 60 副） */
    private static String period() {
        return LocalDate.now().format(MONTH_FMT) + "-";
    }

    /**
     * 取号：只认「前缀后面的纯数字」。
     * <p>不能直接 parseInt 就算成功——历史脏号（如 {@code SCL202612--01}）在 prefix 之后是 {@code -01}，
     * 它<b>是</b>合法整数（−1），会让序列变成 0、生成 {@code -000}，之后每一张都撞唯一索引。
     */
    private static String nextDocNoOf(String prefix, String maxDocNo) {
        int seq = 1;
        if (maxDocNo != null && maxDocNo.length() > prefix.length()) {
            String suffix = maxDocNo.substring(prefix.length());
            if (!suffix.isEmpty() && suffix.chars().allMatch(Character::isDigit)) {
                try {
                    seq = Integer.parseInt(suffix) + 1;
                } catch (NumberFormatException ignored) {
                    // 位数过长按 1 开始，交给唯一索引兜底
                }
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private void fillHeadNames(List<PurSubcontract> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> supplierIds = records.stream().map(PurSubcontract::getSupplierId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> suppliers = supplierIds.isEmpty() ? Map.of()
                : supplierMapper.selectBatchIds(supplierIds).stream()
                        .collect(Collectors.toMap(BaseSupplier::getId, BaseSupplier::getName, (a, b) -> a));
        List<Long> warehouseIds = records.stream().map(PurSubcontract::getWarehouseId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> warehouses = warehouseIds.isEmpty() ? Map.of()
                : warehouseMapper.selectBatchIds(warehouseIds).stream()
                        .collect(Collectors.toMap(BaseWarehouse::getId, BaseWarehouse::getName, (a, b) -> a));
        for (PurSubcontract r : records) {
            r.setSupplierName(suppliers.get(r.getSupplierId()));
            r.setWarehouseName(warehouses.get(r.getWarehouseId()));
        }
    }

    /** 列表只给「首行成品 编码 名称 × 数量」，多行时带「等 N 项」——宽表放不下（坑 43/59） */
    private void fillItemSummaries(List<PurSubcontract> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> ids = records.stream().map(PurSubcontract::getId).toList();
        List<PurSubcontractItem> items = itemMapper.selectList(new LambdaQueryWrapper<PurSubcontractItem>()
                .in(PurSubcontractItem::getSubcontractId, ids)
                .orderByAsc(PurSubcontractItem::getLineNo));
        Map<Long, List<PurSubcontractItem>> bySub = items.stream()
                .collect(Collectors.groupingBy(PurSubcontractItem::getSubcontractId));
        Map<Long, BaseMaterial> materials = materialMap(
                items.stream().map(PurSubcontractItem::getMaterialId).toList(), List.of());
        for (PurSubcontract r : records) {
            List<PurSubcontractItem> list = bySub.getOrDefault(r.getId(), List.of());
            if (list.isEmpty()) {
                r.setItemSummary(null);
                continue;
            }
            PurSubcontractItem first = list.get(0);
            BaseMaterial m = materials.get(first.getMaterialId());
            String label = m == null ? String.valueOf(first.getMaterialId()) : m.getCode() + " " + m.getName();
            String summary = label + " × " + trim(nz(first.getQuantity()));
            if (list.size() > 1) {
                summary = summary + " 等 " + list.size() + " 项";
            }
            r.setItemSummary(summary);
        }
    }

    private Map<Long, BaseMaterial> materialMap(List<Long> first, List<Long> second) {
        Set<Long> ids = new LinkedHashSet<>();
        first.forEach(id -> {
            if (id != null) {
                ids.add(id);
            }
        });
        second.forEach(id -> {
            if (id != null) {
                ids.add(id);
            }
        });
        if (ids.isEmpty()) {
            return Map.of();
        }
        return materialMapper.selectBatchIds(ids).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, m -> m, (a, b) -> a));
    }

    private String supplierName(Long id) {
        if (id == null) {
            return null;
        }
        BaseSupplier s = supplierMapper.selectById(id);
        return s == null ? null : s.getName();
    }

    private String warehouseName(Long id) {
        if (id == null) {
            return null;
        }
        BaseWarehouse w = warehouseMapper.selectById(id);
        return w == null ? null : w.getName();
    }

    private String materialLabel(Long materialId) {
        BaseMaterial m = materialId == null ? null : materialMapper.selectById(materialId);
        return m == null ? String.valueOf(materialId) : m.getCode() + " " + m.getName();
    }

    private Long currentUserId() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof Long userId) {
            return userId;
        }
        return null;
    }

    private static BigDecimal positive(BigDecimal value, String label) {
        if (value == null || value.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, label + "必须大于 0");
        }
        return value;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String trim(BigDecimal v) {
        return nz(v).stripTrailingZeros().toPlainString();
    }
}
