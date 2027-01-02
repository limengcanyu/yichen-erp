package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.dto.ArapAdjustSource;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.dto.BatchOutflow;
import com.yichen.base.service.SerialService;
import com.yichen.common.util.SerialNos;
import com.yichen.inventory.service.InventoryService;
import com.yichen.sales.dto.SalesReturnCreateRequest;
import com.yichen.sales.dto.SalesReturnResponse;
import com.yichen.sales.dto.SalesReturnableLineView;
import com.yichen.sales.entity.SalesDelivery;
import com.yichen.sales.entity.SalesDeliveryItem;
import com.yichen.sales.entity.SalesReturn;
import com.yichen.sales.entity.SalesReturnItem;
import com.yichen.sales.mapper.SalesDeliveryItemMapper;
import com.yichen.sales.mapper.SalesDeliveryMapper;
import com.yichen.sales.mapper.SalesReturnItemMapper;
import com.yichen.sales.mapper.SalesReturnMapper;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 销售退货单（M44）：引用原出库行、按原售价冲应收、按原成本回冲存货。
 *
 * <p>五件事（少一件账就不平）：① 库存回收入库（流水 {@code SALE_RET}，按原出库成本、按原批分摊）
 * ② 回写出库行 {@code returned_qty}（<b>不回减</b>订单行 {@code delivered_qty}，口径 ③）
 * ③ 冲减原出库单的应收（{@link ArapService#reduceReceivable}）④ 四行凭证（收入回冲 + 成本回冲，
 * 两组借贷各自平衡）⑤ 置 APPROVED。</p>
 *
 * <p>口径见 docs/sales-return-design.md §5。</p>
 */
@Service
@RequiredArgsConstructor
public class SalesReturnService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 退货原因白名单（不做可配置字典，与 M43 一致） */
    private static final Set<String> REASONS = Set.of(
            "QUALITY", "WRONG_ITEM", "OVER_DELIVERY", "PRICE", "OTHER");

    private static final String BIZ = ApprovalBizType.SALES_RETURN;

    private static final String SUBJECT_STOCK = "1405";
    private static final String SUBJECT_COGS = "6401";
    private static final String SUBJECT_INCOME = "6001";
    private static final String SUBJECT_AR = "1122";
    /** 销项税额明细科目（M145，V108 已建）：2221 保留为父级、不直接记账 */
    private static final String SUBJECT_OUTPUT_TAX = "2221-02";

    /** 来源单据类型：库存流水与应收都挂在原出库单上 */
    private static final String SRC_BIZ_TYPE = "SALES_DELIVERY";

    private final SalesReturnMapper returnMapper;
    private final SalesReturnItemMapper returnItemMapper;
    private final SalesDeliveryMapper deliveryMapper;
    private final SalesDeliveryItemMapper deliveryItemMapper;
    private final BaseCustomerMapper customerMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final BaseMaterialMapper materialMapper;
    private final InventoryService inventoryService;
    private final SerialService serialService;
    private final FinanceService financeService;
    private final ArapService arapService;
    private final ApprovalEngine approvalEngine;

    // ------------------------------------------------------------------ 查询

    public IPage<SalesReturn> page(long pageNum, long pageSize, String keyword, String status,
                                   Long customerId) {
        LambdaQueryWrapper<SalesReturn> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(SalesReturn::getDocNo, keyword)
                    .or().like(SalesReturn::getDeliveryDocNo, keyword));
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(SalesReturn::getStatus, status);
        }
        if (customerId != null) {
            wrapper.eq(SalesReturn::getCustomerId, customerId);
        }
        wrapper.orderByDesc(SalesReturn::getCreatedTime);
        IPage<SalesReturn> page = returnMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillNames(page.getRecords());
        return page;
    }

    public SalesReturnResponse detail(Long id) {
        SalesReturn ret = requireReturn(id);
        List<SalesReturnItem> items = itemsOf(id);
        fillItemNames(items);
        fillNames(List.of(ret));
        return SalesReturnResponse.of(ret, items);
    }

    /**
     * 可退出库行：指定出库单的明细行里 {@code quantity − returned_qty > 0} 的那些。
     *
     * <p>只回「出库单已审核」的行——未审核的出库单还没扣库存，退它没有业务意义。</p>
     */
    public List<SalesReturnableLineView> returnableLines(Long deliveryId, String keyword) {
        if (deliveryId == null) {
            return List.of();
        }
        SalesDelivery delivery = deliveryMapper.selectById(deliveryId);
        if (delivery == null || !"APPROVED".equals(delivery.getStatus())) {
            return List.of();
        }
        List<SalesDeliveryItem> candidates = deliveryItemMapper.selectList(
                new LambdaQueryWrapper<SalesDeliveryItem>()
                        .eq(SalesDeliveryItem::getDeliveryId, deliveryId)
                        .apply("quantity - COALESCE(returned_qty, 0) > 0")
                        .orderByAsc(SalesDeliveryItem::getId));
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<Long> materialIds = candidates.stream().map(SalesDeliveryItem::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, BaseMaterial> materialById = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                        .collect(Collectors.toMap(BaseMaterial::getId, m -> m, (a, b) -> a));

        String kw = StringUtils.hasText(keyword) ? keyword.trim().toLowerCase() : null;
        List<SalesReturnableLineView> views = new ArrayList<>();
        for (SalesDeliveryItem item : candidates) {
            BaseMaterial material = materialById.get(item.getMaterialId());
            if (material == null) {
                continue;
            }
            if (kw != null) {
                boolean hit = (material.getCode() != null && material.getCode().toLowerCase().contains(kw))
                        || (material.getName() != null && material.getName().toLowerCase().contains(kw));
                if (!hit) {
                    continue;
                }
            }
            BigDecimal outbound = nz(item.getQuantity());
            BigDecimal returned = nz(item.getReturnedQty());
            SalesReturnableLineView v = new SalesReturnableLineView();
            v.setDeliveryItemId(item.getId());
            v.setDeliveryId(delivery.getId());
            v.setDeliveryDocNo(delivery.getDocNo());
            v.setCustomerId(delivery.getCustomerId());
            v.setWarehouseId(delivery.getWarehouseId());
            v.setOrderItemId(item.getOrderItemId());
            v.setMaterialId(item.getMaterialId());
            v.setMaterialCode(material.getCode());
            v.setMaterialName(material.getName());
            v.setBatchNo(item.getBatchNo());
            v.setOutboundQty(outbound);
            v.setReturnedQty(returned);
            v.setReturnableQty(outbound.subtract(returned));
            v.setPrice(item.getPrice());
            views.add(v);
        }
        return views;
    }

    // ------------------------------------------------------------------ 建单

    @Transactional
    public SalesReturn create(SalesReturnCreateRequest req) {
        if (req.getDeliveryId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源销售出库单不能为空");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货明细不能为空");
        }
        SalesDelivery delivery = deliveryMapper.selectById(req.getDeliveryId());
        if (delivery == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "来源销售出库单不存在");
        }
        if (!"APPROVED".equals(delivery.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只能对已审核的销售出库单退货（出库单 " + delivery.getDocNo() + " 当前状态 "
                            + delivery.getStatus() + "）");
        }
        // 客户与仓库必须与来源出库单一致：跨客户/跨仓退货会冲错应收行、退错仓（设计 §5①）
        if (req.getCustomerId() != null && !req.getCustomerId().equals(delivery.getCustomerId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "出库单 " + delivery.getDocNo() + " 不属于该客户，退货必须按客户拆单");
        }
        if (req.getWarehouseId() != null && !req.getWarehouseId().equals(delivery.getWarehouseId())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "出库单 " + delivery.getDocNo() + " 的出库仓与退回仓不一致，跨仓请先调拨回原仓");
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(delivery.getWarehouseId());
        if (warehouse == null || !"ENABLED".equals(warehouse.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退回仓库不存在或已停用");
        }
        if (StringUtils.hasText(req.getReturnReason()) && !REASONS.contains(req.getReturnReason())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货原因不在允许范围内");
        }

        SalesReturn ret = new SalesReturn();
        ret.setCustomerId(delivery.getCustomerId());
        ret.setWarehouseId(delivery.getWarehouseId());
        ret.setDeliveryId(delivery.getId());
        ret.setDeliveryDocNo(delivery.getDocNo());
        ret.setReturnDate(req.getReturnDate() != null ? req.getReturnDate() : LocalDate.now());
        ret.setReturnReason(StringUtils.hasText(req.getReturnReason()) ? req.getReturnReason() : "OTHER");
        ret.setRemark(req.getRemark());
        ret.setStatus("DRAFT");
        ret.setDocNo(generateDocNo());
        ret.setTotalQty(BigDecimal.ZERO);
        ret.setTotalAmount(BigDecimal.ZERO);
        ret.setTotalCost(BigDecimal.ZERO);
        returnMapper.insert(ret);

        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        Set<Long> seen = new java.util.HashSet<>();
        for (SalesReturnCreateRequest.Item reqItem : req.getItems()) {
            if (reqItem.getDeliveryItemId() == null || reqItem.getQuantity() == null
                    || reqItem.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "退货明细的来源出库行和数量必须有效");
            }
            if (!seen.add(reqItem.getDeliveryItemId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "同一张退货单里不能重复出现同一条出库行，请合并数量");
            }
            SalesDeliveryItem src = deliveryItemMapper.selectById(reqItem.getDeliveryItemId());
            if (src == null || !delivery.getId().equals(src.getDeliveryId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "来源出库行不存在或不属于该出库单");
            }
            BigDecimal returnable = nz(src.getQuantity()).subtract(nz(src.getReturnedQty()));
            if (returnable.compareTo(reqItem.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退货数量超过可退数量（出库单 " + delivery.getDocNo() + " 可退 "
                                + returnable.stripTrailingZeros().toPlainString() + "）");
            }

            SalesReturnItem item = new SalesReturnItem();
            item.setReturnId(ret.getId());
            item.setDeliveryItemId(src.getId());
            item.setDeliveryId(src.getDeliveryId());
            item.setOrderItemId(src.getOrderItemId());
            item.setMaterialId(src.getMaterialId());
            item.setBatchNo(src.getBatchNo());
            item.setSerialNos(reqItem.getSerialNos());
            item.setQuantity(reqItem.getQuantity());
            // 原出库售价：服务端强制取，前端传什么都不看（设计 §5①）
            item.setPrice(nz(src.getPrice()));
            BigDecimal entryAmount = reqItem.getQuantity().multiply(nz(src.getPrice()))
                    .setScale(4, RoundingMode.HALF_UP);
            // 税率继承来源出库行快照（M145 D6）：不重新取物料当前值（物料改税率不该让退货税额漂移），
            // amount 仍是含税合计；金额口径同样继承来源出库行（M146），价外行 price 是净价
            BigDecimal rate = com.yichen.common.util.TaxSplit.rateOf(src.getTaxRate());
            String mode = com.yichen.common.util.TaxMode.normalize(src.getTaxMode());
            boolean exclusive = com.yichen.common.util.TaxMode.isExclusive(mode);
            com.yichen.common.util.TaxSplit.Split returnSplit = exclusive
                    ? com.yichen.common.util.TaxSplit.ofExclusive(entryAmount, rate)
                    : com.yichen.common.util.TaxSplit.of(entryAmount, rate);
            item.setAmount(exclusive ? returnSplit.net().add(returnSplit.tax()) : entryAmount);
            item.setTaxRate(rate);
            item.setTaxMode(mode);
            item.setNetAmount(returnSplit.net());
            item.setTaxAmount(returnSplit.tax());
            item.setUnitCost(BigDecimal.ZERO);
            item.setCostAmount(BigDecimal.ZERO);
            item.setRowStatus("NORMAL");
            item.setRemark(reqItem.getRemark());
            returnItemMapper.insert(item);

            totalQty = totalQty.add(item.getQuantity());
            totalAmount = totalAmount.add(item.getAmount());
        }
        ret.setTotalQty(totalQty);
        ret.setTotalAmount(totalAmount);
        returnMapper.updateById(ret);
        return ret;
    }

    // ------------------------------------------------------------------ 审批

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     * 与 M43 采购退货同款（M30），没配规则时仍是点一次就过账。
     */
    @Transactional
    public void approve(Long id) {
        SalesReturn ret = requireReturn(id);
        if ("SUBMITTED".equals(ret.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!"DRAFT".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的退货单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, ret.getDocNo(), nz(ret.getTotalAmount()),
                ApprovalBizType.SOURCE_MANUAL)) {
            markApproved(id);
            return;
        }
        ret.setStatus("SUBMITTED");
        returnMapper.updateById(ret);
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
    public void markRejected(Long id, String comment) {
        SalesReturn ret = requireReturn(id);
        if (!"SUBMITTED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的退货单才能驳回");
        }
        ret.setStatus("REJECTED");
        ret.setRejectReason(comment);
        ret.setAuditorId(currentUserId());
        ret.setAuditTime(LocalDateTime.now());
        returnMapper.updateById(ret);
    }

    /**
     * 过账退货：DRAFT/SUBMITTED → APPROVED。
     *
     * <p>顺序：重新校验可退（先审先得）→ 按原批回收入库 + 回写出库行已退量 → 冲原出库单应收
     * → 四行凭证 → 置状态。任何一步抛异常整单回滚（关账 30004 也走这条路径）。</p>
     */
    @Transactional
    public void markApproved(Long id) {
        SalesReturn ret = requireReturn(id);
        if (!"DRAFT".equals(ret.getStatus()) && !"SUBMITTED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的退货单才能审核");
        }
        List<SalesReturnItem> items = itemsOf(id);
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货单没有明细");
        }
        SalesDelivery delivery = deliveryMapper.selectById(ret.getDeliveryId());
        if (delivery == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "来源销售出库单不存在");
        }
        if (!"APPROVED".equals(delivery.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只能对已审核的销售出库单退货（出库单 " + delivery.getDocNo() + " 当前状态 "
                            + delivery.getStatus() + "）");
        }

        // 1) 审核时再校验一次可退：多张草稿同时排队时先审先得，防止累计超退（入库/出库超量同款）
        for (SalesReturnItem item : items) {
            SalesDeliveryItem src = deliveryItemMapper.selectById(item.getDeliveryItemId());
            if (src == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "来源出库行不存在");
            }
            BigDecimal returnable = nz(src.getQuantity()).subtract(nz(src.getReturnedQty()));
            if (returnable.compareTo(item.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退货数量超过可退数量（出库单 " + delivery.getDocNo() + " 可退 "
                                + returnable.stripTrailingZeros().toPlainString() + "）");
            }
        }

        // 2) 库存回收入库（按原批摊、按原出库成本入账）+ 回写出库行已退量
        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        BigDecimal totalCost = BigDecimal.ZERO;
        // M145：冲减应收时净额/税额必须一起减（坑 265），所以先按行汇总
        BigDecimal totalNet = BigDecimal.ZERO;
        BigDecimal totalTax = BigDecimal.ZERO;
        for (SalesReturnItem item : items) {
            SalesDeliveryItem src = deliveryItemMapper.selectById(item.getDeliveryItemId());
            BigDecimal itemCost = resolveItemCost(src, item, delivery);
            item.setCostAmount(itemCost);
            item.setUnitCost(item.getQuantity().signum() > 0
                    ? itemCost.divide(item.getQuantity(), 4, RoundingMode.HALF_UP) : BigDecimal.ZERO);
            returnItemMapper.updateById(item);

            restoreStockByOriginalBatches(item, delivery, itemCost, ret.getDocNo());

            BigDecimal qty = item.getQuantity().setScale(4, RoundingMode.HALF_UP);
            // 只增字段，用数据库侧累加，避免读改写丢失并发更新（坑 16 的反面：这里的 null 语义是 0）
            deliveryItemMapper.update(null, new LambdaUpdateWrapper<SalesDeliveryItem>()
                    .eq(SalesDeliveryItem::getId, item.getDeliveryItemId())
                    .setSql("returned_qty = COALESCE(returned_qty, 0) + " + qty.toPlainString())
                    .set(SalesDeliveryItem::getUpdatedTime, LocalDateTime.now()));

            totalQty = totalQty.add(item.getQuantity());
            totalAmount = totalAmount.add(nz(item.getAmount()));
            totalCost = totalCost.add(itemCost);
            // 历史行（V109 之前）net/tax 为 NULL → ofRow 兜底成「税 0、净额 = 合计」
            com.yichen.common.util.TaxSplit.Split returnSplit = com.yichen.common.util.TaxSplit.ofRow(
                    nz(item.getAmount()), item.getNetAmount(), item.getTaxAmount());
            totalNet = totalNet.add(returnSplit.net());
            totalTax = totalTax.add(returnSplit.tax());
        }

        // 3) 冲减原出库单的应收（应收行粒度是出库单，一张退货单只挂一张出库单）
        //    净额/税额一起减：只减含税合计会让 net + tax ≠ amount，关账检查立刻报红（M144 坑 265）
        if (totalAmount.signum() > 0) {
            arapService.reduceReceivable(SRC_BIZ_TYPE, delivery.getId(), totalAmount,
                    totalNet, totalTax,
                    "销售退货 " + ret.getDocNo() + " 冲减 "
                            + totalAmount.stripTrailingZeros().toPlainString(),
                    // M83：把退货单（id/单号/业务日期）一并带下去，财务侧才能记进 fin_arap_adjust
                    new ArapAdjustSource("SALES_RETURN", ret.getId(), ret.getDocNo(), ret.getReturnDate()));
        }

        // 4) 凭证四行：两组借贷各自平衡。只出「借 1405 / 贷 1122」会让毛利永久虚增（设计 §5⑥）
        if (totalCost.signum() > 0 || totalAmount.signum() > 0) {
            String summary = "销售退货-" + ret.getDocNo();
            List<VoucherPostRequest.Line> lines = new ArrayList<>();
            // 成本回冲：借 1405 / 贷 6401
            if (totalCost.signum() > 0) {
                VoucherPostRequest.Line stock = new VoucherPostRequest.Line();
                stock.setSubjectCode(SUBJECT_STOCK);
                stock.setSummary(summary);
                stock.setDebitAmount(totalCost);
                lines.add(stock);
                VoucherPostRequest.Line cogs = new VoucherPostRequest.Line();
                cogs.setSubjectCode(SUBJECT_COGS);
                cogs.setSummary(summary);
                cogs.setCreditAmount(totalCost);
                lines.add(cogs);
            }
            // 收入回冲（M145 D6）：借 6001 净额 / 借 2221-02 销项税 / 贷 1122 含税合计
            // 历史行 net/tax 为 NULL 时按「税 0、净额 = 合计」兜底，等价于 M145 之前的两行
            if (totalAmount.signum() > 0) {
                com.yichen.common.util.TaxSplit.Split reverse =
                        com.yichen.common.util.TaxSplit.ofRow(totalAmount, totalNet, totalTax);
                if (reverse.net().signum() > 0) {
                    VoucherPostRequest.Line income = new VoucherPostRequest.Line();
                    income.setSubjectCode(SUBJECT_INCOME);
                    income.setSummary(summary);
                    income.setDebitAmount(reverse.net());
                    lines.add(income);
                }
                if (reverse.hasTax()) {
                    VoucherPostRequest.Line outputTax = new VoucherPostRequest.Line();
                    outputTax.setSubjectCode(SUBJECT_OUTPUT_TAX);
                    outputTax.setSummary("销售退货冲销项税-" + ret.getDocNo());
                    outputTax.setDebitAmount(reverse.tax());
                    lines.add(outputTax);
                }
                VoucherPostRequest.Line ar = new VoucherPostRequest.Line();
                ar.setSubjectCode(SUBJECT_AR);
                ar.setSummary(summary);
                ar.setCreditAmount(totalAmount);
                lines.add(ar);
            }
            VoucherPostRequest voucherReq = new VoucherPostRequest();
            voucherReq.setBizType("SALES_RETURN");
            voucherReq.setBizId(ret.getId());
            voucherReq.setBizNo(ret.getDocNo());
            voucherReq.setVoucherDate(ret.getReturnDate());
            voucherReq.setRemark("销售退货自动记账：" + ret.getDocNo());
            voucherReq.setLines(lines);
            financeService.post(voucherReq);
        }

        // 5) 置状态
        ret.setStatus("APPROVED");
        ret.setTotalQty(totalQty);
        ret.setTotalAmount(totalAmount);
        ret.setTotalCost(totalCost);
        ret.setAuditorId(currentUserId());
        ret.setAuditTime(LocalDateTime.now());
        returnMapper.updateById(ret);
    }

    /**
     * 作废（CLOSED）：已审核的退货单不再执行，但<b>不回滚</b>已发生的库存/应收/凭证（坑 18）。
     *
     * <p>真要撤销请做一张反向业务（重新出库或手工修正），不要指望状态位把账改回去。</p>
     */
    @Transactional
    public void close(Long id) {
        SalesReturn ret = requireReturn(id);
        if ("CLOSED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该退货单已作废，请勿重复操作");
        }
        if (!"APPROVED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已审核的退货单才能作废");
        }
        ret.setStatus("CLOSED");
        returnMapper.updateById(ret);
    }

    @Transactional
    public void deleteReturn(Long id) {
        SalesReturn ret = requireReturn(id);
        if (!"DRAFT".equals(ret.getStatus()) && !"REJECTED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿或已驳回的退货单才能删除；已审核的退货请做作废或反向出库");
        }
        returnMapper.deleteById(id);
        returnItemMapper.delete(new LambdaQueryWrapper<SalesReturnItem>()
                .eq(SalesReturnItem::getReturnId, id));
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 本次退货行应回冲的成本金额（设计 §5⑤）。
     *
     * <p>优先取 {@code sales_delivery_item.cost_amount}（M44 起出库审核时回写）；
     * 历史出库行为 NULL 时按库存流水兜底（同一出库单同一物料的成本合计），仍查不到按 0 记
     * ——退货不能因为查不到历史成本就卡死，但要在行备注留痕。</p>
     */
    private BigDecimal resolveItemCost(SalesDeliveryItem src, SalesReturnItem item, SalesDelivery delivery) {
        BigDecimal outboundQty = nz(src.getQuantity());
        if (outboundQty.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal lineCost = src.getCostAmount();
        List<BatchOutflow> batches = null;
        if (lineCost == null) {
            batches = inventoryService.outboundBatches(SRC_BIZ_TYPE, delivery.getId(), item.getMaterialId());
            lineCost = batches.stream().map(b -> nz(b.getCostAmount()))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            if (lineCost.signum() == 0) {
                item.setRemark(appendRemark(item.getRemark(), "历史出库查不到成本，按 0 记"));
            }
            // 兜底算过一次就落库，避免下次再兜（只写 cost_amount，不动 returned_qty）
            final BigDecimal filled = lineCost;
            deliveryItemMapper.update(null, new LambdaUpdateWrapper<SalesDeliveryItem>()
                    .eq(SalesDeliveryItem::getId, src.getId())
                    .set(SalesDeliveryItem::getCostAmount, filled)
                    .set(SalesDeliveryItem::getUpdatedTime, LocalDateTime.now()));
        }
        return lineCost.multiply(item.getQuantity())
                .divide(outboundQty, 4, RoundingMode.HALF_UP);
    }

    /**
     * 把退货数量按「原出库流水」的批次与数量比例摊回原批次（设计 §5⑤-a）。
     *
     * <p>{@code sales_delivery_item.batch_no} 跨批时是拼接串（{@code A,B}），直接拿来入库会造出
     * 一个不存在的批次号，FIFO 与批次追溯都会断。所以按批摊：数量比例摊、金额按批单位成本，
     * 尾差统一给最后一批（保证 Σ数量 = 退货数量、Σ金额 = 该行回冲成本）。</p>
     */
    private void restoreStockByOriginalBatches(SalesReturnItem item, SalesDelivery delivery, BigDecimal itemCost,
                                               String businessNo) {
        String bizType = "SALES_RETURN";
        Long bizId = item.getReturnId();
        String bizNo = businessNo;

        // 序列号物料（M65）：一件一桶，退回必须指明具体序列号，逐号放回同名桶（不做比例摊分）
        if (serialService.isSerialManaged(item.getMaterialId())) {
            List<String> serialNos = SerialNos.parse(item.getSerialNos());
            if (serialNos.isEmpty()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "物料按序列号管理，退货必须逐件指定序列号");
            }
            if (item.getQuantity() != null
                    && item.getQuantity().compareTo(java.math.BigDecimal.valueOf(serialNos.size())) != 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退货数量 " + item.getQuantity().stripTrailingZeros().toPlainString()
                                + " 与序列号个数 " + serialNos.size() + " 不一致");
            }
            java.math.BigDecimal unitCost = item.getQuantity().signum() > 0
                    ? itemCost.divide(item.getQuantity(), 4, RoundingMode.HALF_UP) : java.math.BigDecimal.ZERO;
            for (String serialNo : serialNos) {
                inventoryService.increase(item.getMaterialId(), delivery.getWarehouseId(), serialNo,
                        java.math.BigDecimal.ONE, unitCost, "SALE_RET", bizType, bizId, bizNo,
                        null, null);
            }
            return;
        }

        List<BatchOutflow> batches = inventoryService.outboundBatches(SRC_BIZ_TYPE, delivery.getId(),
                item.getMaterialId());
        if (batches == null || batches.isEmpty()) {
            // 查不到原流水（历史脏数据）：退化成「按行批次整体回冲」，不能因为查不到就拒绝退货
            String batch = StringUtils.hasText(item.getBatchNo()) && !item.getBatchNo().contains(",")
                    ? item.getBatchNo() : InventoryService.BATCH_DEFAULT;
            BigDecimal unitCost = item.getQuantity().signum() > 0
                    ? itemCost.divide(item.getQuantity(), 4, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            inventoryService.increaseTx(item.getMaterialId(), delivery.getWarehouseId(), batch,
                    item.getQuantity(), unitCost, "SALE_RET", bizType, bizId, bizNo);
            return;
        }

        BigDecimal totalOut = batches.stream().map(b -> nz(b.getQuantity()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal remainingQty = item.getQuantity();
        BigDecimal remainingCost = itemCost;
        for (int i = 0; i < batches.size(); i++) {
            BatchOutflow batch = batches.get(i);
            boolean last = i == batches.size() - 1;
            BigDecimal batchQty = nz(batch.getQuantity());
            BigDecimal takeQty;
            BigDecimal takeCost;
            if (last) {
                // 尾差给最后一批：Σ摊入数量与Σ摊入成本必须与行金额严格相等
                takeQty = remainingQty;
                takeCost = remainingCost;
            } else if (totalOut.signum() > 0) {
                takeQty = item.getQuantity().multiply(batchQty)
                        .divide(totalOut, 4, RoundingMode.HALF_UP).min(remainingQty);
                BigDecimal unitCost = batchQty.signum() > 0
                        ? nz(batch.getCostAmount()).divide(batchQty, 4, RoundingMode.HALF_UP)
                        : BigDecimal.ZERO;
                takeCost = takeQty.multiply(unitCost).setScale(4, RoundingMode.HALF_UP).min(remainingCost);
            } else {
                takeQty = BigDecimal.ZERO;
                takeCost = BigDecimal.ZERO;
            }
            if (takeQty.signum() <= 0) {
                continue;
            }
            BigDecimal unitCost = takeQty.signum() > 0
                    ? takeCost.divide(takeQty, 4, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            inventoryService.increaseTx(item.getMaterialId(), delivery.getWarehouseId(),
                    StringUtils.hasText(batch.getBatchNo()) ? batch.getBatchNo() : InventoryService.BATCH_DEFAULT,
                    takeQty, unitCost, "SALE_RET", bizType, bizId, bizNo);
            remainingQty = remainingQty.subtract(takeQty);
            remainingCost = remainingCost.subtract(takeCost);
        }
        if (remainingQty.signum() > 0) {
            // 比例摊分后仍有残余（极端尾差）：按剩余数量与剩余成本整体回冲，不能让库存少回
            BigDecimal unitCost = remainingCost.divide(remainingQty, 4, RoundingMode.HALF_UP);
            inventoryService.increaseTx(item.getMaterialId(), delivery.getWarehouseId(),
                    InventoryService.BATCH_DEFAULT, remainingQty, unitCost, "SALE_RET", bizType, bizId, bizNo);
        }
    }

    private SalesReturn requireReturn(Long id) {
        SalesReturn ret = returnMapper.selectById(id);
        if (ret == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "退货单不存在");
        }
        return ret;
    }

    private List<SalesReturnItem> itemsOf(Long id) {
        return returnItemMapper.selectList(new LambdaQueryWrapper<SalesReturnItem>()
                .eq(SalesReturnItem::getReturnId, id)
                .orderByAsc(SalesReturnItem::getId));
    }

    /** 头级回填：客户名、仓库名（各一次 in，不做 N+1）；来源出库单号已在列上 */
    private void fillNames(List<SalesReturn> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> customerIds = records.stream().map(SalesReturn::getCustomerId)
                .filter(Objects::nonNull).distinct().toList();
        List<Long> warehouseIds = records.stream().map(SalesReturn::getWarehouseId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> customerName = customerIds.isEmpty() ? Map.of()
                : customerMapper.selectBatchIds(customerIds).stream()
                        .collect(Collectors.toMap(BaseCustomer::getId, BaseCustomer::getName, (a, b) -> a));
        Map<Long, String> warehouseName = warehouseIds.isEmpty() ? Map.of()
                : warehouseMapper.selectBatchIds(warehouseIds).stream()
                        .collect(Collectors.toMap(BaseWarehouse::getId, BaseWarehouse::getName, (a, b) -> a));
        for (SalesReturn r : records) {
            r.setCustomerName(customerName.get(r.getCustomerId()));
            r.setWarehouseName(warehouseName.get(r.getWarehouseId()));
        }
    }

    /** 明细回填：物料编码/名称、来源出库单号、原出库数量与已退量 */
    private void fillItemNames(List<SalesReturnItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        List<Long> materialIds = items.stream().map(SalesReturnItem::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, BaseMaterial> materialById = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                        .collect(Collectors.toMap(BaseMaterial::getId, m -> m, (a, b) -> a));
        List<Long> deliveryIds = items.stream().map(SalesReturnItem::getDeliveryId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> deliveryDocNo = deliveryIds.isEmpty() ? Map.of()
                : deliveryMapper.selectBatchIds(deliveryIds).stream()
                        .collect(Collectors.toMap(SalesDelivery::getId, SalesDelivery::getDocNo, (a, b) -> a));
        List<Long> deliveryItemIds = items.stream().map(SalesReturnItem::getDeliveryItemId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, SalesDeliveryItem> srcById = deliveryItemIds.isEmpty() ? Map.of()
                : deliveryItemMapper.selectBatchIds(deliveryItemIds).stream()
                        .collect(Collectors.toMap(SalesDeliveryItem::getId, i -> i, (a, b) -> a));

        for (SalesReturnItem item : items) {
            BaseMaterial material = materialById.get(item.getMaterialId());
            if (material != null) {
                item.setMaterialCode(material.getCode());
                item.setMaterialName(material.getName());
            }
            item.setDeliveryDocNo(deliveryDocNo.get(item.getDeliveryId()));
            SalesDeliveryItem src = srcById.get(item.getDeliveryItemId());
            if (src != null) {
                item.setOutboundQty(src.getQuantity());
                item.setReturnedQty(src.getReturnedQty());
            }
        }
    }

    private String generateDocNo() {
        String prefix = "XT" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        // 必须含已逻辑删除的单据：唯一索引 (tenant_id, doc_no) 不区分 deleted（坑 17）
        String maxDocNo = returnMapper.selectMaxDocNoIncludeDeleted(prefix);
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

    private static String appendRemark(String remark, String extra) {
        return StringUtils.hasText(remark) ? remark + "；" + extra : extra;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
