package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.openapi.dto.RequisitionWriteRequest;
import com.yichen.openapi.dto.RequisitionWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import com.yichen.openapi.mapper.SysOpenIdempotencyMapper;
import com.yichen.purchase.dto.PurchaseRequisitionRequest;
import com.yichen.purchase.entity.PurchaseRequisition;
import com.yichen.purchase.service.PurchaseRequisitionService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 开放平台请购单写接口：MES 净需求 → ERP 采购申请（SUB- 直接进审批）。
 *
 * <p>幂等语义与库存写接口一致：appKey + idempotencyKey 唯一，bodyHash 做内容指纹；
 * 命中 SUCCESS 直接回缓存结果（idempotent=true），内容不同 → 40001；
 * 幂等记录与请购单同事务，建单失败整单回滚，客户端可用同键重试。
 */
@Service
@RequiredArgsConstructor
public class OpenApiRequisitionService {

    public static final String API_REQUISITION = "purchase:requisition";

    private static final Pattern IDEM_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{4,128}$");
    private static final Pattern EXTERNAL_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");

    private final SysOpenIdempotencyMapper idemMapper;
    private final PurchaseRequisitionService requisitionService;
    private final ObjectMapper objectMapper;

    @Transactional
    public RequisitionWriteResponse write(String appKey, RequisitionWriteRequest req, String requestHash) {
        validate(appKey, req, requestHash);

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

        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(API_REQUISITION);
        record.setRequestHash(requestHash);
        record.setStatus(SysOpenIdempotencyStatus.PROCESSING);
        record.setRemark(buildRemark(req));
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        PurchaseRequisitionRequest createReq = new PurchaseRequisitionRequest();
        createReq.setRequestDate(req.getRequestDate());
        createReq.setRemark(req.getRemark());
        List<PurchaseRequisitionRequest.Item> items = new ArrayList<>();
        for (RequisitionWriteRequest.Line line : req.getLines()) {
            PurchaseRequisitionRequest.Item item = new PurchaseRequisitionRequest.Item();
            item.setMaterialId(line.getMaterialId());
            item.setQuantity(line.getQuantity());
            item.setDeliveryDate(line.getDeliveryDate());
            item.setPrice(line.getPrice());
            item.setRemark(line.getRemark());
            items.add(item);
        }
        createReq.setItems(items);
        PurchaseRequisition requisition = requisitionService.createFromSystem(createReq, req.getExternalNo());

        // 幂等记录的单号存 ERP 请购单号：跨系统按单号就能对上
        record.setDocNo(requisition.getDocNo());
        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);

        RequisitionWriteResponse response = new RequisitionWriteResponse();
        response.setBizNo(requisition.getDocNo());
        response.setExternalNo(req.getExternalNo());
        response.setStatus(requisition.getStatus());
        response.setLineCount(items.size());
        response.setTotalAmount(requisition.getTotalAmount());
        response.setIdempotent(false);
        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        idemMapper.updateById(record);
        return response;
    }

    private void validate(String appKey, RequisitionWriteRequest req, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
        if (req == null || !StringUtils.hasText(req.getIdempotencyKey())
                || !IDEM_PATTERN.matcher(req.getIdempotencyKey()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
        if (req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请购明细不能为空");
        }
        if (StringUtils.hasText(req.getExternalNo())
                && !EXTERNAL_PATTERN.matcher(req.getExternalNo()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "外部单号不合法（1-64 位字母数字及 _.:-）");
        }
    }

    private RequisitionWriteResponse cachedResponse(String json) {
        try {
            RequisitionWriteResponse response = objectMapper.readValue(json, RequisitionWriteResponse.class);
            response.setIdempotent(true);
            return response;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果反序列化失败");
        }
    }

    private String buildRemark(RequisitionWriteRequest req) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(req.getExternalNo())) {
            sb.append("外部单号:").append(req.getExternalNo());
        }
        if (StringUtils.hasText(req.getRemark())) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(req.getRemark());
        }
        String value = sb.toString();
        return value.length() > 400 ? value.substring(0, 400) : value;
    }

    /** 与库存写接口共用的幂等状态常量 */
    private static final class SysOpenIdempotencyStatus {
        static final String PROCESSING = "PROCESSING";
        static final String SUCCESS = "SUCCESS";
    }
}
