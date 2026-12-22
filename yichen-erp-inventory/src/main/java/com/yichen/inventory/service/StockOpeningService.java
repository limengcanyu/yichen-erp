package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.OpeningPeriod;
import com.yichen.common.spi.StockOpeningGlPort;
import com.yichen.inventory.dto.StockOpeningRequest;
import com.yichen.inventory.dto.StockOpeningView;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.inventory.mapper.InvTransactionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 库存期初单（M54）。
 *
 * <p>不建表：期初库存就是一批 {@code inv_transaction}（{@code trans_type='OPENING_IN'}、
 * {@code biz_type='STOCK_OPENING'}、{@code biz_no='期初-yyyy-MM'}），{@code inv_stock} 由既有
 * {@link InventoryService#increaseTx} 累加——库存汇总、批次查询、成本明细账、估值、MRP 供给
 * 不改一行就自动包含期初。
 *
 * <p><b>不出凭证</b>（D2）：期初库存的对方科目可能是实收资本、股东投入、其他应付款，
 * 只能由用户在期初凭证里决定。因此 {@code OPENING_IN} 也不能进
 * {@code InventoryCostMapper.BOOKED_TRANS_TYPES}——它天然落进「期初结存金额」，
 * 与 {@code openingGlBalance} 里扣掉的期初凭证金额相抵，对账恒等式一行不用改。
 *
 * <p>设计见 docs/stock-opening-design.md
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockOpeningService {

    public static final String TRANS_TYPE = "OPENING_IN";
    public static final String BIZ_TYPE = "STOCK_OPENING";
    public static final String BIZ_NO_PREFIX = "期初-";
    /** 账套级哨兵：期初不是业务单，与期初凭证的 bizId=0 同款（M34） */
    private static final Long BIZ_ID = 0L;

    private final InvTransactionMapper transactionMapper;
    private final InvStockMapper stockMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InventoryService inventoryService;
    private final StockDailyService stockDailyService;
    /** finance 侧实现；拿不到时勾稽值置 null（设计 D11，坑 53：多实现择一必须自己遍历） */
    private final ObjectProvider<StockOpeningGlPort> glPorts;

    // ---------------------------------------------------------------- 查询

    public StockOpeningView view() {
        List<InvTransaction> flows = openingFlows();
        StockOpeningView view = new StockOpeningView();
        view.setExists(!flows.isEmpty());

        if (flows.isEmpty()) {
            // 期初库存还没录：总账侧可能已有存货期初，把差异提示出来（差多少一目了然）
            BigDecimal gl = glStockAmount(LocalDate.now());
            view.setGlStockAmount(gl);
            view.setDifference(gl == null ? null : scale(BigDecimal.ZERO.subtract(gl)));
            return view;
        }

        String period = periodOf(flows.get(0).getBizNo());
        LocalDate openingDate = period == null ? null : OpeningPeriod.openingDate(period);
        view.setPeriod(period);
        view.setOpeningDate(openingDate);
        view.setLineCount(flows.size());
        view.setLaterTxCount(openingDate == null ? 0 : countLaterTransactions(openingDate, materialsOf(flows)));

        Map<Long, BaseMaterial> materials = materialMap(flows);
        Map<Long, BaseWarehouse> warehouses = warehouseMap(flows);
        BigDecimal totalQty = BigDecimal.ZERO;
        BigDecimal totalAmount = BigDecimal.ZERO;
        for (InvTransaction flow : flows) {
            StockOpeningView.Line line = new StockOpeningView.Line();
            line.setMaterialId(flow.getMaterialId());
            BaseMaterial m = materials.get(flow.getMaterialId());
            line.setMaterialCode(m == null ? null : m.getCode());
            line.setMaterialName(m == null ? null : m.getName());
            line.setWarehouseId(flow.getWarehouseId());
            BaseWarehouse w = warehouses.get(flow.getWarehouseId());
            line.setWarehouseName(w == null ? null : w.getName());
            line.setBatchNo(flow.getBatchNo());
            line.setQuantity(flow.getQuantity());
            line.setAmount(scale(nz(flow.getCostAmount())));
            BigDecimal qty = nz(flow.getQuantity());
            line.setPrice(qty.signum() == 0 ? BigDecimal.ZERO
                    : nz(flow.getCostAmount()).divide(qty, 4, RoundingMode.HALF_UP));
            totalQty = totalQty.add(qty);
            totalAmount = totalAmount.add(nz(flow.getCostAmount()));
            view.getLines().add(line);
        }
        view.setTotalQty(scale(totalQty));
        view.setTotalAmount(scale(totalAmount));

        BigDecimal gl = glStockAmount(openingDate);
        view.setGlStockAmount(gl);
        view.setDifference(gl == null ? null : scale(totalAmount.subtract(gl)));
        return view;
    }

    // ---------------------------------------------------------------- 录入

    /**
     * 全量重建期初：先删旧流水并反向扣减台账，再按新明细落流水。
     *
     * <p>顺序不能反——先插新行再删旧行会让旧数量与新数量同时挂在台账上，估值表瞬间翻倍。
     */
    @Transactional
    public StockOpeningView save(StockOpeningRequest req) {
        String period = OpeningPeriod.requireValid(req.getPeriod());
        LocalDate openingDate = OpeningPeriod.openingDate(period);
        LocalDateTime openingTime = openingDate.atStartOfDay();

        List<ValidatedLine> lines = validate(req.getLines());
        List<InvTransaction> old = openingFlows();
        if (!old.isEmpty()) {
            long later = countLaterTransactions(openingDate, materialsOf(old));
            if (later > 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "期初日期（" + openingDate + "）之后已有 " + later
                                + " 笔库存业务流水，期初不能重建；请先处理这些业务，或改用一个更早的启用期间");
            }
            removeOpening(old);
        }

        String bizNo = BIZ_NO_PREFIX + period;
        Set<Long> touched = new HashSet<>();
        for (ValidatedLine line : lines) {
            inventoryService.increaseTx(line.materialId(), line.warehouseId(), line.batchNo(),
                    line.quantity(), line.price(),
                    TRANS_TYPE, BIZ_TYPE, BIZ_ID, bizNo);
            touched.add(line.materialId());
        }
        // 流水落库后把 trans_time 校正到「期初日」——increaseTx 写的是 now()，
        // 而明细账按 trans_time 排序，期初必须排在所有业务之前（D4）
        retroactTransTime(bizNo, openingTime);
        // 日结快照要单独补一条期初日的（D12）：capture 写的是当前台账值，
        // 而此刻台账值就等于期初值（上面已保证期初日之后没有业务）
        for (Long materialId : touched) {
            stockDailyService.capture(openingDate, materialId);
        }
        // increaseTx 顺手写的「今天」那条快照是副作用（期初日之后无业务，见上方守卫），
        // 留着会让日结历史出现「期初日 + 今天、中间全空」的假象
        stockDailyService.clearSnapshots(LocalDate.now(), touched, openingDate);
        return view();
    }

    // ---------------------------------------------------------------- 内部

    private List<InvTransaction> openingFlows() {
        return transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizType, BIZ_TYPE)
                .orderByAsc(InvTransaction::getId));
    }

    /**
     * 期初涉及的物料在「期初日之后」是否已有业务流水（排除期初自己）。
     *
     * <p>必须按<b>物料</b>限定，不能数全库：真机上任何一天都有别的物料的业务，全库统计会让
     * 重建按钮对每个账套永久禁用（首次真机验收时 laterTxCount 直接是 219）。
     * 期初影响的是「这些物料的成本起算点」，别的物料有业务与它无关。
     */
    private long countLaterTransactions(LocalDate openingDate, java.util.Collection<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty()) {
            return 0;
        }
        return transactionMapper.selectCount(new LambdaQueryWrapper<InvTransaction>()
                .ne(InvTransaction::getBizType, BIZ_TYPE)
                .gt(InvTransaction::getTransTime, openingDate.atStartOfDay())
                .in(InvTransaction::getMaterialId, materialIds));
    }

    /** 一组期初流水涉及的物料 id */
    private static java.util.Set<Long> materialsOf(List<InvTransaction> flows) {
        java.util.Set<Long> ids = new java.util.LinkedHashSet<>();
        for (InvTransaction flow : flows) {
            ids.add(flow.getMaterialId());
        }
        return ids;
    }

    /** 删旧期初：逻辑删流水 + 台账反向扣减（不写反向流水，避免明细账里留一堆废弃行） */
    private void removeOpening(List<InvTransaction> old) {
        for (InvTransaction flow : old) {
            InvStock stock = findStock(flow.getMaterialId(), flow.getWarehouseId(), flow.getBatchNo());
            if (stock != null) {
                BigDecimal remaining = nz(stock.getQuantity()).subtract(nz(flow.getQuantity()));
                if (remaining.signum() < 0) {
                    remaining = BigDecimal.ZERO;
                }
                stock.setQuantity(remaining);
                if (remaining.signum() == 0) {
                    stock.setCostPrice(BigDecimal.ZERO);
                }
                stockMapper.updateById(stock);
            }
            transactionMapper.deleteById(flow.getId());
        }
    }

    private InvStock findStock(Long materialId, Long warehouseId, String batchNo) {
        return stockMapper.selectOne(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .eq(InvStock::getBatchNo, batchNo)
                .last("LIMIT 1"));
    }

    /** 把本次期初写的流水时间统一改成期初日 00:00 */
    private void retroactTransTime(String bizNo, LocalDateTime openingTime) {
        List<InvTransaction> flows = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizType, BIZ_TYPE)
                .eq(InvTransaction::getBizNo, bizNo));
        for (InvTransaction flow : flows) {
            InvTransaction patch = new InvTransaction();
            patch.setId(flow.getId());
            patch.setTransTime(openingTime);
            transactionMapper.updateById(patch);
        }
    }

    private record ValidatedLine(Long materialId, Long warehouseId, String batchNo,
                                 BigDecimal quantity, BigDecimal price) {
    }

    private List<ValidatedLine> validate(List<StockOpeningRequest.Line> reqLines) {
        if (reqLines == null || reqLines.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期初库存不能为空，请至少录入一行");
        }
        List<ValidatedLine> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int row = 0;
        for (StockOpeningRequest.Line reqLine : reqLines) {
            row++;
            if (reqLine.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + row + " 行未选择物料");
            }
            if (reqLine.getWarehouseId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + row + " 行未选择仓库");
            }
            BigDecimal qty = reqLine.getQuantity();
            if (qty == null || qty.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行数量必须大于 0：" + reqLine.getMaterialId());
            }
            if (reqLine.getPrice() != null && reqLine.getPrice().signum() < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "第 " + row + " 行单价不能为负数");
            }
            String batch = StringUtils.hasText(reqLine.getBatchNo())
                    ? reqLine.getBatchNo().trim() : InventoryService.BATCH_DEFAULT;
            if (batch.length() > InventoryService.BATCH_MAX_LENGTH) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "第 " + row + " 行批次号超长（最多 " + InventoryService.BATCH_MAX_LENGTH + " 字符）");
            }
            String key = reqLine.getMaterialId() + "@" + reqLine.getWarehouseId() + "@" + batch;
            if (!seen.add(key)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "同一物料 + 仓库 + 批次出现了多行，请合并为一行：" + reqLine.getMaterialId()
                                + " / " + batch);
            }
            BaseMaterial material = materialMapper.selectById(reqLine.getMaterialId());
            if (material == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在：" + reqLine.getMaterialId());
            }
            BaseWarehouse warehouse = warehouseMapper.selectById(reqLine.getWarehouseId());
            if (warehouse == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在：" + reqLine.getWarehouseId());
            }
            BigDecimal price = reqLine.getPrice() != null ? reqLine.getPrice() : nz(material.getPurchasePrice());
            result.add(new ValidatedLine(material.getId(), warehouse.getId(), batch,
                    qty.setScale(4, RoundingMode.HALF_UP), scale(price)));
        }
        return result;
    }

    private Map<Long, BaseMaterial> materialMap(List<InvTransaction> flows) {
        Set<Long> ids = flows.stream().map(InvTransaction::getMaterialId).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, BaseMaterial> map = new HashMap<>();
        for (BaseMaterial m : materialMapper.selectBatchIds(ids)) {
            map.put(m.getId(), m);
        }
        return map;
    }

    private Map<Long, BaseWarehouse> warehouseMap(List<InvTransaction> flows) {
        Set<Long> ids = flows.stream().map(InvTransaction::getWarehouseId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, BaseWarehouse> map = new HashMap<>();
        for (BaseWarehouse w : warehouseMapper.selectBatchIds(ids)) {
            map.put(w.getId(), w);
        }
        return map;
    }

    private BigDecimal glStockAmount(LocalDate asOf) {
        return glPorts.orderedStream().findFirst()
                .map(port -> port.openingStockAmount(asOf))
                .orElse(null);
    }

    private static String periodOf(String bizNo) {
        if (!StringUtils.hasText(bizNo) || !bizNo.startsWith(BIZ_NO_PREFIX)) {
            return null;
        }
        return bizNo.substring(BIZ_NO_PREFIX.length());
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return nz(v).setScale(4, RoundingMode.HALF_UP);
    }
}
