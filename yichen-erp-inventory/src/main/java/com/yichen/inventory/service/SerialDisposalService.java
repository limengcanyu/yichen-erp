package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSerial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSerialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.base.service.SerialService;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ApprovalBizType;
import com.yichen.common.spi.StockAdjustVoucherPort;
import com.yichen.inventory.dto.SerialDisposalCandidate;
import com.yichen.inventory.dto.SerialDisposalRequest;
import com.yichen.inventory.dto.SerialDisposalResponse;
import com.yichen.inventory.entity.InvSerialDisposal;
import com.yichen.inventory.entity.InvSerialDisposalItem;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvSerialDisposalItemMapper;
import com.yichen.inventory.mapper.InvSerialDisposalMapper;
import com.yichen.inventory.mapper.InvStockMapper;
import com.yichen.workflow.service.ApprovalEngine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 序列号处置单（M70）：给「检验判了不合格」的件一条正规出口。
 *
 * <p>两种方式，语义完全不同：</p>
 * <ul>
 *   <li><b>SCRAP 报废</b>：逐件出库（流水 {@code SERIAL_SCRAP}）→ 记一张凭证（借 6602 / 贷 1405）→ 档案置 SCRAPPED。
 *       出库走 {@link InventoryService#decreaseTx}，所以库存不足、件不在该仓一律由 30001 挡，本类不另算量。</li>
 *   <li><b>CONCEDE 让步接收</b>：不动库存，只把档案放行（FROZEN → ACTIVE）。检验结论<b>保持 FAILED</b>——
 *       「让步」是接受这批货，不是把它判成合格（D6）。</li>
 * </ul>
 *
 * <p>为什么只有检验不合格的件能进来（D3）：处置是「质量判定的后续动作」，没有判定就没有处置的依据；
 * 人工冻结的件走「解冻」就够了，不需要一张会被审批卡住的单。</p>
 *
 * <p>设计见 {@code docs/serial-disposal-design.md}。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SerialDisposalService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    public static final String TYPE_SCRAP = "SCRAP";
    public static final String TYPE_CONCEDE = "CONCEDE";

    private static final String STATUS_DRAFT = "DRAFT";
    private static final String STATUS_SUBMITTED = "SUBMITTED";
    private static final String STATUS_APPROVED = "APPROVED";
    private static final String STATUS_REJECTED = "REJECTED";

    /** 候选列表上限：不合格件本来就不该成千上万，超过这个量说明该按物料/关键字收窄 */
    private static final int CANDIDATE_LIMIT = 500;

    private final InvSerialDisposalMapper disposalMapper;
    private final InvSerialDisposalItemMapper itemMapper;
    private final InvStockMapper stockMapper;
    private final BaseSerialMapper serialMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InventoryService inventoryService;
    private final ApprovalEngine approvalEngine;
    /** 报废记账（M70）：finance 未装时降级为只改台账，不启动失败 */
    private final ObjectProvider<StockAdjustVoucherPort> adjustVoucherPort;

    private static final String BIZ = ApprovalBizType.INV_SERIAL_DISPOSAL;

    // ---------------------------------------------------------------- 查询

    public IPage<InvSerialDisposal> page(long pageNum, long pageSize, String keyword, String status,
                                        String disposalType) {
        LambdaQueryWrapper<InvSerialDisposal> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.like(InvSerialDisposal::getDocNo, keyword);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(InvSerialDisposal::getStatus, status);
        }
        if (StringUtils.hasText(disposalType)) {
            wrapper.eq(InvSerialDisposal::getDisposalType, disposalType);
        }
        wrapper.orderByDesc(InvSerialDisposal::getCreatedTime);
        return disposalMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public SerialDisposalResponse detail(Long id) {
        InvSerialDisposal disposal = requireDisposal(id);
        List<InvSerialDisposalItem> items = itemsOf(id);
        SerialDisposalResponse resp = SerialDisposalResponse.of(disposal, items);
        BaseWarehouse warehouse = disposal.getWarehouseId() == null ? null
                : warehouseMapper.selectById(disposal.getWarehouseId());
        resp.setWarehouseName(warehouse == null ? null : warehouse.getName());
        resp.setDisposalTypeName(typeName(disposal.getDisposalType()));
        return resp;
    }

    /**
     * 可处置的不合格件（M70）：检验结论 FAILED、未报废、仍在库、且没被在途处置单占用。
     *
     * <p>「在库」按 {@code inv_stock.quantity > 0} 判，不给「账上没有的件」建单——那类单一定在审核时
     * 报 30001，不如一开始就不让选。</p>
     */
    public List<SerialDisposalCandidate> failedSerials(Long materialId, Long warehouseId, String keyword) {
        LambdaQueryWrapper<BaseSerial> wrapper = new LambdaQueryWrapper<BaseSerial>()
                .eq(BaseSerial::getInspectionStatus, SerialService.INSPECTION_FAILED)
                .ne(BaseSerial::getStatus, SerialService.STATUS_SCRAPPED);
        if (materialId != null) {
            wrapper.eq(BaseSerial::getMaterialId, materialId);
        }
        if (StringUtils.hasText(keyword)) {
            wrapper.like(BaseSerial::getSerialNo, keyword.trim());
        }
        wrapper.orderByDesc(BaseSerial::getInspectionAt).last("LIMIT " + CANDIDATE_LIMIT);
        List<BaseSerial> serials = serialMapper.selectList(wrapper);
        if (serials.isEmpty()) {
            return List.of();
        }
        // 在库量：一次性取这批物料的全部有量批次，再按「批次号 = 序列号」在内存里配（M65 起序列号即批次）
        List<Long> materialIds = serials.stream().map(BaseSerial::getMaterialId).distinct().collect(Collectors.toList());
        Map<String, InvStock> stockIndex = new HashMap<>();
        for (InvStock stock : stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .in(InvStock::getMaterialId, materialIds)
                .gt(InvStock::getQuantity, BigDecimal.ZERO))) {
            stockIndex.put(stock.getMaterialId() + "#" + stock.getBatchNo(), stock);
        }
        Set<Long> busySerialIds = busySerialIds(serials.stream().map(BaseSerial::getId).collect(Collectors.toList()));
        Map<Long, BaseMaterial> materials = materialMap(materialIds);
        Map<Long, BaseWarehouse> warehouses = warehouseMap();

        List<SerialDisposalCandidate> result = new ArrayList<>();
        for (BaseSerial serial : serials) {
            InvStock stock = stockIndex.get(serial.getMaterialId() + "#" + serial.getSerialNo());
            if (stock == null || busySerialIds.contains(serial.getId())) {
                continue;
            }
            if (warehouseId != null && !warehouseId.equals(stock.getWarehouseId())) {
                continue;
            }
            SerialDisposalCandidate row = new SerialDisposalCandidate();
            row.setSerialId(serial.getId());
            row.setMaterialId(serial.getMaterialId());
            BaseMaterial material = materials.get(serial.getMaterialId());
            if (material != null) {
                row.setMaterialCode(material.getCode());
                row.setMaterialName(material.getName());
            }
            row.setSerialNo(serial.getSerialNo());
            row.setStatus(serial.getStatus());
            row.setStatusReason(serial.getStatusReason());
            row.setInspectionNote(serial.getInspectionNote());
            row.setInspectionAt(serial.getInspectionAt());
            row.setWarehouseId(stock.getWarehouseId());
            BaseWarehouse warehouse = warehouses.get(stock.getWarehouseId());
            row.setWarehouseName(warehouse == null ? null : warehouse.getName());
            row.setOnHandQty(stock.getQuantity());
            result.add(row);
        }
        return result;
    }

    // ---------------------------------------------------------------- 建单 / 改单

    @Transactional
    public InvSerialDisposal create(SerialDisposalRequest req) {
        InvSerialDisposal disposal = new InvSerialDisposal();
        applyHeader(disposal, req, true);
        disposal.setStatus(STATUS_DRAFT);
        disposal.setDocNo(generateDocNo());
        disposalMapper.insert(disposal);
        writeItems(disposal, req);
        return disposal;
    }

    @Transactional
    public InvSerialDisposal update(Long id, SerialDisposalRequest req) {
        InvSerialDisposal disposal = requireDisposal(id);
        if (!STATUS_DRAFT.equals(disposal.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的处置单才能修改");
        }
        applyHeader(disposal, req, false);
        // 头部用 wrapper 更新：warehouse_id / reason / remark 都可能被改，disposal_type 也要能换
        disposalMapper.update(null, new LambdaUpdateWrapper<InvSerialDisposal>()
                .eq(InvSerialDisposal::getId, id)
                .set(InvSerialDisposal::getDisposalType, disposal.getDisposalType())
                .set(InvSerialDisposal::getWarehouseId, disposal.getWarehouseId())
                .set(InvSerialDisposal::getReason, disposal.getReason())
                .set(InvSerialDisposal::getRemark, disposal.getRemark())
                .set(InvSerialDisposal::getUpdatedTime, LocalDateTime.now()));
        itemMapper.delete(new LambdaQueryWrapper<InvSerialDisposalItem>()
                .eq(InvSerialDisposalItem::getDisposalId, id));
        writeItems(disposal, req);
        return disposal;
    }

    @Transactional
    public void delete(Long id) {
        InvSerialDisposal disposal = requireDisposal(id);
        if (!STATUS_DRAFT.equals(disposal.getStatus()) && !STATUS_REJECTED.equals(disposal.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或被驳回的处置单才能删除");
        }
        itemMapper.delete(new LambdaQueryWrapper<InvSerialDisposalItem>()
                .eq(InvSerialDisposalItem::getDisposalId, id));
        disposalMapper.deleteById(id);
    }

    // ---------------------------------------------------------------- 审核

    /**
     * 「审核」按钮：草稿先按规则起流程（命中则挂 SUBMITTED 等审），已提交则完成我这一步。
     * 没配规则时仍是点一次直接处置，既有链路不受影响。
     */
    @Transactional
    public void approve(Long id) {
        InvSerialDisposal disposal = requireDisposal(id);
        if (STATUS_SUBMITTED.equals(disposal.getStatus())) {
            approvalEngine.approve(BIZ, id, null);
            return;
        }
        if (!STATUS_DRAFT.equals(disposal.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的处置单才能审核");
        }
        if (!approvalEngine.start(BIZ, id, disposal.getDocNo(), estimateAmount(disposal),
                ApprovalBizType.SOURCE_MANUAL)) {
            markApproved(id);
            return;
        }
        disposal.setStatus(STATUS_SUBMITTED);
        disposalMapper.updateById(disposal);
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
        InvSerialDisposal disposal = requireDisposal(id);
        if (!STATUS_SUBMITTED.equals(disposal.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有待审批的处置单才能驳回");
        }
        disposal.setStatus(STATUS_REJECTED);
        disposal.setAuditorId(currentUserId());
        disposal.setAuditTime(LocalDateTime.now());
        disposalMapper.updateById(disposal);
    }

    /**
     * 审核通过：报废逐件出库 + 记一张凭证，让步接收只放行档案。
     *
     * <p>顺序刻意是「先出库、再改档案」：出库失败（件不在该仓 / 已被别人处理）整单回滚，
     * 档案一个都不会被改成 SCRAPPED——反过来会出现「号报废了、库存还在」。</p>
     */
    @Transactional
    public void markApproved(Long id) {
        InvSerialDisposal disposal = requireDisposal(id);
        if (!STATUS_DRAFT.equals(disposal.getStatus()) && !STATUS_SUBMITTED.equals(disposal.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿或待审批状态的处置单才能审核");
        }
        List<InvSerialDisposalItem> items = itemsOf(id);
        if (items.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置单没有明细");
        }
        String type = disposal.getDisposalType();
        BigDecimal totalCost = BigDecimal.ZERO;
        if (TYPE_SCRAP.equals(type)) {
            for (InvSerialDisposalItem item : items) {
                InvTransaction flow = inventoryService.decreaseTx(item.getMaterialId(), disposal.getWarehouseId(),
                        item.getSerialNo(), BigDecimal.ONE,
                        InventoryService.TRANS_SERIAL_SCRAP, BIZ, disposal.getId(), disposal.getDocNo());
                BigDecimal cost = flow == null || flow.getCostAmount() == null
                        ? BigDecimal.ZERO : flow.getCostAmount().abs();
                item.setCostAmount(cost);
                itemMapper.updateById(item);
                totalCost = totalCost.add(cost);
                markSerialScrapped(item, disposal);
            }
        } else if (TYPE_CONCEDE.equals(type)) {
            for (InvSerialDisposalItem item : items) {
                markSerialConceded(item, disposal);
            }
        } else {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "未知的处置方式：" + type);
        }
        // 记账与出库同事务：期间已关账会抛 30004，整单回滚
        postScrapVoucher(disposal, totalCost);

        disposal.setStatus(STATUS_APPROVED);
        disposal.setAuditorId(currentUserId());
        disposal.setAuditTime(LocalDateTime.now());
        disposalMapper.updateById(disposal);
        log.info("处置单 {} 审核通过（{}，{} 件，合计成本 {}）", disposal.getDocNo(), type, items.size(), totalCost);
    }

    // ---------------------------------------------------------------- 内部

    private void applyHeader(InvSerialDisposal disposal, SerialDisposalRequest req, boolean creating) {
        String type = req.getDisposalType() == null ? null : req.getDisposalType().trim().toUpperCase();
        if (!TYPE_SCRAP.equals(type) && !TYPE_CONCEDE.equals(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置方式只能是 SCRAP（报废）或 CONCEDE（让步接收）");
        }
        if (req.getWarehouseId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置仓库不能为空");
        }
        BaseWarehouse warehouse = warehouseMapper.selectById(req.getWarehouseId());
        if (warehouse == null || !"ENABLED".equals(warehouse.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在或已停用");
        }
        String reason = req.getReason() == null ? null : req.getReason().trim();
        if (!StringUtils.hasText(reason)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置原因不能为空（报废或让步都得说清责任）");
        }
        if (reason.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置原因不能超过 200 字");
        }
        String remark = req.getRemark() == null ? null : req.getRemark().trim();
        if (remark != null && remark.length() > 200) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "备注不能超过 200 字");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置明细不能为空");
        }
        disposal.setDisposalType(type);
        disposal.setWarehouseId(req.getWarehouseId());
        disposal.setReason(reason);
        disposal.setRemark(StringUtils.hasText(remark) ? remark : null);
        if (creating) {
            disposal.setStatus(STATUS_DRAFT);
        }
    }

    /**
     * 写明细：物料与序列号一律按档案回填，前端传的号与物料不信（D3）。
     * 同一件在一张单里只允许出现一次；已在别的在途单里的件直接拒——两个单审同一件会让第二次出库
     * 报 30001（库存已被扣掉），不如建单时就说清楚是谁占着（D13）。
     */
    private void writeItems(InvSerialDisposal disposal, SerialDisposalRequest req) {
        List<Long> serialIds = req.getItems().stream()
                .map(SerialDisposalRequest.Item::getSerialId)
                .collect(Collectors.toList());
        if (serialIds.contains(null)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置明细的序列号不能为空");
        }
        Set<Long> unique = new LinkedHashSet<>(serialIds);
        if (unique.size() != serialIds.size()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "同一件不能在一张处置单里重复出现");
        }
        Map<Long, BaseSerial> serials = new HashMap<>();
        for (BaseSerial serial : serialMapper.selectBatchIds(unique)) {
            serials.put(serial.getId(), serial);
        }
        Map<Long, String> running = busyDisposalDocs(unique, disposal.getId());
        for (SerialDisposalRequest.Item reqItem : req.getItems()) {
            BaseSerial serial = serials.get(reqItem.getSerialId());
            if (serial == null) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "序列号档案不存在：id=" + reqItem.getSerialId());
            }
            if (!SerialService.INSPECTION_FAILED.equals(serial.getInspectionStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "序列号 " + serial.getSerialNo() + " 的检验结论不是不合格，不能处置（人工冻结请直接解冻）");
            }
            if (SerialService.STATUS_SCRAPPED.equals(serial.getStatus())) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "序列号 " + serial.getSerialNo() + " 已报废");
            }
            String busyDoc = running.get(serial.getId());
            if (busyDoc != null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "序列号 " + serial.getSerialNo() + " 已在处置单 " + busyDoc + " 中，等那张单审完再处理");
            }
            InvSerialDisposalItem item = new InvSerialDisposalItem();
            item.setDisposalId(disposal.getId());
            item.setMaterialId(serial.getMaterialId());
            item.setSerialId(serial.getId());
            item.setSerialNo(serial.getSerialNo());
            if (StringUtils.hasText(reqItem.getRemark())) {
                item.setRemark(reqItem.getRemark().trim());
            }
            itemMapper.insert(item);
        }
    }

    /**
     * 这批件里哪些已被别的单（草稿/待审批）占着：返回 serialId → 单号。
     * 没有数据库级唯一约束兜这件事（要放开部分唯一索引口径），所以只做应用层校验——
     * 并发撞上时下游库存校验会挡住第二张单（坑 52 同款判断）。
     */
    private Map<Long, String> busyDisposalDocs(Collection<Long> serialIds, Long excludeDisposalId) {
        Map<Long, String> result = new HashMap<>();
        if (serialIds == null || serialIds.isEmpty()) {
            return result;
        }
        List<InvSerialDisposalItem> items = itemMapper.selectList(new LambdaQueryWrapper<InvSerialDisposalItem>()
                .in(InvSerialDisposalItem::getSerialId, serialIds)
                .ne(excludeDisposalId != null, InvSerialDisposalItem::getDisposalId, excludeDisposalId));
        if (items.isEmpty()) {
            return result;
        }
        List<Long> disposalIds = items.stream().map(InvSerialDisposalItem::getDisposalId).distinct()
                .collect(Collectors.toList());
        Map<Long, String> docNos = new HashMap<>();
        for (InvSerialDisposal disposal : disposalMapper.selectBatchIds(disposalIds)) {
            if (STATUS_DRAFT.equals(disposal.getStatus()) || STATUS_SUBMITTED.equals(disposal.getStatus())) {
                docNos.put(disposal.getId(), disposal.getDocNo());
            }
        }
        for (InvSerialDisposalItem item : items) {
            String docNo = docNos.get(item.getDisposalId());
            if (docNo != null) {
                result.put(item.getSerialId(), docNo);
            }
        }
        return result;
    }

    private Set<Long> busySerialIds(Collection<Long> serialIds) {
        return busyDisposalDocs(serialIds, null).keySet();
    }

    /** 报废：档案置 SCRAPPED + 写原因。不走 changeStatus——那是「冻结/解冻」的入口，不接受终态 */
    private void markSerialScrapped(InvSerialDisposalItem item, InvSerialDisposal disposal) {
        LocalDateTime now = LocalDateTime.now();
        int rows = serialMapper.update(null, new LambdaUpdateWrapper<BaseSerial>()
                .eq(BaseSerial::getId, item.getSerialId())
                .set(BaseSerial::getStatus, SerialService.STATUS_SCRAPPED)
                .set(BaseSerial::getStatusReason, "报废：" + disposal.getReason() + "（" + disposal.getDocNo() + "）")
                .set(BaseSerial::getStatusChangedAt, now)
                .set(BaseSerial::getUpdatedTime, now));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "序列号 " + item.getSerialNo() + " 档案已被删除，整单不能审核");
        }
    }

    /**
     * 让步接收：档案从 FROZEN 放回 ACTIVE，{@code status_reason} 记「谁批准、凭什么」。
     * 检验结论**保持 FAILED**——这批货仍然是不合格品，只是被接受了（D6）。
     */
    private void markSerialConceded(InvSerialDisposalItem item, InvSerialDisposal disposal) {
        LocalDateTime now = LocalDateTime.now();
        int rows = serialMapper.update(null, new LambdaUpdateWrapper<BaseSerial>()
                .eq(BaseSerial::getId, item.getSerialId())
                .set(BaseSerial::getStatus, SerialService.STATUS_ACTIVE)
                .set(BaseSerial::getStatusReason,
                        "让步接收：" + disposal.getReason() + "（" + disposal.getDocNo() + "）")
                .set(BaseSerial::getStatusChangedAt, now)
                .set(BaseSerial::getUpdatedTime, now));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "序列号 " + item.getSerialNo() + " 档案已被删除，整单不能审核");
        }
    }

    /**
     * 报废记账：借 6602 管理费用 / 贷 1405 库存商品，与盘亏同口径。
     *
     * <p>0 金额（件没有成本价）不生成凭证——{@code FinanceService.post} 会以「每条分录必须有正数金额」
     * 拒掉整张单，报废就永远过不去（坑 35/45）。</p>
     */
    private void postScrapVoucher(InvSerialDisposal disposal, BigDecimal amount) {
        if (amount == null || amount.signum() == 0) {
            return;
        }
        adjustVoucherPort.ifAvailable(port -> port.postAdjust(new StockAdjustVoucherPort.StockAdjustVoucher(
                BIZ, disposal.getId(), disposal.getDocNo(), LocalDate.now(),
                amount, false, "序列号报废")));
    }

    /**
     * 审批门槛金额：按「结存成本 × 件数」估算，只喂给审批规则分档，不落库（D7）。
     * 真实记账金额以审核时出库流水的 cost_amount 为准——两者可能不同（审核前动过成本重估）。
     */
    private BigDecimal estimateAmount(InvSerialDisposal disposal) {
        List<InvSerialDisposalItem> items = itemsOf(disposal.getId());
        if (items.isEmpty()) {
            return BigDecimal.ZERO;
        }
        List<Long> materialIds = items.stream().map(InvSerialDisposalItem::getMaterialId).distinct()
                .collect(Collectors.toList());
        Map<String, BigDecimal> prices = new HashMap<>();
        for (InvStock stock : stockMapper.selectList(new LambdaQueryWrapper<InvStock>()
                .in(InvStock::getMaterialId, materialIds)
                .eq(InvStock::getWarehouseId, disposal.getWarehouseId()))) {
            prices.put(stock.getMaterialId() + "#" + stock.getBatchNo(),
                    stock.getCostPrice() == null ? BigDecimal.ZERO : stock.getCostPrice());
        }
        BigDecimal total = BigDecimal.ZERO;
        for (InvSerialDisposalItem item : items) {
            BigDecimal price = prices.get(item.getMaterialId() + "#" + item.getSerialNo());
            total = total.add(price == null ? BigDecimal.ZERO : price);
        }
        return total;
    }

    private List<InvSerialDisposalItem> itemsOf(Long disposalId) {
        return itemMapper.selectList(new LambdaQueryWrapper<InvSerialDisposalItem>()
                .eq(InvSerialDisposalItem::getDisposalId, disposalId)
                .orderByAsc(InvSerialDisposalItem::getId));
    }

    private InvSerialDisposal requireDisposal(Long id) {
        InvSerialDisposal disposal = disposalMapper.selectById(id);
        if (disposal == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "处置单不存在");
        }
        return disposal;
    }

    private String typeName(String type) {
        if (TYPE_SCRAP.equals(type)) {
            return "报废";
        }
        if (TYPE_CONCEDE.equals(type)) {
            return "让步接收";
        }
        return type;
    }

    private Map<Long, BaseMaterial> materialMap(List<Long> materialIds) {
        Map<Long, BaseMaterial> map = new HashMap<>();
        if (materialIds == null || materialIds.isEmpty()) {
            return map;
        }
        for (BaseMaterial material : materialMapper.selectBatchIds(new HashSet<>(materialIds))) {
            map.put(material.getId(), material);
        }
        return map;
    }

    private Map<Long, BaseWarehouse> warehouseMap() {
        Map<Long, BaseWarehouse> map = new HashMap<>();
        for (BaseWarehouse warehouse : warehouseMapper.selectList(null)) {
            map.put(warehouse.getId(), warehouse);
        }
        return map;
    }

    /** 处置单号：SD + yyyyMMdd + 3 位流水 */
    private String generateDocNo() {
        String prefix = "SD" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        InvSerialDisposal max = disposalMapper.selectOne(new LambdaQueryWrapper<InvSerialDisposal>()
                .likeRight(InvSerialDisposal::getDocNo, prefix)
                .orderByDesc(InvSerialDisposal::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(prefix.length())) + 1;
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
}
