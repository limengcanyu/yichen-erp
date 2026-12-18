package com.yichen.openapi.service;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.dto.QualityTag;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import lombok.RequiredArgsConstructor;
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
            // M22-A：完工入库按工单实际材料成本定价。MES 传的是「总额」而不是单价——
            // 两边各算一次单价必然舍入出两个数，金额对不上；这里除一次、尾差后头留痕
            String costRemark = null;
            if (price == null && req.getMaterialCostAmount() != null
                    && req.getMaterialCostAmount().compareTo(BigDecimal.ZERO) > 0
                    && req.getQuantity() != null && req.getQuantity().compareTo(BigDecimal.ZERO) > 0) {
                price = req.getMaterialCostAmount()
                        .divide(req.getQuantity(), 4, RoundingMode.HALF_UP);
                BigDecimal booked = price.multiply(req.getQuantity());
                BigDecimal diff = booked.subtract(req.getMaterialCostAmount()).abs();
                costRemark = "材料成本归集 " + req.getMaterialCostAmount().stripTrailingZeros().toPlainString();
                if (diff.compareTo(new BigDecimal("0.01")) >= 0) {
                    costRemark += "，入账 " + booked.stripTrailingZeros().toPlainString()
                            + "（尾差 " + booked.subtract(req.getMaterialCostAmount()).stripTrailingZeros().toPlainString() + "）";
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
            balance = inventoryService.increase(req.getMaterialId(), req.getWarehouseId(),
                    new com.yichen.inventory.dto.BatchInfo(req.getBatchNo(), req.getSupplierBatchNo(),
                            req.getProductionDate(), req.getExpiryDate(), req.getShelfLifeDays()),
                    req.getQuantity(), price, "MES_IN", "MES_WORK_ORDER", record.getId(), sourceNo,
                    qualityTag, null);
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
            com.yichen.inventory.dto.IssueResult issue = inventoryService.issue(req.getMaterialId(),
                    req.getWarehouseId(), req.getBatchNo(), req.getQuantity(),
                    "MES_OUT", "MES_ISSUE", record.getId(), sourceNo, req.getStrategy());
            // 「变动后结存」按该物料在该仓的总量算（跨批出库时最后一批的余量没有业务含义）
            balance = inventoryService.totalStock(req.getMaterialId(), req.getWarehouseId());
            outBatchNos = issue.batchNos();
            // 跨批不同价时 totalCostAmount 才是真值，unitCost 只是加权均价（除尽为止，不四舍五入截断）
            costAmount = issue.getTotalCostAmount() == null ? BigDecimal.ZERO : issue.getTotalCostAmount();
            unitCost = issue.averageUnitCost();
        }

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
