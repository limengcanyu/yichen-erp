package com.yichen.openapi.service;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ProductionVoucherPort;
import com.yichen.inventory.dto.QualityTag;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 开放平台库存写接口（MES 二期）：完工入库 / 委外领料出库。
 *
 * 幂等语义：请求体携带 idempotencyKey，签名覆盖其完整 body（过滤器计算 bodyHash）。
 * 同一 appKey + idemKey 只处理一次：
 *   - 命中 SUCCESS：直接返回缓存结果，不重复变动库存（idempotent=true）；
 *   - 命中 PROCESSING：并发处理中，返回 40002 让客户端重试；
 *   - 内容指纹不同：返回 40001，防止幂等键被挪作他用。
 * 幂等记录与库存变动在同一事务内：库存不足抛错时整单回滚，幂等记录一并回滚，允许重试。
 * 幂等细节已抽到 {@link OpenApiIdempotencySupport}，供质量放行等新接口共用。
 */
@Service
@RequiredArgsConstructor
public class OpenApiWriteService {

    public static final String API_INBOUND = "inventory:inbound";
    public static final String API_OUTBOUND = "inventory:outbound";

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final OpenApiIdempotencySupport idempotency;
    private final InventoryService inventoryService;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final InvTransactionMapper transactionMapper;
    /**
     * 生产出入库记账出口（M41）。用 ObjectProvider 懒取：finance 未装配时（单模块切片测试）
     * 降级为「只动库存不记账」，不能因为缺一个可选依赖就启动失败（与 CostAdjustVoucherPort 同款）。
     */
    private final ObjectProvider<ProductionVoucherPort> productionVoucherPort;

    @Transactional
    public StockWriteResponse write(String appKey, String api, StockWriteRequest req, String requestHash) {
        validate(appKey, api, req, requestHash);

        SysOpenIdempotency record = idempotency.begin(api, appKey, req.getIdempotencyKey(), requestHash,
                generateDocNo(api), buildRemark(req));
        if (idempotency.isReplay(record)) {
            StockWriteResponse cached = idempotency.cachedAs(record, StockWriteResponse.class);
            cached.setIdempotent(true);
            return cached;
        }
        String bizNo = record.getDocNo();

        // 库存流水的来源单号优先用调用方外部单号（如 MES 工单号），便于跨系统反查；
        // 没有外部单号时退回内部单号。响应里的 bizNo 仍是 ERP 内部单号。
        String sourceNo = StringUtils.hasText(req.getExternalNo()) ? req.getExternalNo() : bizNo;

        BigDecimal balance;
        String outBatchNos = null;
        // M21-A：成本随响应回传（出库取跨批加权，入库取落账价），调用方不用再猜
        BigDecimal unitCost;
        BigDecimal costAmount;
        if (API_INBOUND.equals(api)) {
            // 未传价格时沿用当前结存成本：MES 领料红冲只知道数量、不知道成本，
            // 若按 0 入账会把移动加权成本直接稀释，账面金额凭空变小。
            BigDecimal price = req.getPrice();
            // M22-A：完工入库按工单实际成本定价。MES 传的是「总额」而不是单价——
            // 两边各算一次单价必然舍入出两个数，金额对不上；这里除一次、尾差后头留痕。
            // M22-C：材料 / 人工 / 制造费用三项合计定价，任一项缺失按 0（人工未归集是常态，不该阻断入库）
            String costRemark = null;
            BigDecimal workOrderCost = sumWorkOrderCost(req);
            if (price == null && workOrderCost != null
                    && workOrderCost.compareTo(BigDecimal.ZERO) > 0
                    && req.getQuantity() != null && req.getQuantity().compareTo(BigDecimal.ZERO) > 0) {
                price = workOrderCost.divide(req.getQuantity(), 4, RoundingMode.HALF_UP);
                BigDecimal booked = price.multiply(req.getQuantity());
                BigDecimal diff = booked.subtract(workOrderCost).abs();
                costRemark = costBreakdown(req);
                if (diff.compareTo(new BigDecimal("0.01")) >= 0) {
                    costRemark += "，入账 " + booked.stripTrailingZeros().toPlainString()
                            + "（尾差 " + booked.subtract(workOrderCost).stripTrailingZeros().toPlainString() + "）";
                }
            }
            // 退料/红冲带原出库单号时按原发料成本回冲，避免结存成本在这期间变过而把价差灌进存货金额
            if (price == null && StringUtils.hasText(req.getSourceBizNo())) {
                price = inventoryService.findOutboundUnitCost(req.getSourceBizNo(), req.getMaterialId(),
                        req.getWarehouseId());
            }
            if (price == null) {
                // 沿用成本优先取该批次自己的结存成本，批次还没建账时才退回 DEFAULT 桶
                // （M16 起同一物料各批次成本独立，跨批次沿用会把 A 批成本灌进 B 批）
                String batch = InventoryService.normalizeBatch(req.getBatchNo());
                InvStock current = inventoryService.getStock(req.getMaterialId(), req.getWarehouseId(), batch);
                if (current == null) {
                    current = inventoryService.getStock(req.getMaterialId(), req.getWarehouseId());
                }
                price = current == null || current.getCostPrice() == null ? BigDecimal.ZERO : current.getCostPrice();
            }
            // 质量结论既做流水标记也决定库存状态（M14 起 UNQUALIFIED 落质检库存）：
            // 不合格品照常入库、账实先对上，出库时由库存状态拦住；放行由 M15 的判定回写自动完成
            QualityTag qualityTag = new QualityTag(req.getQualityStatus(), req.getInspectionNo());
            // M16-C：批次属性一并落档案（生产/失效日期、供应商批号），FEFO 与过期守卫才有数据
            // 质量标签重载只有 plain batchNo，这里先直接走带 BatchInfo 的重载再补质量列
            inventoryService.increaseForLine(req.getMaterialId(), req.getWarehouseId(),
                    new com.yichen.inventory.dto.BatchInfo(req.getBatchNo(), req.getSupplierBatchNo(),
                            req.getProductionDate(), req.getExpiryDate(), req.getShelfLifeDays()),
                    req.getSerialNos(), req.getQuantity(), price, "MES_IN", "MES_WORK_ORDER",
                    record.getId(), sourceNo, qualityTag, null);
            balance = inventoryService.totalStock(req.getMaterialId(), req.getWarehouseId());
            unitCost = price;
            costAmount = price.multiply(req.getQuantity());
            if (costRemark != null) {
                // 尾差与归集口径必须留痕：成品金额与工单材料成本的差异要能被追到，
                // 不能只存在于本次响应的内存里（increase 的入参没有备注位，这里按业务键回写）
                transactionMapper.update(null, Wrappers.<InvTransaction>lambdaUpdate()
                        .set(InvTransaction::getRemark, costRemark)
                        .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                        .eq(InvTransaction::getBizId, record.getId())
                        .eq(InvTransaction::getTransType, "MES_IN"));
            }
        } else {
            // M16-B：未传批次时跨批 FIFO 分配（MES 领料单没有批次概念，靠这里兜底）
            com.yichen.inventory.dto.IssueResult issue = inventoryService.issueForLine(req.getMaterialId(),
                    req.getWarehouseId(), req.getBatchNo(), req.getSerialNos(), req.getQuantity(),
                    "MES_OUT", "MES_ISSUE", record.getId(), sourceNo, req.getStrategy());
            // 「变动后结存」按该物料在该仓的总量算（跨批出库时最后一批的余量没有业务含义）
            balance = inventoryService.totalStock(req.getMaterialId(), req.getWarehouseId());
            outBatchNos = issue.batchNos();
            // 跨批不同价时 totalCostAmount 才是真值，unitCost 只是加权均价（除尽为止，不四舍五入截断）
            costAmount = issue.getTotalCostAmount() == null ? BigDecimal.ZERO : issue.getTotalCostAmount();
            unitCost = issue.averageUnitCost();
        }

        // M59-A：分项成本与退料来源落库。必须在这里做——increase/issue 的入参里没有这些字段，
        // 而工单成本报表要读结构化数据（此前只写进 remark 文本）
        stampCostBreakdown(record.getId(), req, API_INBOUND.equals(api));

        // M41：库存动完紧接着记账，同一事务——记账失败整单回滚，绝不留「存货动了、总账没动」
        postProductionVoucher(api, record.getId(), sourceNo, req, costAmount);

        StockWriteResponse response = new StockWriteResponse();
        response.setBizNo(bizNo);
        response.setMaterialId(req.getMaterialId());
        response.setWarehouseId(req.getWarehouseId());
        response.setQuantity(req.getQuantity());
        response.setBalanceQty(balance);
        response.setBatchNos(outBatchNos);
        response.setUnitCost(unitCost == null ? BigDecimal.ZERO : unitCost);
        response.setCostAmount(costAmount == null ? BigDecimal.ZERO : costAmount);
        response.setIdempotent(false);

        idempotency.markSuccess(record, response);
        return response;
    }

    /**
     * 回填完工入库成本分项与来源单号（M59-A）。
     *
     * <p>只有入库才有分项；退料也是入库，但它带 {@code sourceBizNo}（原领料单号），
     * 报表据此把它从「完工入库」里摘出来单列——两者在流水里同为 {@code MES_IN + MES_WORK_ORDER}。
     * 出库只回填 {@code source_biz_no}（留溯源位），不写分项。
     *
     * <p>按 {@code biz_type + biz_id + trans_type} 定位：跨批 FIFO 出库会写多条流水，
     * 用 {@code biz_id} 一次性刷全部行是对的（它们属于同一张 MES 单据）。
     */
    private void stampCostBreakdown(Long recordId, StockWriteRequest req, boolean inbound) {
        String transType = inbound ? "MES_IN" : "MES_OUT";
        LambdaUpdateWrapper<InvTransaction> wrapper = Wrappers.<InvTransaction>lambdaUpdate()
                .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                .eq(InvTransaction::getBizId, recordId)
                .eq(InvTransaction::getTransType, transType);
        boolean touched = false;
        if (StringUtils.hasText(req.getSourceBizNo())) {
            wrapper.set(InvTransaction::getSourceBizNo, req.getSourceBizNo().trim());
            touched = true;
        }
        if (inbound) {
            // 三项分项不在这里整额刷：同一工单分批完工会有多条 MES_IN，每行只该扛自己那份（M91）
            if (req.getLaborMinutes() != null) {
                wrapper.set(InvTransaction::getLaborMinutes, req.getLaborMinutes());
                touched = true;
            }
        }
        boolean hasBreakdown = inbound && (req.getMaterialCostAmount() != null
                || req.getLaborCostAmount() != null || req.getOverheadCostAmount() != null);
        if (!touched && !hasBreakdown) {
            // 一项都没有就不发这条 UPDATE：MES 领料从来不传这些字段，白写一次库
            return;
        }
        // update(entity, wrapper) 不触发 MetaObjectHandler（坑 37），显式补审计时间
        wrapper.set(InvTransaction::getUpdatedTime, java.time.LocalDateTime.now());
        transactionMapper.update(null, wrapper);
        if (hasBreakdown) {
            stampBreakdownByQuantity(recordId, req);
        }
    }

    /**
     * M91：分批完工入库时，材料 / 人工 / 制造费用按各行数量比例分摊，最后一行吞尾差。
     *
     * <p>原来的写法是「按 {@code biz_id} 一次刷全部行」，对<b>出库</b>是对的（跨批 FIFO 出库的多行
     * 属于同一张单据、分项本来没有），对<b>入库</b>是错的：同一工单分两批完工时有两行，
     * 各自有独立的 {@code cost_amount}，整额刷会让每行都扛工单总额（真机 {@code WO202612240004}：
     * 两行 cost 各 100、material 各 200，合计放大一倍）。V85 已把这类历史数据按比例改回。
     */
    private void stampBreakdownByQuantity(Long recordId, StockWriteRequest req) {
        List<InvTransaction> rows = transactionMapper.selectList(Wrappers.<InvTransaction>lambdaQuery()
                .eq(InvTransaction::getBizType, "MES_WORK_ORDER")
                .eq(InvTransaction::getBizId, recordId)
                .eq(InvTransaction::getTransType, "MES_IN")
                .orderByAsc(InvTransaction::getId));
        if (rows.isEmpty()) {
            return;
        }
        BigDecimal totalQty = BigDecimal.ZERO;
        for (InvTransaction t : rows) {
            totalQty = totalQty.add(t.getQuantity() == null ? BigDecimal.ZERO : t.getQuantity());
        }
        BigDecimal allocatedM = BigDecimal.ZERO;
        BigDecimal allocatedL = BigDecimal.ZERO;
        BigDecimal allocatedO = BigDecimal.ZERO;
        for (int i = 0; i < rows.size(); i++) {
            InvTransaction t = rows.get(i);
            boolean last = i == rows.size() - 1;
            // 数量异常（合计 <= 0）时整额落在第一行：宁可集中也不能把总额放大成 N 倍
            boolean lump = totalQty.signum() <= 0 && i == 0;
            InvTransaction upd = new InvTransaction();
            upd.setId(t.getId());
            BigDecimal m = shareOf(req.getMaterialCostAmount(), t.getQuantity(), totalQty, allocatedM, last, lump);
            BigDecimal l = shareOf(req.getLaborCostAmount(), t.getQuantity(), totalQty, allocatedL, last, lump);
            BigDecimal o = shareOf(req.getOverheadCostAmount(), t.getQuantity(), totalQty, allocatedO, last, lump);
            if (m == null && l == null && o == null) {
                continue;
            }
            upd.setMaterialCostAmount(m);
            upd.setLaborCostAmount(l);
            upd.setOverheadCostAmount(o);
            upd.setUpdatedTime(java.time.LocalDateTime.now());
            transactionMapper.updateById(upd);
            if (m != null) {
                allocatedM = allocatedM.add(m);
            }
            if (l != null) {
                allocatedL = allocatedL.add(l);
            }
            if (o != null) {
                allocatedO = allocatedO.add(o);
            }
        }
    }

    /** 单列分摊：末行取「总额 − 已分摊」，保证 Σ 精确等于请求值 */
    private BigDecimal shareOf(BigDecimal total, BigDecimal qty, BigDecimal totalQty,
                               BigDecimal allocated, boolean last, boolean lump) {
        if (total == null) {
            return null;
        }
        if (lump) {
            return total;
        }
        if (last) {
            return total.subtract(allocated);
        }
        return total.multiply(qty == null ? BigDecimal.ZERO : qty)
                .divide(totalQty, 4, java.math.RoundingMode.HALF_UP);
    }

    /**
     * 生产出入库记账（M41，设计见 docs/production-cost-voucher-design.md）。
     *
     * <p>方向只看库存增减，与业务名无关：inbound 一律借 1405 贷 5001，outbound 反过来。
     * 退料走的是 inbound 接口，但它本来就是领料的反向，方向与完工入库相同——只用 bizType 与摘要区分。
     *
     * <p>幂等键用 MES 记录 id 而不是流水 id：跨批 FIFO 领料会写多条流水，用流水 id 会出多张凭证。
     */
    private void postProductionVoucher(String api, Long recordId, String sourceNo,
                                      StockWriteRequest req, BigDecimal costAmount) {
        ProductionVoucherPort port = productionVoucherPort.getIfAvailable();
        if (port == null) {
            return;
        }
        boolean inbound = API_INBOUND.equals(api);
        boolean returned = inbound && StringUtils.hasText(req.getSourceBizNo());
        String bizType = inbound ? (returned ? "PROD_RETURN" : "PROD_RECEIPT") : "PROD_ISSUE";
        String label = inbound ? (returned ? "退料入库" : "完工入库") : "领料出库";
        // M86：完工入库带上材料分项，poster 据此把贷方拆成 5001 材料 / 5002 工费。
        // 退料与领料不拆（设计 D4），所以只有「完工入库」这一支传 materialCost
        BigDecimal materialCost = "PROD_RECEIPT".equals(bizType) ? req.getMaterialCostAmount() : null;
        port.postProduction(new ProductionVoucherPort.ProductionVoucher(bizType, recordId, sourceNo,
                req.getExternalNo(), LocalDate.now(), costAmount, materialCost, inbound, label));
    }

    private void validate(String appKey, String api, StockWriteRequest req, String requestHash) {
        idempotency.requireContext(appKey, requestHash);
        if (!API_INBOUND.equals(api) && !API_OUTBOUND.equals(api)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的写接口");
        }
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求体不能为空");
        }
        idempotency.validateKey(req.getIdempotencyKey());
        if (req.getMaterialId() == null || req.getWarehouseId() == null
                || req.getQuantity() == null || req.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料、仓库、数量（>0）为必填");
        }
        if (API_INBOUND.equals(api) && StringUtils.hasText(req.getQualityStatus())
                && !QUALITY_STATUSES.contains(req.getQualityStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "质量结论不合法（QUALIFIED/CONCESSION/UNQUALIFIED/UNINSPECTED）");
        }
        if (materialMapper.selectById(req.getMaterialId()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在");
        }
        if (warehouseMapper.selectById(req.getWarehouseId()) == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "仓库不存在");
        }
    }

    /**
     * 工单成本合计（M22-C）：材料 + 人工 + 制造费用，缺项按 0；三项全空返回 null（表示「没归集」而不是 0）。
     * 返回 null 与返回 0 的差别很关键：0 会被当成「成本就是 0」入账，null 才会退回沿用结存成本。
     */
    private BigDecimal sumWorkOrderCost(StockWriteRequest req) {
        BigDecimal material = zeroIfNull(req.getMaterialCostAmount());
        BigDecimal labor = zeroIfNull(req.getLaborCostAmount());
        BigDecimal overhead = zeroIfNull(req.getOverheadCostAmount());
        if (material.signum() == 0 && labor.signum() == 0 && overhead.signum() == 0) {
            return null;
        }
        return material.add(labor).add(overhead);
    }

    /** 成本分项备注：只写非 0 项，全 0 情形上面已经提前返回，这里至少有一项 */
    private String costBreakdown(StockWriteRequest req) {
        StringBuilder sb = new StringBuilder("工单成本归集");
        BigDecimal material = zeroIfNull(req.getMaterialCostAmount());
        BigDecimal labor = zeroIfNull(req.getLaborCostAmount());
        BigDecimal overhead = zeroIfNull(req.getOverheadCostAmount());
        if (material.signum() > 0) {
            sb.append(" 材料 ").append(material.stripTrailingZeros().toPlainString());
        }
        if (labor.signum() > 0) {
            sb.append(" + 人工 ").append(labor.stripTrailingZeros().toPlainString());
        }
        if (overhead.signum() > 0) {
            sb.append(" + 费用 ").append(overhead.stripTrailingZeros().toPlainString());
        }
        return sb.toString();
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String buildRemark(StockWriteRequest req) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(req.getExternalNo())) {
            sb.append("外部单号:").append(req.getExternalNo());
        }
        if (StringUtils.hasText(req.getQualityStatus())) {
            if (sb.length() > 0) sb.append(' ');
            sb.append("质量:").append(qualityLabel(req.getQualityStatus()));
            if (StringUtils.hasText(req.getInspectionNo())) {
                sb.append('(').append(req.getInspectionNo()).append(')');
            }
        }
        if (StringUtils.hasText(req.getRemark())) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(req.getRemark());
        }
        String value = sb.toString();
        return value.length() > 400 ? value.substring(0, 400) : value;
    }

    /** 单据号：入库 MI / 出库 MO + yyyyMMdd + 3 位流水（同一张幂等表里取号，与其它写接口互不干扰） */
    private String generateDocNo(String api) {
        String prefix = (API_INBOUND.equals(api) ? "MI" : "MO") + LocalDate.now().format(DOC_DATE_FMT) + "-";
        return idempotency.nextDocNo(prefix);
    }

    /** 允许的质量结论取值 */
    private static final List<String> QUALITY_STATUSES =
            List.of("QUALIFIED", "CONCESSION", "UNQUALIFIED", "UNINSPECTED");

    private static String qualityLabel(String status) {
        switch (status) {
            case "QUALIFIED":
                return "合格";
            case "CONCESSION":
                return "让步接收";
            case "UNQUALIFIED":
                return "不合格";
            default:
                return "未检验";
        }
    }
}
