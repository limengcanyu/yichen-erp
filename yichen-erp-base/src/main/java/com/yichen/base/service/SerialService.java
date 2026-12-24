package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.dto.SerialAvailableView;
import com.yichen.base.dto.SerialStockFact;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSerial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSerialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.util.SerialNos;
import com.yichen.framework.config.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 序列号档案服务（M65，对标 SAP 序列号 / Odoo stock.lot 的 serial 用法）
 *
 * <p>两件事：① 维护档案固有属性；② 给单据与库存层提供「这个物料要不要按件管」「这个序列号建过档没有」。
 * **数量事实一律在 inv_stock**，本类只读不写——所以不存在「档案状态与台账不一致」的可能。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SerialService {

    public static final String TRACKING_NONE = "NONE";
    public static final String TRACKING_LOT = "LOT";
    public static final String TRACKING_SERIAL = "SERIAL";

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_FROZEN = "FROZEN";

    public static final String SOURCE_PURCHASE = "PURCHASE";
    public static final String SOURCE_PRODUCTION = "PRODUCTION";
    public static final String SOURCE_ADJUST = "ADJUST";
    public static final String SOURCE_MANUAL = "MANUAL";

    /** 可选号单次上限：超过这个量级说明该用 keyword 收窄，而不是把整仓刷到前端 */
    public static final int MAX_AVAILABLE_LIMIT = 500;

    private final BaseSerialMapper serialMapper;
    private final BaseMaterialMapper materialMapper;

    // ---------------------------------------------------------------- 追踪方式

    /** 物料追踪方式；查不到物料时按 NONE（不追踪），不让一次建档失败挡住业务 */
    public String trackingOf(Long materialId) {
        if (materialId == null) {
            return TRACKING_NONE;
        }
        BaseMaterial material = materialMapper.selectById(materialId);
        if (material == null || !StringUtils.hasText(material.getTracking())) {
            return TRACKING_NONE;
        }
        return material.getTracking();
    }

    public boolean isSerialManaged(Long materialId) {
        return TRACKING_SERIAL.equals(trackingOf(materialId));
    }

    // ---------------------------------------------------------------- 建档

    /**
     * 首次出现即建档（入库时调用）。已存在则什么都不做——**并发下靠唯一索引兜底**，
     * 撞键当作「别人已建好」，不抛给业务（坑 52：靠唯一索引挡重复，但要接住它的异常）。
     */
    public void ensure(Long materialId, String serialNo, String sourceType, String sourceDocNo) {
        if (!StringUtils.hasText(serialNo)) {
            return;
        }
        if (find(materialId, serialNo) != null) {
            return;
        }
        BaseSerial serial = new BaseSerial();
        serial.setMaterialId(materialId);
        serial.setSerialNo(serialNo.trim());
        serial.setSourceType(StringUtils.hasText(sourceType) ? sourceType : SOURCE_MANUAL);
        serial.setSourceDocNo(sourceDocNo);
        serial.setStatus(STATUS_ACTIVE);
        serial.setInspectionStatus("NONE");
        try {
            serialMapper.insert(serial);
        } catch (DuplicateKeyException e) {
            log.debug("序列号 {}/{} 已被并发建档，忽略", materialId, serialNo);
        }
    }

    /** 手工建档（页面新增）：唯一键同物料 + 序列号 */
    public BaseSerial create(BaseSerial form) {
        validate(form, true);
        if (find(form.getMaterialId(), form.getSerialNo()) != null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该物料下已存在序列号 " + form.getSerialNo());
        }
        form.setId(null);
        form.setSerialNo(form.getSerialNo().trim());
        form.setStatus(StringUtils.hasText(form.getStatus()) ? form.getStatus() : STATUS_ACTIVE);
        form.setInspectionStatus(StringUtils.hasText(form.getInspectionStatus()) ? form.getInspectionStatus() : "NONE");
        form.setSourceType(StringUtils.hasText(form.getSourceType()) ? form.getSourceType() : SOURCE_MANUAL);
        serialMapper.insert(form);
        return detail(form.getId());
    }

    /**
     * 修改档案：物料与序列号不允许改（改它等于换一个件，历史流水会失去归属），
     * status 单独走 {@link #changeStatus}（编辑表单不得顺手把冻结改回可用，与批次同一规矩）。
     */
    public BaseSerial update(Long id, BaseSerial form) {
        BaseSerial exist = getById(id);
        form.setId(id);
        form.setMaterialId(null);
        form.setSerialNo(null);
        form.setStatus(null);
        form.setSourceType(null);
        form.setSourceDocNo(null);
        form.setDocNo(null);
        validateDates(form);
        serialMapper.updateById(form);
        return detail(id);
    }

    public BaseSerial changeStatus(Long id, String status) {
        if (!STATUS_ACTIVE.equals(status) && !STATUS_FROZEN.equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号状态只能是 ACTIVE 或 FROZEN");
        }
        BaseSerial exist = getById(id);
        BaseSerial patch = new BaseSerial();
        patch.setId(id);
        patch.setStatus(status);
        serialMapper.updateById(patch);
        return detail(exist.getId());
    }

    public void delete(Long id) {
        BaseSerial exist = getById(id);
        BaseSerial probe = detail(id);
        if (probe.getOnHandQty() != null && probe.getOnHandQty().compareTo(BigDecimal.ZERO) > 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "序列号 " + exist.getSerialNo() + " 还有 " + probe.getOnHandQty().stripTrailingZeros().toPlainString()
                            + " 件在库，不能删除档案");
        }
        serialMapper.deleteById(id);
    }

    // ---------------------------------------------------------------- 查询

    public IPage<BaseSerial> page(long pageNum, long pageSize, Long materialId, String keyword, Boolean inStock) {
        LambdaQueryWrapper<BaseSerial> wrapper = new LambdaQueryWrapper<>();
        if (materialId != null) {
            wrapper.eq(BaseSerial::getMaterialId, materialId);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.like(BaseSerial::getSerialNo, keyword);
        }
        wrapper.orderByDesc(BaseSerial::getCreatedTime);
        IPage<BaseSerial> page = serialMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fill(page.getRecords());
        if (Boolean.TRUE.equals(inStock)) {
            List<BaseSerial> onlyInStock = page.getRecords().stream()
                    .filter(s -> s.getOnHandQty() != null && s.getOnHandQty().signum() > 0)
                    .collect(Collectors.toList());
            page.setRecords(onlyInStock);
        }
        return page;
    }

    public BaseSerial detail(Long id) {
        BaseSerial serial = getById(id);
        fill(List.of(serial));
        return serial;
    }

    public BaseSerial getById(Long id) {
        BaseSerial serial = serialMapper.selectById(id);
        if (serial == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "序列号档案不存在");
        }
        return serial;
    }

    /** 单据行选择器：某物料在某仓还有量的序列号 */
    public List<String> options(Long materialId, Long warehouseId) {
        return serialMapper.selectInStockBatchNos(materialId, warehouseId);
    }

    /**
     * 可选号明细（M67）：给 MES 领料/退料/报废的选择器用，带成本与日期。
     *
     * <p>三种「没得选」的情况一律返回空列表，不抛错（设计 §5.1）：物料不存在、物料不按序列号管理、
     * 该仓没有在库件。客户端据此显示不同文案，不必为每种情况各写一条远程判断。
     */
    public List<SerialAvailableView> availableForIssue(Long materialId, Long warehouseId, String keyword, int limit) {
        if (materialId == null || !isSerialManaged(materialId)) {
            return List.of();
        }
        int capped = Math.max(1, Math.min(limit, MAX_AVAILABLE_LIMIT));
        return serialMapper.selectAvailableForIssue(TenantContext.getTenantId(), materialId, warehouseId,
                keyword == null ? null : keyword.trim(), capped);
    }

    public BaseSerial find(Long materialId, String serialNo) {
        return serialMapper.selectOne(new LambdaQueryWrapper<BaseSerial>()
                .eq(BaseSerial::getMaterialId, materialId)
                .eq(BaseSerial::getSerialNo, serialNo));
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 批量回填派生列（物料编码/名称 + 在库数量与仓库）。
     * 列表、详情、删除守卫都走这里——坑 58：展示字段的每个出口都要回填。
     */
    private void fill(Collection<BaseSerial> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        List<Long> materialIds = records.stream().map(BaseSerial::getMaterialId).distinct().collect(Collectors.toList());
        Map<Long, BaseMaterial> materials = new HashMap<>();
        for (BaseMaterial material : materialMapper.selectBatchIds(materialIds)) {
            materials.put(material.getId(), material);
        }
        Map<String, SerialStockFact> facts = new HashMap<>();
        for (SerialStockFact fact : serialMapper.selectStockFacts(materialIds)) {
            facts.put(fact.getMaterialId() + "#" + fact.getBatchNo(), fact);
        }
        for (BaseSerial serial : records) {
            BaseMaterial material = materials.get(serial.getMaterialId());
            if (material != null) {
                serial.setMaterialCode(material.getCode());
                serial.setMaterialName(material.getName());
            }
            SerialStockFact fact = facts.get(serial.getMaterialId() + "#" + serial.getSerialNo());
            serial.setOnHandQty(fact == null || fact.getOnHandQty() == null ? BigDecimal.ZERO : fact.getOnHandQty());
            serial.setWarehouseId(fact == null ? null : fact.getWarehouseId());
        }
    }

    private void validate(BaseSerial form, boolean creating) {
        if (creating && form.getMaterialId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不能为空");
        }
        if (creating && !StringUtils.hasText(form.getSerialNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号不能为空");
        }
        if (creating && form.getSerialNo().trim().contains(",")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号不能包含逗号");
        }
        if (creating && form.getSerialNo().trim().length() > SerialNos.MAX_LENGTH) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号最多 " + SerialNos.MAX_LENGTH + " 个字符");
        }
        validateDates(form);
    }

    private void validateDates(BaseSerial form) {
        if (form.getProductionDate() != null && form.getWarrantyEnd() != null
                && form.getWarrantyEnd().isBefore(form.getProductionDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "保修到期不能早于生产日期");
        }
    }
}
