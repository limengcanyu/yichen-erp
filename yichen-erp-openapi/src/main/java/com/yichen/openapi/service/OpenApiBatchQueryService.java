package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseBatch;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseBatchMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.openapi.dto.OpenBatchStockView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 批次级可用库存查询（M112）：MES 领料选批的数据源。
 *
 * <p>三条硬规则，改动前请先读：
 * <ol>
 *   <li><b>不返回 {@code DEFAULT} 桶</b>——它表示「该物料不按批次管理」，回给下游就是教它造假批次；</li>
 *   <li><b>可用量只用 {@code quantity}</b>，不扣 {@code lockedQty}——与 ERP 出库校验同口径，
 *       两边算式不同就会出现「ERP 有货、MES 说不够」；</li>
 *   <li><b>按到期日 FEFO 排序</b>（{@code NULLS LAST}）后按批号，排序只在这里做一次。</li>
 * </ol>
 *
 * <p>批次档案（{@code base_batch}）缺失不是错误：属性字段留 null，台账行照常返回——
 * 历史上手工调账、盘盈造出的桶可能没有档案。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpenApiBatchQueryService {

    /** 与 {@code InventoryService.BATCH_DEFAULT} 同一常量值；此处不引用那个类是为了不让 openapi 依赖它的实例语义 */
    private static final String BATCH_DEFAULT = "DEFAULT";

    private static final int MAX_MATERIALS = 50;

    private final InvStockMapper stockMapper;
    private final BaseBatchMapper batchMapper;
    private final BaseMaterialMapper materialMapper;

    public List<OpenBatchStockView> batches(List<Long> materialIds, Long warehouseId, boolean onlyAvailable) {
        List<Long> wanted = materialIds == null ? List.of() : materialIds.stream()
                .filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return List.of();
        }
        if (wanted.size() > MAX_MATERIALS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料最多 " + MAX_MATERIALS + " 个，本次 " + wanted.size() + " 个");
        }
        if (warehouseId == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库必填");
        }

        List<InvStock> stocks = stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .in(InvStock::getMaterialId, wanted)
                .eq(InvStock::getWarehouseId, warehouseId)
                .isNotNull(InvStock::getBatchNo)
                .ne(InvStock::getBatchNo, BATCH_DEFAULT)
                .gt(onlyAvailable, InvStock::getQuantity, BigDecimal.ZERO));
        if (stocks.isEmpty()) {
            // 常见且合法：该批物料在本仓只有 DEFAULT 桶（= 不按批次管理）或已清零
            return List.of();
        }

        Map<String, BaseBatch> archives = archives(stocks);
        Map<Long, String> codes = materialCodes(wanted);

        List<OpenBatchStockView> views = new ArrayList<>(stocks.size());
        for (InvStock stock : stocks) {
            OpenBatchStockView view = new OpenBatchStockView();
            view.setMaterialId(stock.getMaterialId());
            view.setMaterialCode(codes.get(stock.getMaterialId()));
            view.setWarehouseId(stock.getWarehouseId());
            view.setBatchNo(stock.getBatchNo());
            view.setQuantity(nz(stock.getQuantity()));
            view.setLockedQty(nz(stock.getLockedQty()));
            view.setQcQty(nz(stock.getQcQty()));
            view.setBlockedQty(nz(stock.getBlockedQty()));
            view.setCostPrice(nz(stock.getCostPrice()));
            BaseBatch archive = archives.get(key(stock.getMaterialId(), stock.getBatchNo()));
            if (archive != null) {
                view.setExpiryDate(archive.getExpiryDate());
                view.setSupplierBatchNo(archive.getSupplierBatchNo());
                view.setInspectionStatus(archive.getInspectionStatus());
                view.setBatchStatus(archive.getStatus());
                view.setSourceType(archive.getSourceType());
                view.setSourceDocNo(archive.getSourceDocNo());
            }
            views.add(view);
        }
        // FEFO：先到期先出；无到期日排最后，同组按批号（排序只此一处，下游不再重排）
        views.sort(Comparator
                .comparing(OpenBatchStockView::getExpiryDate, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(OpenBatchStockView::getBatchNo));
        return views;
    }

    private Map<String, BaseBatch> archives(List<InvStock> stocks) {
        List<Long> materialIds = stocks.stream().map(InvStock::getMaterialId).distinct().toList();
        List<String> batchNos = stocks.stream().map(InvStock::getBatchNo).distinct().toList();
        List<BaseBatch> rows = batchMapper.selectList(new LambdaQueryWrapper<BaseBatch>()
                .in(BaseBatch::getMaterialId, materialIds)
                .in(BaseBatch::getBatchNo, batchNos));
        Map<String, BaseBatch> map = new HashMap<>(rows.size() * 2);
        for (BaseBatch row : rows) {
            map.put(key(row.getMaterialId(), row.getBatchNo()), row);
        }
        return map;
    }

    private Map<Long, String> materialCodes(List<Long> materialIds) {
        List<BaseMaterial> materials = materialMapper.selectList(new LambdaQueryWrapper<BaseMaterial>()
                .in(BaseMaterial::getId, materialIds));
        Map<Long, String> map = new HashMap<>(materials.size() * 2);
        for (BaseMaterial material : materials) {
            map.put(material.getId(), material.getCode());
        }
        return map;
    }

    private static String key(Long materialId, String batchNo) {
        return materialId + "|" + batchNo;
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
