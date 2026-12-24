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
    /** 已报废（M70）：终态，只能由序列号处置单写入；再次入库会被 ensure 重置为 ACTIVE */
    public static final String STATUS_SCRAPPED = "SCRAPPED";

    /** 检验结论（M69）：只有这四种；其余一律 10001 */
    public static final String INSPECTION_NONE = "NONE";
    public static final String INSPECTION_PENDING = "PENDING";
    public static final String INSPECTION_PASSED = "PASSED";
    public static final String INSPECTION_FAILED = "FAILED";

    /** 检验不合格生成的冻结原因前缀（M69）：出库报错会原样带出，仓管据此判断是质量原因 */
    public static final String REASON_INSPECTION_FAILED = "检验不合格：";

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
        BaseSerial exist = find(materialId, serialNo);
        if (exist != null) {
            // M70：已报废的号再次入库 = 新一次生命周期（退货返工件、供应商重发同号）。
            // 只能在这里重置：档案页不许手改，处置单只往 SCRAPPED 写。
            if (STATUS_SCRAPPED.equals(exist.getStatus())) {
                resetScrapped(exist);
            }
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

    /**
     * 已报废的号重新入库：状态回 ACTIVE、结论清 NONE、原因清空（M70）。
     *
     * <p>用 {@code LambdaUpdateWrapper} 而不是 {@code updateById}：要把 {@code status_reason} 真正清成 null
     * （坑 16/61）。报废这件事本身留在处置单与 SERIAL_SCRAP 流水里，不靠档案字段记。</p>
     */
    private void resetScrapped(BaseSerial exist) {
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        serialMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<BaseSerial>()
                .eq(BaseSerial::getId, exist.getId())
                .set(BaseSerial::getStatus, STATUS_ACTIVE)
                .set(BaseSerial::getStatusReason, null)
                .set(BaseSerial::getStatusChangedAt, now)
                .set(BaseSerial::getInspectionStatus, INSPECTION_NONE)
                .set(BaseSerial::getInspectionNote, null)
                .set(BaseSerial::getInspectionAt, null)
                .set(BaseSerial::getUpdatedTime, now));
        log.info("序列号 {} 报废后再次入库，档案已重置为可用", exist.getSerialNo());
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
        // 建档一律 NONE（M69）：结论只能由 judgeInspection 判定，否则「手工建档带 FAILED」会绕过自动冻结
        form.setInspectionStatus(INSPECTION_NONE);
        form.setInspectionNote(null);
        form.setInspectionAt(null);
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
        // 检验结论只能走 judgeInspection（M69）：通用编辑若能改它，就等于留了「改字段当检验通过」的口子。
        // 这里置 null 是「不写这一列」（updateById 跳 null，坑 16/61），不是把结论清空
        form.setInspectionStatus(null);
        form.setInspectionNote(null);
        form.setInspectionAt(null);
        validateDates(form);
        serialMapper.updateById(form);
        return detail(id);
    }

    /**
     * 冻结 / 解冻（M68）：状态变更必须说明原因。
     *
     * <p>冻结时原因的必填不是形式主义——出库被拒时，报错要能直接告诉业务员「找谁、为什么」。
     * 解冻时原因选填；不填就把说明清空（{@code status_reason} 表达的是「当前状态为什么是这样」，
     * 解冻了还留着冻结原因会误导下一次判断）。</p>
     *
     * <p>用 {@code LambdaUpdateWrapper} 而不是 {@code updateById}：解冻要把 {@code status_reason}
     * 真正清成 null，而 {@code updateById} 会跳过 null 字段（坑 16/61）。</p>
     */
    public BaseSerial changeStatus(Long id, String status, String reason) {
        if (!STATUS_ACTIVE.equals(status) && !STATUS_FROZEN.equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号状态只能是 ACTIVE 或 FROZEN");
        }
        BaseSerial exist = getById(id);
        if (STATUS_SCRAPPED.equals(exist.getStatus())) {
            // 报废是终态（M70）：档案页不许手改，否则「已报废」就成了可随意涂改的标签
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "序列号 " + exist.getSerialNo() + " 已报废，不能再改冻结状态；需复用请走采购/生产入库（入库会自动重置档案）");
        }
        String why = reason == null ? null : reason.trim();
        if (STATUS_FROZEN.equals(status) && !StringUtils.hasText(why)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "冻结序列号 " + exist.getSerialNo() + " 必须填写原因");
        }
        // 放行一件被判不合格的货，是全链路里风险最高的动作（M69 D8）：必须写清「谁批准、凭什么」。
        // 只对「当前 FROZEN → 转 ACTIVE」校验，重复置 ACTIVE 不受影响
        boolean unfreeze = STATUS_ACTIVE.equals(status) && STATUS_FROZEN.equals(exist.getStatus());
        if (unfreeze && INSPECTION_FAILED.equals(exist.getInspectionStatus()) && !StringUtils.hasText(why)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "序列号 " + exist.getSerialNo() + " 的检验结论是不合格，放行必须填写原因（谁批准、凭什么）");
        }
        if (why != null && why.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "原因不能超过 200 字");
        }
        serialMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<BaseSerial>()
                .eq(BaseSerial::getId, id)
                .set(BaseSerial::getStatus, status)
                .set(BaseSerial::getStatusReason, StringUtils.hasText(why) ? why : null)
                .set(BaseSerial::getStatusChangedAt, java.time.LocalDateTime.now())
                .set(BaseSerial::getUpdatedTime, java.time.LocalDateTime.now()));
        return detail(exist.getId());
    }

    /**
     * 检验结论判定（M69，{@code docs/serial-inspection-design.md}）。
     *
     * <p>结论只有四种，语义按「谁能出库」定：<b>FAILED 自动冻结</b>（复用 M68 的 30006），
     * PASSED 只写结论、<b>不自动解冻</b>（解冻是责任动作，否则「判合格」就是一条绕过冻结的路），
     * PENDING 不拦出库（本项目没有质检库存类别，拦了等于入库即停摆）。</p>
     *
     * <p>结论与冻结在<b>同一条 UPDATE</b> 里写：分两次会让出库线程读到「结论已 FAILED、状态还 ACTIVE」
     * 的窗口（D12）。已有冻结原因不被覆盖——人工冻结那句「客户投诉待判定」往往正在处理中。</p>
     */
    public BaseSerial judgeInspection(Long id, String status, String note) {
        String verdict = status == null ? null : status.trim().toUpperCase();
        if (!INSPECTION_NONE.equals(verdict) && !INSPECTION_PENDING.equals(verdict)
                && !INSPECTION_PASSED.equals(verdict) && !INSPECTION_FAILED.equals(verdict)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "检验结论只能是 NONE / PENDING / PASSED / FAILED");
        }
        BaseSerial exist = getById(id);
        String remark = note == null ? null : note.trim();
        if (StringUtils.hasText(remark) && remark.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "说明不能超过 200 字");
        }
        boolean failed = INSPECTION_FAILED.equals(verdict);
        if (failed && !StringUtils.hasText(remark)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "判定不合格必须写清原因（会作为冻结原因带给出库报错）");
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<BaseSerial> wrapper =
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<BaseSerial>()
                        .eq(BaseSerial::getId, id)
                        .set(BaseSerial::getInspectionStatus, verdict)
                        .set(BaseSerial::getInspectionNote, StringUtils.hasText(remark) ? remark : null)
                        .set(BaseSerial::getInspectionAt, now)
                        .set(BaseSerial::getUpdatedTime, now);
        if (failed && !STATUS_FROZEN.equals(exist.getStatus())) {
            wrapper.set(BaseSerial::getStatus, STATUS_FROZEN)
                    .set(BaseSerial::getStatusReason, REASON_INSPECTION_FAILED + remark)
                    .set(BaseSerial::getStatusChangedAt, now);
        }
        int rows = serialMapper.update(null, wrapper);
        if (rows == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "序列号不存在或已被删除");
        }
        log.info("序列号 {} 检验结论判为 {}（说明：{}）", exist.getSerialNo(), verdict, remark);
        return detail(id);
    }

    /**
     * 出库/盘亏前的件级守卫（M68）：冻结件与无档案件一律拒绝。
     *
     * <p>挂在库存层的公共闸上（{@code InventoryService.assertSerialOutbound} 与 {@code doAdjustQty}），
     * 而不是各单据服务里各写一遍——出库有销售/委外/退货/调拨/手工/盘点六条路径，逐条写必漏。</p>
     */
    public void assertReleasable(Long materialId, String serialNo) {
        assertReleasable(materialId, serialNo, false, "出库");
    }

    public void assertReleasable(Long materialId, String serialNo, boolean allowFrozen) {
        assertReleasable(materialId, serialNo, allowFrozen, "出库");
    }

    /**
     * @param allowFrozen 放行冻结件但不放行已报废水：只有序列号处置单的报废出库会传 true（M70 D13）
     * @param action      用于报错文案分流（「出库」/「盘亏」），同一个守卫挂在不同动作上时用户才看得懂
     */
    public void assertReleasable(Long materialId, String serialNo, boolean allowFrozen, String action) {
        if (!isSerialManaged(materialId)) {
            return;
        }
        BaseSerial serial = find(materialId, serialNo);
        if (serial == null) {
            // 没档案 = 这个号从没入过库，冻结无从谈起；「能不能出库」仍交给下游既有的库存校验
            // （报 30001 库存不足），这里不抢语义，否则会改掉 M65 定下的错误码契约
            return;
        }
        if (STATUS_SCRAPPED.equals(serial.getStatus())) {
            // 报废件一律拦（含处置单自己的重复审核）：一个号只报废一次
            String reason = serial.getStatusReason() == null ? "未填" : serial.getStatusReason();
            throw new BusinessException(ErrorCode.SERIAL_FROZEN,
                    "序列号 " + serialNo + " 已报废（原因：" + reason + "），不能再" + action
                            + ("出库".equals(action) ? "；确需复用请走采购/生产入库（入库会自动重置档案）" : "；盘亏已由处置单处理，不要再走盘点"));
        }
        if (!allowFrozen && STATUS_FROZEN.equals(serial.getStatus())) {
            throw new BusinessException(ErrorCode.SERIAL_FROZEN,
                    "序列号 " + serialNo + " 已冻结（原因：" + (serial.getStatusReason() == null ? "未填" : serial.getStatusReason())
                            + "，冻结于 " + (serial.getStatusChangedAt() == null ? "未知时间"
                            : serial.getStatusChangedAt().toLocalDate()) + "），不能" + action + "；"
                            + "确需动用请先在「序列号档案」解冻");
        }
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
