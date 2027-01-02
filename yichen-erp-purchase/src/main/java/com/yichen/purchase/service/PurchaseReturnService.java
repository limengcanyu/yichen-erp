package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.dto.ArapAdjustSource;
import com.yichen.finance.service.ArapService;
import com.yichen.finance.service.FinanceService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.purchase.dto.ReturnCreateRequest;
import com.yichen.purchase.dto.ReturnResponse;
import com.yichen.purchase.dto.ReturnableLineView;
import com.yichen.purchase.entity.PurchaseOrderItem;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.entity.PurchaseReturn;
import com.yichen.purchase.entity.PurchaseReturnItem;
import com.yichen.purchase.mapper.PurchaseOrderItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import com.yichen.purchase.mapper.PurchaseReturnItemMapper;
import com.yichen.purchase.mapper.PurchaseReturnMapper;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 采购退货单（M43）：引用原入库行、按原价原批次退货，审核时反向做入库的四件事。
 *
 * <p>四件事（少一件账就不平）：① 减库存（流水 {@code PUR_RET}，按原入库单价，走
 * {@link InventoryService#decreaseAtCost}）② 回写入库行 {@code returned_qty}
 * ③ 回减订单行 {@code received_qty}（订单状态不动）④ 出凭证（借 2202 / 贷 1405）并冲减应付。</p>
 *
 * <p>口径见 docs/purchase-return-design.md §5。</p>
 */
@Service
@RequiredArgsConstructor
public class PurchaseReturnService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** 退货原因白名单（不做可配置字典，设计 §3.2） */
    private static final Set<String> REASONS = Set.of(
            "QUALITY", "OVER_DELIVERY", "WRONG_ITEM", "PRICE", "OTHER");

    private static final String BIZ = ApprovalBizType.PURCHASE_RETURN;

    private static final String SUBJECT_STOCK = "1405";
    private static final String SUBJECT_AP = "2202";

    private final PurchaseReturnMapper returnMapper;
    private final PurchaseReturnItemMapper returnItemMapper;
    private final PurchaseReceiveMapper receiveMapper;
    private final PurchaseReceiveItemMapper receiveItemMapper;
    private final PurchaseOrderItemMapper orderItemMapper;
    private final BaseSupplierMapper supplierMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final BaseMaterialMapper materialMapper;
    private final InventoryService inventoryService;
    private final FinanceService financeService;
    private final ArapService arapService;
    private final ApprovalEngine approvalEngine;

    // ------------------------------------------------------------------ 查询

    public IPage<PurchaseReturn> page(long pageNum, long pageSize, String keyword, String status,
                                      Long supplierId) {
        LambdaQueryWrapper<PurchaseReturn> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(PurchaseReturn::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchaseReturn::getStatus, status);
        }
        if (supplierId != null) {
            wrapper.eq(PurchaseReturn::getSupplierId, supplierId);
        }
        wrapper.orderByDesc(PurchaseReturn::getCreatedTime);
        IPage<PurchaseReturn> page = returnMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillNames(page.getRecords());
        return page;
    }

    public ReturnResponse detail(Long id) {
        PurchaseReturn ret = requireReturn(id);
        List<PurchaseReturnItem> items = itemsOf(id);
        fillItemNames(items);
        fillNames(List.of(ret));
        return ReturnResponse.of(ret, items);
    }

    /**
     * 可退入库行：已审核入库单的明细行里 {@code quantity − returned_qty > 0} 的那些。
     *
     * <p>三步单表查询（入库单 → 明细 → 物料），不做 join——租户拦截器给 join 的每张表拼
     * {@code tenant_id} 会产生歧义（M29 结论）。</p>
     */
    public List<ReturnableLineView> returnableLines(Long supplierId, String keyword) {
        if (supplierId == null) {
            return List.of();
        }
        List<PurchaseReceive> receives = receiveMapper.selectList(new LambdaQueryWrapper<PurchaseReceive>()
                .eq(PurchaseReceive::getSupplierId, supplierId)
                .eq(PurchaseReceive::getStatus, "APPROVED")
                .orderByDesc(PurchaseReceive::getReceiveDate));
        if (receives.isEmpty()) {
            return List.of();
        }
        Map<Long, PurchaseReceive> receiveById = receives.stream()
                .collect(Collectors.toMap(PurchaseReceive::getId, r -> r, (a, b) -> a));

        List<PurchaseReceiveItem> candidates = new ArrayList<>();
        for (List<Long> slice : slices(new ArrayList<>(receiveById.keySet()))) {
            candidates.addAll(receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                    .in(PurchaseReceiveItem::getReceiveId, slice)
                    .apply("quantity - COALESCE(returned_qty, 0) > 0")
                    .orderByDesc(PurchaseReceiveItem::getReceiveId)));
        }
        if (candidates.isEmpty()) {
            return List.of();
        }

        List<Long> materialIds = candidates.stream().map(PurchaseReceiveItem::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, BaseMaterial> materialById = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                        .collect(Collectors.toMap(BaseMaterial::getId, m -> m, (a, b) -> a));

        String kw = StringUtils.hasText(keyword) ? keyword.trim().toLowerCase() : null;
        List<ReturnableLineView> views = new ArrayList<>();
        for (PurchaseReceiveItem item : candidates) {
            PurchaseReceive receive = receiveById.get(item.getReceiveId());
            BaseMaterial material = materialById.get(item.getMaterialId());
            if (receive == null || material == null) {
                continue;
            }
            if (kw != null) {
                boolean hit = (material.getCode() != null && material.getCode().toLowerCase().contains(kw))
                        || (material.getName() != null && material.getName().toLowerCase().contains(kw))
                        || (receive.getDocNo() != null && receive.getDocNo().toLowerCase().contains(kw));
                if (!hit) {
                    continue;
                }
            }
            BigDecimal received = nz(item.getQuantity());
            BigDecimal returned = nz(item.getReturnedQty());
            ReturnableLineView v = new ReturnableLineView();
            v.setReceiveItemId(item.getId());
            v.setReceiveId(receive.getId());
            v.setReceiveDocNo(receive.getDocNo());
            v.setSupplierId(receive.getSupplierId());
            v.setWarehouseId(receive.getWarehouseId());
            v.setMaterialId(item.getMaterialId());
            v.setMaterialCode(material.getCode());
            v.setMaterialName(material.getName());
            v.setBatchNo(item.getBatchNo());
            v.setReceivedQty(received);
            v.setReturnedQty(returned);
            v.setReturnableQty(received.subtract(returned));
            v.setPrice(item.getPrice());
            v.setTaxRate(item.getTaxRate());
            views.add(v);
        }
        return views;
    }

    // ------------------------------------------------------------------ 建单

    @Transactional
    public PurchaseReturn create(ReturnCreateRequest req) {
        if (req.getSupplierId() == null || req.getWarehouseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商和仓库不能为空");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货明细不能为空");
        }
        BaseSupplier supplier = supplierMapper.selectById(req.getSupplierId());
        if (supplier == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "供应商不存在");
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(req.getWarehouseId());
        if (warehouse == null || !"ENABLED".equals(warehouse.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在或已停用");
        }
        if (StringUtils.hasText(req.getReturnReason()) && !REASONS.contains(req.getReturnReason())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货原因不在允许范围内");
        }

        PurchaseReturn ret = new PurchaseReturn();
        ret.setSupplierId(req.getSupplierId());
        ret.setWarehouseId(req.getWarehouseId());
        ret.setReturnDate(req.getReturnDate() != null ? req.getReturnDate() : LocalDate.now());
        ret.setReturnReason(StringUtils.hasText(req.getReturnReason()) ? req.getReturnReason() : "OTHER");
        ret.setRemark(req.getRemark());
        ret.setStatus("DRAFT");
        ret.setDocNo(generateDocNo());
        returnMapper.insert(ret);

        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        Set<Long> seen = new java.util.HashSet<>();
        for (ReturnCreateRequest.Item reqItem : req.getItems()) {
            if (reqItem.getReceiveItemId() == null || reqItem.getQuantity() == null
                    || reqItem.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "退货明细的来源入库行和数量必须有效");
            }
            if (!seen.add(reqItem.getReceiveItemId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "同一张退货单里不能重复出现同一条入库行，请合并数量");
            }
            PurchaseReceiveItem src = receiveItemMapper.selectById(reqItem.getReceiveItemId());
            if (src == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "来源入库行不存在");
            }
            PurchaseReceive srcReceive = receiveMapper.selectById(src.getReceiveId());
            if (srcReceive == null || !"APPROVED".equals(srcReceive.getStatus())) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "只能对已审核的入库单退货（入库行 " + (srcReceive == null ? "?" : srcReceive.getDocNo()) + "）");
            }
            if (!req.getSupplierId().equals(srcReceive.getSupplierId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "入库单 " + srcReceive.getDocNo() + " 不属于该供应商，退货必须按供应商拆单");
            }
            if (!req.getWarehouseId().equals(srcReceive.getWarehouseId())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "入库单 " + srcReceive.getDocNo() + " 的入库仓与退货仓不一致，跨仓请先调拨回原仓");
            }
            BigDecimal returnable = nz(src.getQuantity()).subtract(nz(src.getReturnedQty()));
            if (returnable.compareTo(reqItem.getQuantity()) < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退货数量超过可退数量（入库单 " + srcReceive.getDocNo() + " 可退 "
                                + returnable.stripTrailingZeros().toPlainString() + "）");
            }

            PurchaseReturnItem item = new PurchaseReturnItem();
            item.setReturnId(ret.getId());
            item.setReceiveItemId(src.getId());
            item.setReceiveId(src.getReceiveId());
            item.setOrderItemId(src.getOrderItemId());
            item.setMaterialId(src.getMaterialId());
            // 序列号物料：行 batch_no 是一个序列号串，退货必须指明具体哪几件
            item.setBatchNo(src.getBatchNo());
            item.setSerialNos(reqItem.getSerialNos());
            item.setQuantity(reqItem.getQuantity());
            // 原入库单价：服务端强制取，前端传什么都不看（设计 §5-Q5）
            item.setPrice(nz(src.getPrice()));
            BigDecimal entryAmount = reqItem.getQuantity().multiply(nz(src.getPrice()))
                    .setScale(4, RoundingMode.HALF_UP);
            // 价税分离（M144）：税率继承**来源入库行**，绝不重取物料当前值——
            // 退货冲的是当时那笔进项税，用今天的税率去冲会把 2221-01 冲歪（设计 R5）。
            // 净额按本行退货金额重新拆，不是按比例摊入库行的 net/tax（后者会留尾差、且拆不动数量不成比例的情形）。
            // 金额口径同样继承来源入库行（M146）：价外行 price 是净价，合计由 净额 + 税额 得出
            BigDecimal rate = com.yichen.common.util.TaxSplit.rateOf(src.getTaxRate());
            String mode = com.yichen.common.util.TaxMode.normalize(src.getTaxMode());
            boolean exclusive = com.yichen.common.util.TaxMode.isExclusive(mode);
            com.yichen.common.util.TaxSplit.Split taxSplit = exclusive
                    ? com.yichen.common.util.TaxSplit.ofExclusive(entryAmount, rate)
                    : com.yichen.common.util.TaxSplit.of(entryAmount, rate);
            item.setAmount(exclusive ? taxSplit.net().add(taxSplit.tax()) : entryAmount);
            item.setTaxRate(rate);
            item.setTaxMode(mode);
            item.setNetAmount(taxSplit.net());
            item.setTaxAmount(taxSplit.tax());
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
     * 与入库单同款（M30），没配规则时仍是点一次就过账。
     */
    @Transactional
    public void approve(Long id) {
        PurchaseReturn ret = requireReturn(id);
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
        PurchaseReturn ret = requireReturn(id);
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
     * <p>顺序：重新校验可退（先审先得）→ 减库存 + 回写已退 + 回减订单行 → 按来源入库单冲应付
     * → 出凭证 → 置状态。任何一步抛异常整单回滚（关账 30004 也走这条路径）。</p>
     */
    @Transactional
    public void markApproved(Long id) {
        PurchaseReturn ret = requireReturn(id);
        if (!"DRAFT".equals(ret.getStatus()) && !"SUBMITTED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的退货单才能审核");
        }
        List<PurchaseReturnItem> items = itemsOf(id);
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货单没有明细");
        }

        // 1) 审核时再校验一次可退：多张草稿同时排队时先审先得，防止累计超退（入库超收同款）
        for (PurchaseReturnItem item : items) {
            PurchaseReceiveItem src = receiveItemMapper.selectById(item.getReceiveItemId());
            if (src == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "来源入库行不存在");
            }
            BigDecimal returnable = nz(src.getQuantity()).subtract(nz(src.getReturnedQty()));
            if (returnable.compareTo(item.getQuantity()) < 0) {
                PurchaseReceive srcReceive = receiveMapper.selectById(src.getReceiveId());
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退货数量超过可退数量（入库单 "
                                + (srcReceive == null ? "?" : srcReceive.getDocNo()) + " 可退 "
                                + returnable.stripTrailingZeros().toPlainString() + "）");
            }
        }

        // 2) 减库存（按原入库单价）+ 回写入库行已退 + 回减订单行已收
        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        BigDecimal totalNet = BigDecimal.ZERO;
        BigDecimal totalTax = BigDecimal.ZERO;
        Map<Long, BigDecimal> amountByReceive = new LinkedHashMap<>();
        Map<Long, BigDecimal> netByReceive = new LinkedHashMap<>();
        Map<Long, BigDecimal> taxByReceive = new LinkedHashMap<>();
        for (PurchaseReturnItem item : items) {
            // 退货成本按**不含税单价**减（M144）：入库批次是按净额记的（贷 1405 净额），
            // 按含税单价减会让结存单价随退货漂移、并和 1405 对不上（判据 8）。
            // 历史行 net 为 NULL → 兜底等于原含税单价，与 M144 前一致（原价进原价出）。
            inventoryService.decreaseAtCostForLine(item.getMaterialId(), ret.getWarehouseId(), item.getBatchNo(),
                    item.getSerialNos(), item.getQuantity(), returnNetUnitPrice(item),
                    "PUR_RET", "PURCHASE_RETURN", ret.getId(), ret.getDocNo());

            BigDecimal qty = item.getQuantity().setScale(4, RoundingMode.HALF_UP);
            // 只增字段，用数据库侧累加，避免读改写丢失并发更新（坑 16 的反面：这里的 null 语义是 0）
            receiveItemMapper.update(null, new LambdaUpdateWrapper<PurchaseReceiveItem>()
                    .eq(PurchaseReceiveItem::getId, item.getReceiveItemId())
                    .setSql("returned_qty = COALESCE(returned_qty, 0) + " + qty.toPlainString())
                    .set(PurchaseReceiveItem::getUpdatedTime, LocalDateTime.now()));

            if (item.getOrderItemId() != null) {
                orderItemMapper.update(null, new LambdaUpdateWrapper<PurchaseOrderItem>()
                        .eq(PurchaseOrderItem::getId, item.getOrderItemId())
                        .setSql("received_qty = GREATEST(COALESCE(received_qty, 0) - " + qty.toPlainString() + ", 0)")
                        .set(PurchaseOrderItem::getUpdatedTime, LocalDateTime.now()));
            }

            BigDecimal amount = nz(item.getAmount());
            totalQty = totalQty.add(item.getQuantity());
            totalAmount = totalAmount.add(amount);
            // 同时累加净额与税额：凭证按「贷 1405 净额 / 贷 2221-01 冲回进项税」两行出，
            // 历史行（net/tax 为 NULL）由 ofRow 兜底成「税 0、净额=合计」，与 M144 之前的单行一致
            com.yichen.common.util.TaxSplit.Split split =
                    com.yichen.common.util.TaxSplit.ofRow(amount, item.getNetAmount(), item.getTaxAmount());
            totalNet = totalNet.add(split.net());
            totalTax = totalTax.add(split.tax());
            amountByReceive.merge(item.getReceiveId(), amount, BigDecimal::add);
            // 应付行按入库单粒度冲减，净额/税额也得按同一个粒度汇总，否则一张入库单被多张退货单
            // 分批退时，两张单各冲各的净额，加起来会和含税金额错位（M144）
            netByReceive.merge(item.getReceiveId(), split.net(), BigDecimal::add);
            taxByReceive.merge(item.getReceiveId(), split.tax(), BigDecimal::add);
        }

        // 3) 按来源入库单分别冲应付（应付行粒度是入库单，不能整单冲一张）
        for (Map.Entry<Long, BigDecimal> entry : amountByReceive.entrySet()) {
            arapService.reducePayable("PURCHASE_RECEIVE", entry.getKey(), entry.getValue(),
                    netByReceive.get(entry.getKey()), taxByReceive.get(entry.getKey()),
                    "采购退货 " + ret.getDocNo() + " 冲减 "
                            + entry.getValue().stripTrailingZeros().toPlainString(),
                    // M83：带上退货单信息，财务侧记进 fin_arap_adjust（一张退货单可能冲多张入库单）
                    new ArapAdjustSource("PURCHASE_RETURN", ret.getId(), ret.getDocNo(), ret.getReturnDate()));
        }

        // 4) 凭证（M144 价税分离）：借 2202 含税合计 / 贷 1405 净额 / 贷 2221-01 冲回进项税，
        //    一张退货单一条（金额 0 不记账，设计 §5-Q10）。税率为 0 时只有两行 = M144 之前的形态。
        if (totalAmount.signum() > 0) {
            VoucherPostRequest voucherReq = new VoucherPostRequest();
            voucherReq.setBizType("PURCHASE_RETURN");
            voucherReq.setBizId(ret.getId());
            voucherReq.setBizNo(ret.getDocNo());
            voucherReq.setVoucherDate(ret.getReturnDate());
            voucherReq.setRemark("采购退货自动记账：" + ret.getDocNo());
            List<VoucherPostRequest.Line> lines = new ArrayList<>();
            VoucherPostRequest.Line debit = new VoucherPostRequest.Line();
            debit.setSubjectCode(SUBJECT_AP);
            debit.setSummary("采购退货-" + ret.getDocNo());
            debit.setDebitAmount(totalAmount);
            lines.add(debit);
            // 坑 35：金额为 0 的分录会被 FinanceService.post 拒掉
            if (totalNet.signum() > 0) {
                VoucherPostRequest.Line stockLine = new VoucherPostRequest.Line();
                stockLine.setSubjectCode(SUBJECT_STOCK);
                stockLine.setSummary("采购退货-" + ret.getDocNo());
                stockLine.setCreditAmount(totalNet);
                lines.add(stockLine);
            }
            if (totalTax.signum() > 0) {
                VoucherPostRequest.Line taxLine = new VoucherPostRequest.Line();
                taxLine.setSubjectCode("2221-01");
                taxLine.setSummary("采购退货冲回进项税-" + ret.getDocNo());
                taxLine.setCreditAmount(totalTax);
                lines.add(taxLine);
            }
            voucherReq.setLines(lines);
            financeService.post(voucherReq);
        }

        // 5) 置状态
        ret.setStatus("APPROVED");
        ret.setTotalQty(totalQty);
        ret.setTotalAmount(totalAmount);
        ret.setAuditorId(currentUserId());
        ret.setAuditTime(LocalDateTime.now());
        returnMapper.updateById(ret);
    }

    @Transactional
    public void deleteReturn(Long id) {
        PurchaseReturn ret = requireReturn(id);
        if (!"DRAFT".equals(ret.getStatus()) && !"REJECTED".equals(ret.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿或已驳回的退货单才能删除；已审核的退货请做反向入库");
        }
        returnMapper.deleteById(id);
        returnItemMapper.delete(new LambdaQueryWrapper<PurchaseReturnItem>()
                .eq(PurchaseReturnItem::getReturnId, id));
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 退货净单价 = 本行不含税金额 ÷ 数量（M144）。
     * <p>用<b>本行</b>的 net 而不是入库行的 net：退货数量通常小于入库数量，按比例摊会留尾差，
     * 而且退货行 net 本来就是按本行金额重新拆的（见 create）。历史行兜底成原含税单价。
     */
    private BigDecimal returnNetUnitPrice(PurchaseReturnItem item) {
        BigDecimal qty = item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity();
        if (qty.signum() == 0) {
            return nz(item.getPrice());
        }
        BigDecimal net = com.yichen.common.util.TaxSplit
                .ofRow(item.getAmount(), item.getNetAmount(), item.getTaxAmount()).net();
        return net.divide(qty, 4, RoundingMode.HALF_UP);
    }

    private PurchaseReturn requireReturn(Long id) {
        PurchaseReturn ret = returnMapper.selectById(id);
        if (ret == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "退货单不存在");
        }
        return ret;
    }

    private List<PurchaseReturnItem> itemsOf(Long id) {
        return returnItemMapper.selectList(new LambdaQueryWrapper<PurchaseReturnItem>()
                .eq(PurchaseReturnItem::getReturnId, id)
                .orderByAsc(PurchaseReturnItem::getId));
    }

    /** 头级回填：供应商名、仓库名、来源入库单号（各一次 in，不做 N+1） */
    private void fillNames(List<PurchaseReturn> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> supplierIds = records.stream().map(PurchaseReturn::getSupplierId)
                .filter(Objects::nonNull).distinct().toList();
        List<Long> warehouseIds = records.stream().map(PurchaseReturn::getWarehouseId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> supplierName = supplierIds.isEmpty() ? Map.of()
                : supplierMapper.selectBatchIds(supplierIds).stream()
                        .collect(Collectors.toMap(BaseSupplier::getId, BaseSupplier::getName, (a, b) -> a));
        Map<Long, String> warehouseName = warehouseIds.isEmpty() ? Map.of()
                : warehouseMapper.selectBatchIds(warehouseIds).stream()
                        .collect(Collectors.toMap(BaseWarehouse::getId, BaseWarehouse::getName, (a, b) -> a));

        List<Long> returnIds = records.stream().map(PurchaseReturn::getId).toList();
        Map<Long, List<String>> docNosByReturn = new HashMap<>();
        List<PurchaseReturnItem> allItems = returnItemMapper.selectList(new LambdaQueryWrapper<PurchaseReturnItem>()
                .in(PurchaseReturnItem::getReturnId, returnIds)
                .select(PurchaseReturnItem::getReturnId, PurchaseReturnItem::getReceiveId));
        List<Long> receiveIds = allItems.stream().map(PurchaseReturnItem::getReceiveId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> receiveDocNo = receiveIds.isEmpty() ? Map.of()
                : receiveMapper.selectBatchIds(receiveIds).stream()
                        .collect(Collectors.toMap(PurchaseReceive::getId, PurchaseReceive::getDocNo, (a, b) -> a));
        for (PurchaseReturnItem item : allItems) {
            String no = receiveDocNo.get(item.getReceiveId());
            if (no != null) {
                docNosByReturn.computeIfAbsent(item.getReturnId(), k -> new ArrayList<>());
                if (!docNosByReturn.get(item.getReturnId()).contains(no)) {
                    docNosByReturn.get(item.getReturnId()).add(no);
                }
            }
        }
        for (PurchaseReturn r : records) {
            r.setSupplierName(supplierName.get(r.getSupplierId()));
            r.setWarehouseName(warehouseName.get(r.getWarehouseId()));
            r.setReceiveDocNos(docNosByReturn.getOrDefault(r.getId(), List.of()));
        }
    }

    /** 明细回填：物料编码/名称、来源入库单号、入库数量与已退量 */
    private void fillItemNames(List<PurchaseReturnItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        List<Long> materialIds = items.stream().map(PurchaseReturnItem::getMaterialId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, BaseMaterial> materialById = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                        .collect(Collectors.toMap(BaseMaterial::getId, m -> m, (a, b) -> a));
        List<Long> receiveIds = items.stream().map(PurchaseReturnItem::getReceiveId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, String> receiveDocNo = receiveIds.isEmpty() ? Map.of()
                : receiveMapper.selectBatchIds(receiveIds).stream()
                        .collect(Collectors.toMap(PurchaseReceive::getId, PurchaseReceive::getDocNo, (a, b) -> a));
        List<Long> receiveItemIds = items.stream().map(PurchaseReturnItem::getReceiveItemId)
                .filter(Objects::nonNull).distinct().toList();
        Map<Long, PurchaseReceiveItem> srcById = receiveItemIds.isEmpty() ? Map.of()
                : receiveItemMapper.selectBatchIds(receiveItemIds).stream()
                        .collect(Collectors.toMap(PurchaseReceiveItem::getId, i -> i, (a, b) -> a));

        for (PurchaseReturnItem item : items) {
            BaseMaterial material = materialById.get(item.getMaterialId());
            if (material != null) {
                item.setMaterialCode(material.getCode());
                item.setMaterialName(material.getName());
            }
            item.setReceiveDocNo(receiveDocNo.get(item.getReceiveId()));
            PurchaseReceiveItem src = srcById.get(item.getReceiveItemId());
            if (src != null) {
                item.setReceivedQty(src.getQuantity());
                item.setReturnedQty(src.getReturnedQty());
            }
        }
    }

    private String generateDocNo() {
        String prefix = "PT" + LocalDate.now().format(DOC_DATE_FMT) + "-";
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

    private static List<List<Long>> slices(List<Long> ids) {
        List<List<Long>> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += 500) {
            out.add(ids.subList(i, Math.min(i + 500, ids.size())));
        }
        return out;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
