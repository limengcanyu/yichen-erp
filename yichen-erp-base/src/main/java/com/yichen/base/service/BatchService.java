package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseBatch;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseBatchMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 批次档案服务（对标 SAP MCH1 / Odoo stock.lot）
 *
 * <p>两件事：维护档案属性；给出「这个批次现在能不能用」的判断。
 * 数量事实一律在 inv_stock，本类不碰数量。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchService {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_FROZEN = "FROZEN";
    /** 仅用于展示/筛选：失效日期早于今天即视为过期，不落库（定时任务无租户上下文，本项目一贯不靠它改状态） */
    public static final String STATUS_EXPIRED = "EXPIRED";

    public static final String SOURCE_PURCHASE = "PURCHASE";
    public static final String SOURCE_PRODUCTION = "PRODUCTION";
    public static final String SOURCE_ADJUST = "ADJUST";
    public static final String SOURCE_MANUAL = "MANUAL";

    /** 与 InventoryService 的默认桶保持一致；这里写死是为了不让 base 依赖 inventory */
    private static final String BATCH_DEFAULT = "DEFAULT";

    private static final DateTimeFormatter DOC_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final BaseBatchMapper batchMapper;
    private final BaseMaterialMapper materialMapper;

    // ---------------------------------------------------------------- 档案维护

    public BaseBatch create(BaseBatch batch) {
        validateForWrite(batch, true);
        if (find(batch.getMaterialId(), batch.getBatchNo()) != null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料「" + materialName(batch.getMaterialId()) + "」已存在批次 " + batch.getBatchNo());
        }
        batch.setId(null);
        batch.setStatus(StringUtils.hasText(batch.getStatus()) ? batch.getStatus() : STATUS_ACTIVE);
        batch.setInspectionStatus(StringUtils.hasText(batch.getInspectionStatus()) ? batch.getInspectionStatus() : "NONE");
        batch.setSourceType(StringUtils.hasText(batch.getSourceType()) ? batch.getSourceType() : SOURCE_MANUAL);
        normalizeDates(batch);
        batch.setDocNo(nextDocNo());
        batchMapper.insert(batch);
        return batch;
    }

    /**
     * 修改档案。物料与批次号不允许改——改它等于换一个批次，历史流水会失去归属。
     * status 单独走 {@link #changeStatus}，避免编辑表单顺手把冻结的批次改回可用。
     */
    public BaseBatch update(Long id, BaseBatch form) {
        BaseBatch exist = getById(id);
        form.setId(id);
        form.setMaterialId(null);
        form.setBatchNo(null);
        form.setDocNo(null);
        form.setStatus(null);
        form.setSourceType(null);
        form.setSourceDocNo(null);
        normalizeDates(form);
        if (form.getExpiryDate() != null && form.getProductionDate() != null
                && form.getExpiryDate().isBefore(form.getProductionDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "失效日期不能早于生产日期");
        }
        batchMapper.updateById(form);
        return getById(exist.getId());
    }

    public BaseBatch changeStatus(Long id, String status) {
        if (!STATUS_ACTIVE.equals(status) && !STATUS_FROZEN.equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "批次状态只能是 ACTIVE 或 FROZEN（过期由失效日期自动判断）");
        }
        BaseBatch batch = getById(id);
        batchMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<BaseBatch>()
                .eq(BaseBatch::getId, id)
                .set(BaseBatch::getStatus, status));
        return getById(batch.getId());
    }

    public void delete(Long id) {
        getById(id);
        batchMapper.deleteById(id);
    }

    public BaseBatch getById(Long id) {
        BaseBatch batch = batchMapper.selectById(id);
        if (batch == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "批次档案不存在");
        }
        return batch;
    }

    public BaseBatch find(Long materialId, String batchNo) {
        if (materialId == null || !StringUtils.hasText(batchNo)) {
            return null;
        }
        return batchMapper.selectOne(new LambdaQueryWrapper<BaseBatch>()
                .eq(BaseBatch::getMaterialId, materialId)
                .eq(BaseBatch::getBatchNo, batchNo)
                .last("LIMIT 1"));
    }

    /** 某物料的全部批次档案：FEFO 排序、批次下拉、追溯都要用，一次取回避免逐个查库 */
    public List<BaseBatch> findByMaterial(Long materialId) {
        if (materialId == null) {
            return List.of();
        }
        return batchMapper.selectList(new LambdaQueryWrapper<BaseBatch>()
                .eq(BaseBatch::getMaterialId, materialId));
    }

    /**
     * 入库自动建档：不存在则按入库信息建档，已存在则**只补空缺字段**。
     *
     * <p>为什么只补空缺：人工维护过的日期是审计依据，被入库单顺手覆盖就无法解释。
     * 为什么失败不阻断入库：档案是辅助信息，账实才是主线——货先到、档案后补是中小厂的常态，
     * 强校验只会让人绕开系统。真正的校验点在出库（见 InventoryService.issue）。
     *
     * @return 建档后的档案；DEFAULT 桶或参数不全时返回 null
     */
    public BaseBatch ensureBatch(Long materialId, String batchNo, String supplierBatchNo,
                                 LocalDate productionDate, LocalDate expiryDate, Integer shelfLifeDays,
                                 String sourceType, String sourceDocNo) {
        if (materialId == null || !StringUtils.hasText(batchNo) || BATCH_DEFAULT.equalsIgnoreCase(batchNo)) {
            return null;
        }
        String no = batchNo.trim();
        // M17：调用方没给保质期时取物料主数据（SAP MHDHB）——MES 完工入库只报生产日期，
        // 保质期规则集中在 ERP 主数据，MES/采购/手工建档三个入口都不用各算一遍
        Integer shelfLife = shelfLifeDays != null && shelfLifeDays > 0 ? shelfLifeDays : materialShelfLife(materialId);
        BaseBatch exist = find(materialId, no);
        if (exist != null) {
            return fillBlanks(exist, supplierBatchNo, productionDate, expiryDate, shelfLife);
        }
        BaseBatch batch = new BaseBatch();
        batch.setMaterialId(materialId);
        batch.setBatchNo(no);
        batch.setSupplierBatchNo(supplierBatchNo);
        batch.setProductionDate(productionDate);
        batch.setExpiryDate(expiryDate);
        batch.setShelfLifeDays(shelfLife);
        batch.setInspectionStatus("NONE");
        batch.setSourceType(StringUtils.hasText(sourceType) ? sourceType : SOURCE_MANUAL);
        batch.setSourceDocNo(sourceDocNo);
        batch.setStatus(STATUS_ACTIVE);
        normalizeDates(batch);
        batch.setDocNo(nextDocNo());
        try {
            batchMapper.insert(batch);
            return batch;
        } catch (DuplicateKeyException e) {
            // 并发入库同一批次：唯一索引兜住，重查已有档案即可，不必让入库失败
            log.debug("批次档案并发建档，改用已有档案 material={} batch={}", materialId, no);
            return find(materialId, no);
        } catch (Exception e) {
            log.warn("批次档案自动建档失败 material={} batch={}：{}", materialId, no, e.getMessage());
            return null;
        }
    }

    private BaseBatch fillBlanks(BaseBatch exist, String supplierBatchNo,
                                 LocalDate productionDate, LocalDate expiryDate, Integer shelfLifeDays) {
        boolean changed = false;
        if (!StringUtils.hasText(exist.getSupplierBatchNo()) && StringUtils.hasText(supplierBatchNo)) {
            exist.setSupplierBatchNo(supplierBatchNo);
            changed = true;
        }
        if (exist.getProductionDate() == null && productionDate != null) {
            exist.setProductionDate(productionDate);
            changed = true;
        }
        if (exist.getExpiryDate() == null && expiryDate != null) {
            exist.setExpiryDate(expiryDate);
            changed = true;
        }
        if (exist.getShelfLifeDays() == null && shelfLifeDays != null) {
            exist.setShelfLifeDays(shelfLifeDays);
            changed = true;
        }
        if (exist.getExpiryDate() == null && exist.getProductionDate() != null && exist.getShelfLifeDays() != null) {
            exist.setExpiryDate(exist.getProductionDate().plusDays(exist.getShelfLifeDays()));
            changed = true;
        }
        if (changed) {
            batchMapper.updateById(exist);
        }
        return exist;
    }

    // ---------------------------------------------------------------- 可用性判断

    /** 过期判定：失效日期早于今天即过期（当天的货当天仍可用） */
    public boolean isExpired(BaseBatch batch) {
        return batch != null && batch.getExpiryDate() != null && batch.getExpiryDate().isBefore(LocalDate.now());
    }

    public boolean isFrozen(BaseBatch batch) {
        return batch != null && STATUS_FROZEN.equals(batch.getStatus());
    }

    public String effectiveStatus(BaseBatch batch) {
        if (batch == null) {
            return null;
        }
        if (isExpired(batch)) {
            return STATUS_EXPIRED;
        }
        return StringUtils.hasText(batch.getStatus()) ? batch.getStatus() : STATUS_ACTIVE;
    }

    /** 剩余有效天数：无失效日期返回 null；已过期返回负数 */
    public Long remainingDays(BaseBatch batch) {
        if (batch == null || batch.getExpiryDate() == null) {
            return null;
        }
        return ChronoUnit.DAYS.between(LocalDate.now(), batch.getExpiryDate());
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 出库前守卫：显式指定批次时，冻结或过期一律拒绝。
     * 自动分配（未指定批次）不走这里——FEFO/FIFO 会自己把过期批次排到最后，
     * 若最终仍要动用过期批次，报「库存不足」比报「批次过期」更接近事实。
     */
    public void assertUsableForOutbound(BaseBatch batch, String batchNo) {
        if (isFrozen(batch)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "批次 " + batchNo + " 已冻结，禁止出库");
        }
        if (isExpired(batch)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "批次 " + batchNo + " 已于 " + batch.getExpiryDate() + " 过期，禁止出库");
        }
    }

    private void validateForWrite(BaseBatch batch, boolean requireKeys) {
        if (requireKeys) {
            if (batch.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择物料");
            }
            if (!StringUtils.hasText(batch.getBatchNo())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "批次号不能为空");
            }
            if (BATCH_DEFAULT.equalsIgnoreCase(batch.getBatchNo().trim())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "DEFAULT 是系统保留的默认桶，不能建批次档案");
            }
        }
        if (batch.getExpiryDate() != null && batch.getProductionDate() != null
                && batch.getExpiryDate().isBefore(batch.getProductionDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "失效日期不能早于生产日期");
        }
        if (batch.getShelfLifeDays() != null && batch.getShelfLifeDays() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "保质期天数不能为负数");
        }
    }

    /** 只给生产日期 + 保质期时推算失效日期（对标 SAP MHDRZ → VFDAT） */
    private void normalizeDates(BaseBatch batch) {
        if (batch.getExpiryDate() == null && batch.getProductionDate() != null
                && batch.getShelfLifeDays() != null && batch.getShelfLifeDays() > 0) {
            batch.setExpiryDate(batch.getProductionDate().plusDays(batch.getShelfLifeDays()));
        }
    }

    private Integer materialShelfLife(Long materialId) {
        BaseMaterial material = materialMapper.selectById(materialId);
        if (material == null || material.getShelfLifeDays() == null || material.getShelfLifeDays() <= 0) {
            return null;
        }
        return material.getShelfLifeDays();
    }

    private String materialName(Long materialId) {
        BaseMaterial material = materialMapper.selectById(materialId);
        return material == null ? String.valueOf(materialId) : material.getName();
    }

    private String nextDocNo() {
        String prefix = "BB" + LocalDate.now().format(DOC_DATE);
        String max = batchMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (StringUtils.hasText(max) && max.length() > prefix.length()) {
            try {
                seq = Integer.parseInt(max.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                seq = 1;
            }
        }
        return prefix + String.format("%03d", seq);
    }
}
