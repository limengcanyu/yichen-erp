package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.openapi.dto.SubcontractStatusView;
import com.yichen.openapi.dto.SubcontractWriteRequest;
import com.yichen.openapi.dto.SubcontractWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import com.yichen.openapi.mapper.SysOpenIdempotencyMapper;
import com.yichen.purchase.dto.SubcontractItemView;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.dto.SubcontractView;
import com.yichen.purchase.entity.PurSubcontract;
import com.yichen.purchase.service.SubcontractService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 开放平台委外加工单写接口（M118）：MES 委外工序 → ERP 委外单。
 *
 * <p>两道幂等：
 * <ol>
 *   <li>业务键 externalNo + sourceRef —— 同一工单同一工序永远只有一张单，换幂等键重推也命中；</li>
 *   <li>idempotencyKey —— 与其它写接口同一套 sys_open_idempotency 语义，防网络重试。</li>
 * </ol>
 * 建单后立即提交（不自动审批，审批归 ERP 权限与流程）。</p>
 */
@Service
@RequiredArgsConstructor
public class OpenApiSubcontractService {

    public static final String API_SUBCONTRACT = "purchase:subcontract";
    public static final String SOURCE_MES_WO = "MES_WO";

    private static final Pattern IDEM_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{4,128}$");
    private static final Pattern EXTERNAL_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");
    private static final int MAX_QUERY_EXTERNAL = 20;

    private final SysOpenIdempotencyMapper idemMapper;
    private final SubcontractService subcontractService;
    private final ObjectMapper objectMapper;

    @Transactional
    public SubcontractWriteResponse write(String appKey, SubcontractWriteRequest req, String requestHash) {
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

        // 业务键查重：MES 换了幂等键重推同一工序，不该再建一张单
        PurSubcontract sameBiz = subcontractService.findByExternal(req.getExternalNo(), req.getSourceRef());
        if (sameBiz != null) {
            SubcontractWriteResponse hit = responseOf(subcontractService.detail(sameBiz.getId()), true);
            replaceIdemRecord(appKey, req, requestHash, hit);
            return hit;
        }

        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(API_SUBCONTRACT);
        record.setRequestHash(requestHash);
        record.setStatus(SysOpenIdempotencyStatus.PROCESSING);
        record.setRemark(buildRemark(req));
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        SubcontractSaveRequest createReq = new SubcontractSaveRequest();
        createReq.setSupplierId(req.getSupplierId());
        createReq.setWarehouseId(req.getWarehouseId());
        createReq.setSubcontractDate(req.getSubcontractDate());
        createReq.setRemark(req.getRemark());
        createReq.setExternalNo(req.getExternalNo());
        createReq.setSourceType(sourceType(req));
        createReq.setSourceRef(req.getSourceRef());
        List<SubcontractSaveRequest.Item> items = new ArrayList<>();
        for (SubcontractWriteRequest.Item line : req.getItems()) {
            SubcontractSaveRequest.Item item = new SubcontractSaveRequest.Item();
            item.setMaterialId(line.getMaterialId());
            item.setQuantity(line.getQuantity());
            item.setUnitPrice(line.getUnitPrice());
            item.setRemark(line.getRemark());
            List<SubcontractSaveRequest.Component> components = new ArrayList<>();
            for (SubcontractWriteRequest.Component c : line.getComponents() == null
                    ? List.<SubcontractWriteRequest.Component>of() : line.getComponents()) {
                SubcontractSaveRequest.Component component = new SubcontractSaveRequest.Component();
                component.setMaterialId(c.getMaterialId());
                component.setQtyPerUnit(c.getQtyPerUnit());
                component.setRemark(c.getRemark());
                components.add(component);
            }
            item.setComponents(components);
            items.add(item);
        }
        createReq.setItems(items);

        Long id = subcontractService.create(createReq);
        subcontractService.submit(id);

        SubcontractView view = subcontractService.detail(id);
        record.setDocNo(view.getDocNo());
        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);
        SubcontractWriteResponse response = responseOf(view, false);
        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        idemMapper.updateById(record);
        return response;
    }

    /** 按外部单号批量回查（MES 下发前查已建单，收货后查已收量） */
    public List<SubcontractStatusView> status(List<String> externalNos) {
        if (externalNos == null || externalNos.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "externalNos 不能为空");
        }
        if (externalNos.size() > MAX_QUERY_EXTERNAL) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一次最多查询 " + MAX_QUERY_EXTERNAL + " 个外部单号");
        }
        for (String no : externalNos) {
            if (!StringUtils.hasText(no) || !EXTERNAL_PATTERN.matcher(no).matches()) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "外部单号不合法（1-64 位字母数字及 _.:-）");
            }
        }
        List<SubcontractStatusView> result = new ArrayList<>();
        for (PurSubcontract sub : subcontractService.listByExternalNos(externalNos)) {
            result.add(statusOf(subcontractService.detail(sub.getId())));
        }
        return result;
    }

    // ------------------------------------------------------------------ 内部

    private SubcontractStatusView statusOf(SubcontractView view) {
        SubcontractStatusView dto = new SubcontractStatusView();
        dto.setExternalNo(view.getExternalNo());
        dto.setSourceRef(view.getSourceRef());
        dto.setSourceType(view.getSourceType());
        dto.setBizNo(view.getDocNo());
        dto.setStatus(view.getStatus());
        dto.setSupplierId(view.getSupplierId());
        dto.setSupplierName(view.getSupplierName());
        dto.setSubcontractDate(view.getSubcontractDate());
        dto.setTotalProcessingAmount(view.getTotalProcessingAmount());
        List<SubcontractStatusView.Item> items = new ArrayList<>();
        for (SubcontractItemView line : view.getItems()) {
            SubcontractStatusView.Item item = new SubcontractStatusView.Item();
            item.setLineNo(line.getLineNo());
            item.setMaterialId(line.getMaterialId());
            item.setMaterialCode(line.getMaterialCode());
            item.setMaterialName(line.getMaterialName());
            item.setQuantity(line.getQuantity());
            item.setUnitPrice(line.getUnitPrice());
            item.setReceivedQty(line.getReceivedQty() == null ? BigDecimal.ZERO : line.getReceivedQty());
            item.setComponentCount(line.getComponents() == null ? 0 : line.getComponents().size());
            items.add(item);
        }
        dto.setItems(items);
        return dto;
    }

    private SubcontractWriteResponse responseOf(SubcontractView view, boolean idempotent) {
        SubcontractWriteResponse response = new SubcontractWriteResponse();
        response.setBizNo(view.getDocNo());
        response.setExternalNo(view.getExternalNo());
        response.setSourceRef(view.getSourceRef());
        response.setStatus(view.getStatus());
        response.setLineCount(view.getItems() == null ? 0 : view.getItems().size());
        response.setTotalProcessingAmount(view.getTotalProcessingAmount());
        response.setIdempotent(idempotent);
        return response;
    }

    /** 业务键命中时也要留一条幂等记录：客户端再重试同键时直接命中缓存，不再走业务键查重 */
    private void replaceIdemRecord(String appKey, SubcontractWriteRequest req, String requestHash,
                                   SubcontractWriteResponse response) {
        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(API_SUBCONTRACT);
        record.setRequestHash(requestHash);
        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);
        record.setDocNo(response.getBizNo());
        record.setRemark(buildRemark(req));
        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            // 同一幂等键并发进来，已经有人写成功，按处理中处理（客户端稍后重试即命中缓存）
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
    }

    private void validate(String appKey, SubcontractWriteRequest req, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
        if (req == null || !StringUtils.hasText(req.getIdempotencyKey())
                || !IDEM_PATTERN.matcher(req.getIdempotencyKey()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
        if (!StringUtils.hasText(req.getExternalNo())
                || !EXTERNAL_PATTERN.matcher(req.getExternalNo()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "外部单号（MES 工单号）必填且合法（1-64 位字母数字及 _.:-）");
        }
        if (!StringUtils.hasText(req.getSourceRef())
                || !EXTERNAL_PATTERN.matcher(req.getSourceRef()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源定位（工序序号）必填且合法（1-64 位字母数字及 _.:-）");
        }
        if (StringUtils.hasText(req.getSourceType()) && !SOURCE_MES_WO.equals(req.getSourceType())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "来源类型只接受 " + SOURCE_MES_WO);
        }
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "外协供应商必填");
        }
        if (req.getItems() == null || req.getItems().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外成品明细不能为空");
        }
    }

    private String sourceType(SubcontractWriteRequest req) {
        return StringUtils.hasText(req.getSourceType()) ? req.getSourceType() : SOURCE_MES_WO;
    }

    private SubcontractWriteResponse cachedResponse(String json) {
        try {
            SubcontractWriteResponse response = objectMapper.readValue(json, SubcontractWriteResponse.class);
            response.setIdempotent(true);
            return response;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果反序列化失败");
        }
    }

    private String buildRemark(SubcontractWriteRequest req) {
        StringBuilder sb = new StringBuilder();
        sb.append("外部单号:").append(req.getExternalNo()).append('#').append(req.getSourceRef());
        if (StringUtils.hasText(req.getRemark())) {
            sb.append(' ').append(req.getRemark());
        }
        String value = sb.toString();
        return value.length() > 400 ? value.substring(0, 400) : value;
    }

    private static final class SysOpenIdempotencyStatus {
        static final String PROCESSING = "PROCESSING";
        static final String SUCCESS = "SUCCESS";
    }
}
