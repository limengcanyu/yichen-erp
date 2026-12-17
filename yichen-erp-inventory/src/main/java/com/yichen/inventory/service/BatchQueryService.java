package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseBatch;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseBatchMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.service.BatchService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.dto.BatchTraceView;
import com.yichen.inventory.dto.BatchView;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 批次查询服务（M16-C）：档案 + 结存合并视图、批次追溯
 *
 * <p>为什么放在 inventory 而不是 base：结存量属于库存，base 反向依赖 inventory 会成环。
 * 档案自身的增删改仍在 base 的 BatchService / BaseBatchController。
 */
@Service
@RequiredArgsConstructor
public class BatchQueryService {

    /** 临期门槛（天）：30 天内到期算临期，与工作台到货提醒的口径一致 */
    public static final int NEAR_EXPIRY_DAYS = 30;

    private final BaseBatchMapper batchMapper;
    private final BaseMaterialMapper materialMapper;
    private final InvStockMapper stockMapper;
    private final InvTransactionMapper transactionMapper;
    private final BatchService batchService;

    public IPage<BatchView> page(long pageNum, long pageSize, String keyword, Long materialId,
                                 String expiryStatus, String status) {
        LambdaQueryWrapper<BaseBatch> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseBatch::getBatchNo, keyword)
                    .or().like(BaseBatch::getSupplierBatchNo, keyword)
                    .or().like(BaseBatch::getSourceDocNo, keyword));
        }
        if (materialId != null) {
            wrapper.eq(BaseBatch::getMaterialId, materialId);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(BaseBatch::getStatus, status);
        }
        LocalDate today = LocalDate.now();
        if ("EXPIRED".equalsIgnoreCase(expiryStatus)) {
            wrapper.lt(BaseBatch::getExpiryDate, today);
        } else if ("NEAR_EXPIRY".equalsIgnoreCase(expiryStatus)) {
            wrapper.ge(BaseBatch::getExpiryDate, today).le(BaseBatch::getExpiryDate, today.plusDays(NEAR_EXPIRY_DAYS));
        } else if ("NORMAL".equalsIgnoreCase(expiryStatus)) {
            wrapper.and(w -> w.isNull(BaseBatch::getExpiryDate).or().gt(BaseBatch::getExpiryDate, today.plusDays(NEAR_EXPIRY_DAYS)));
        }
        wrapper.orderByDesc(BaseBatch::getCreatedTime);

        IPage<BaseBatch> raw = batchMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        Page<BatchView> page = new Page<>(raw.getCurrent(), raw.getSize(), raw.getTotal());
        page.setRecords(toViews(raw.getRecords()));
        return page;
    }

    /** 结存按「物料 + 批次」跨仓汇总（一次查询，不做 N+1） */
    private List<BatchView> toViews(List<BaseBatch> batches) {
        if (batches.isEmpty()) {
            return List.of();
        }
        Set<Long> materialIds = batches.stream().map(BaseBatch::getMaterialId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Set<String> batchNos = batches.stream().map(BaseBatch::getBatchNo)
                .filter(StringUtils::hasText).collect(Collectors.toSet());
        Map<Long, BaseMaterial> materials = materialIds.isEmpty() ? Map.of()
                : materialMapper.selectBatchIds(materialIds).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, m -> m));
        Map<String, InvStock> stockMap = new HashMap<>();
        if (!materialIds.isEmpty() && !batchNos.isEmpty()) {
            List<InvStock> rows = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                    .in(InvStock::getMaterialId, materialIds)
                    .in(InvStock::getBatchNo, batchNos));
            // 只保留精确匹配的「物料 + 批次」，避免 in + in 的笛卡尔组合把别的物料数量算进来
            for (InvStock row : rows) {
                stockMap.compute(row.getMaterialId() + "|" + row.getBatchNo(), (k, exist) -> {
                    if (exist == null) {
                        return row;
                    }
                    exist.setQuantity(nz(exist.getQuantity()).add(nz(row.getQuantity())));
                    exist.setQcQty(nz(exist.getQcQty()).add(nz(row.getQcQty())));
                    exist.setBlockedQty(nz(exist.getBlockedQty()).add(nz(row.getBlockedQty())));
                    return exist;
                });
            }
        }
        List<BatchView> views = new ArrayList<>(batches.size());
        for (BaseBatch batch : batches) {
            BatchView view = new BatchView();
            view.setId(batch.getId());
            view.setDocNo(batch.getDocNo());
            view.setBatchNo(batch.getBatchNo());
            view.setMaterialId(batch.getMaterialId());
            BaseMaterial material = materials.get(batch.getMaterialId());
            if (material != null) {
                view.setMaterialCode(material.getCode());
                view.setMaterialName(material.getName());
                view.setUnit(material.getUnit());
            }
            view.setSupplierBatchNo(batch.getSupplierBatchNo());
            view.setProductionDate(batch.getProductionDate());
            view.setExpiryDate(batch.getExpiryDate());
            view.setShelfLifeDays(batch.getShelfLifeDays());
            view.setInspectionStatus(batch.getInspectionStatus());
            view.setStatus(batchService.effectiveStatus(batch));
            view.setSourceType(batch.getSourceType());
            view.setSourceDocNo(batch.getSourceDocNo());
            view.setRemark(batch.getRemark());
            Long remaining = batchService.remainingDays(batch);
            view.setRemainingDays(remaining);
            view.setExpired(remaining != null && remaining < 0);
            view.setNearExpiry(remaining != null && remaining >= 0 && remaining <= NEAR_EXPIRY_DAYS);

            InvStock stock = stockMap.get(batch.getMaterialId() + "|" + batch.getBatchNo());
            if (stock != null) {
                BigDecimal qty = nz(stock.getQuantity());
                BigDecimal qc = nz(stock.getQcQty());
                BigDecimal blocked = nz(stock.getBlockedQty());
                view.setQty(qty);
                view.setQcQty(qc);
                view.setBlockedQty(blocked);
                view.setCostAmount(qty.add(qc).add(blocked).multiply(nz(stock.getCostPrice()))
                        .setScale(4, RoundingMode.HALF_UP));
                view.setHasStock(true);
            }
            views.add(view);
        }
        return views;
    }

    /** 批次追溯：正反向流水全部来自 inv_transaction（M16-A/B 已保证每条流水带 batch_no 与 biz_no） */
    public BatchTraceView trace(Long id) {
        BaseBatch batch = batchService.getById(id);
        BatchTraceView view = new BatchTraceView();
        view.setBatchId(batch.getId());
        view.setBatchNo(batch.getBatchNo());
        view.setMaterialId(batch.getMaterialId());
        BaseMaterial material = materialMapper.selectById(batch.getMaterialId());
        if (material != null) {
            view.setMaterialCode(material.getCode());
            view.setMaterialName(material.getName());
            view.setUnit(material.getUnit());
        }
        view.setProductionDate(batch.getProductionDate());
        view.setExpiryDate(batch.getExpiryDate());
        view.setSupplierBatchNo(batch.getSupplierBatchNo());
        view.setStatus(batchService.effectiveStatus(batch));
        view.setInspectionStatus(batch.getInspectionStatus());
        view.setSourceType(batch.getSourceType());
        view.setSourceDocNo(batch.getSourceDocNo());

        List<InvTransaction> transactions = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getMaterialId, batch.getMaterialId())
                .eq(InvTransaction::getBatchNo, batch.getBatchNo())
                .orderByAsc(InvTransaction::getTransTime)
                .orderByAsc(InvTransaction::getId));
        List<BatchTraceView.Line> inbound = new ArrayList<>();
        List<BatchTraceView.Line> outbound = new ArrayList<>();
        BigDecimal balance = BigDecimal.ZERO;
        for (InvTransaction tx : transactions) {
            BatchTraceView.Line line = new BatchTraceView.Line();
            line.setTransTime(tx.getTransTime());
            line.setTransType(tx.getTransType());
            line.setBizType(tx.getBizType());
            line.setBizNo(tx.getBizNo());
            line.setWarehouseId(tx.getWarehouseId());
            BigDecimal qty = nz(tx.getQuantity());
            line.setQty(qty);
            line.setAbsQty(qty.abs());
            BigDecimal amount = nz(tx.getCostAmount()).abs();
            line.setAmount(amount);
            line.setUnitCost(qty.signum() == 0 ? BigDecimal.ZERO
                    : amount.divide(qty.abs(), 4, RoundingMode.HALF_UP));
            line.setQualityStatus(tx.getQualityStatus());
            line.setStockStatus(tx.getStockStatus());
            line.setRemark(tx.getRemark());
            balance = balance.add(qty);
            if (qty.signum() >= 0) {
                inbound.add(line);
            } else {
                outbound.add(line);
            }
        }
        view.setInbound(inbound);
        view.setOutbound(outbound);
        view.setBalanceQty(balance);
        return view;
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
