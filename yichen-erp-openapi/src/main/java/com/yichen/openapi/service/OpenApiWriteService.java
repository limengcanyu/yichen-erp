package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.dto.QualityTag;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import com.yichen.openapi.mapper.SysOpenIdempotencyMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 开放平台库存写接口（MES 二期）：完工入库 / 委外领料出库。
 *
 * 幂等语义：请求体携带 idempotencyKey，签名覆盖其完整 body（过滤器计算 bodyHash）。
 * 同一 appKey + idemKey 只处理一次：
 *   - 命中 SUCCESS：直接返回缓存结果，不重复变动库存（idempotent=true）；
 *   - 命中 PROCESSING：并发处理中，返回 40002 让客户端重试；
 *   - 内容指纹不同：返回 40001，防止幂等键被挪作他用。
 * 幂等记录与库存变动在同一事务内：库存不足抛错时整单回滚，幂等记录一并回滚，允许重试。
 */
@Service
@RequiredArgsConstructor
public class OpenApiWriteService {

    public static final String API_INBOUND = "inventory:inbound";
    public static final String API_OUTBOUND = "inventory:outbound";

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final Pattern IDEM_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{4,128}$");

    private final SysOpenIdempotencyMapper idemMapper;
    private final InventoryService inventoryService;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final ObjectMapper objectMapper;

    @Transactional
    public StockWriteResponse write(String appKey, String api, StockWriteRequest req, String requestHash) {
        validate(appKey, api, req, requestHash);

        SysOpenIdempotency exists = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .eq(SysOpenIdempotency::getAppKey, appKey)
                .eq(SysOpenIdempotency::getIdemKey, req.getIdempotencyKey())
                .last("LIMIT 1"));
        if (exists != null) {
            if (!requestHash.equals(exists.getRequestHash())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT, "幂等键已用于不同的请求内容");
            }
            if (SysOpenIdempotencyStatus.SUCCESS.equals(exists.getStatus())) {
                return cachedResponse(exists.getResponseJson());
            }
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        String bizNo = generateDocNo(api);
        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(api);
        record.setRequestHash(requestHash);
        record.setDocNo(bizNo);
        record.setStatus(SysOpenIdempotencyStatus.PROCESSING);
        record.setRemark(buildRemark(req));
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        // 库存流水的来源单号优先用调用方外部单号（如 MES 工单号），便于跨系统反查；
        // 没有外部单号时退回内部单号。响应里的 bizNo 仍是 ERP 内部单号。
        String sourceNo = StringUtils.hasText(req.getExternalNo()) ? req.getExternalNo() : bizNo;

        BigDecimal balance;
        if (API_INBOUND.equals(api)) {
            // 未传价格时沿用当前结存成本：MES 领料红冲只知道数量、不知道成本，
            // 若按 0 入账会把移动加权成本直接稀释，账面金额凭空变小。
            BigDecimal price = req.getPrice();
            // 退料/红冲带原出库单号时按原发料成本回冲，避免结存成本在这期间变过而把价差灌进存货金额
            if (price == null && StringUtils.hasText(req.getSourceBizNo())) {
                price = inventoryService.findOutboundUnitCost(req.getSourceBizNo(), req.getMaterialId(),
                        req.getWarehouseId());
            }
            if (price == null) {
                // 该物料在该仓库还没有台账时 getStock 返回 null，此时无从沿用成本，按 0 建账
                InvStock current = inventoryService.getStock(req.getMaterialId(), req.getWarehouseId());
                price = current == null || current.getCostPrice() == null ? BigDecimal.ZERO : current.getCostPrice();
            }
            // 质量结论只做流水标记：不合格品也照常入库，账实先对上，处置走 MES 的 NCR
            QualityTag qualityTag = new QualityTag(req.getQualityStatus(), req.getInspectionNo());
            balance = inventoryService.increase(req.getMaterialId(), req.getWarehouseId(),
                    req.getQuantity(), price, "MES_IN", "MES_WORK_ORDER", record.getId(), sourceNo,
                    qualityTag);
        } else {
            balance = inventoryService.decrease(req.getMaterialId(), req.getWarehouseId(),
                    req.getQuantity(), "MES_OUT", "MES_ISSUE", record.getId(), sourceNo);
        }

        StockWriteResponse response = new StockWriteResponse();
        response.setBizNo(bizNo);
        response.setMaterialId(req.getMaterialId());
        response.setWarehouseId(req.getWarehouseId());
        response.setQuantity(req.getQuantity());
        response.setBalanceQty(balance);
        response.setIdempotent(false);

        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);
        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        idemMapper.updateById(record);
        return response;
    }

    private void validate(String appKey, String api, StockWriteRequest req, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
        if (!API_INBOUND.equals(api) && !API_OUTBOUND.equals(api)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "不支持的写接口");
        }
        if (req == null || !StringUtils.hasText(req.getIdempotencyKey())
                || !IDEM_PATTERN.matcher(req.getIdempotencyKey()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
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

    private StockWriteResponse cachedResponse(String json) {
        try {
            StockWriteResponse response = objectMapper.readValue(json, StockWriteResponse.class);
            response.setIdempotent(true);
            return response;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果反序列化失败");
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

    /** 单据号：入库 MI / 出库 MO + yyyyMMdd + 3 位流水 */
    private String generateDocNo(String api) {
        String prefix = (API_INBOUND.equals(api) ? "MI" : "MO") + LocalDate.now().format(DOC_DATE_FMT) + "-";
        SysOpenIdempotency max = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .likeRight(SysOpenIdempotency::getDocNo, prefix)
                .orderByDesc(SysOpenIdempotency::getDocNo)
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

    private static final class SysOpenIdempotencyStatus {
        static final String PROCESSING = "PROCESSING";
        static final String SUCCESS = "SUCCESS";
    }
}
