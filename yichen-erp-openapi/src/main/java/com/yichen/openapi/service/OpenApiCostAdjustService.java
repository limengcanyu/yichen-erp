package com.yichen.openapi.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.dto.CostAdjustOutcome;
import com.yichen.inventory.entity.InvCostAdjust;
import com.yichen.inventory.service.InvCostAdjustService;
import com.yichen.openapi.dto.CostAdjustRequest;
import com.yichen.openapi.dto.CostAdjustResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/**
 * 产成品成本重估（M22-B，开放平台）。
 *
 * <p>为什么需要这个接口：M22-A 在「成本没算出来」时按默认价入库（好过传 0），
 * 但那是**错的金额已经落进存货**。MES 事后把领料成本补齐后，得有人把这张单纠正过来，
 * 否则「材料 → 成品」成本链在最后一步断着。
 *
 * <p>设计取舍：
 * <ul>
 *   <li>不改原入库流水（历史事实），另记 {@code COST_ADJ} 流水 + 一张调整单，账能对上、也追得到；</li>
 *   <li>差额只按<b>在手量</b>算：卖掉的成品成本已经结转，改它等于改已出的凭证；</li>
 *   <li>差额 &lt; 0.01 返回 {@code skipped=true} 并落一张 SKIPPED 单，同样缓存幂等——
 *       MES 重投时语义要稳定，不能有时「改成 0.004 的调整单」有时「跳过」。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class OpenApiCostAdjustService {

    public static final String API = "inventory:cost-adjust";

    private final OpenApiIdempotencySupport idempotency;
    private final InvCostAdjustService costAdjustService;

    @Transactional
    public CostAdjustResponse adjust(String appKey, CostAdjustRequest req, String requestHash) {
        idempotency.requireContext(appKey, requestHash);
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求体不能为空");
        }
        idempotency.validateKey(req.getIdempotencyKey());
        if (!StringUtils.hasText(req.getWorkOrderNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "workOrderNo（MES 工单号）必填");
        }
        if (req.getMaterialCostAmount() == null
                || req.getMaterialCostAmount().compareTo(java.math.BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "materialCostAmount（材料成本总额）必须大于 0");
        }

        String summary = "工单 " + req.getWorkOrderNo() + " 成本重估到 "
                + req.getMaterialCostAmount().stripTrailingZeros().toPlainString();
        SysOpenIdempotency record = idempotency.begin(API, appKey, req.getIdempotencyKey(), requestHash,
                null, summary);
        if (idempotency.isReplay(record)) {
            CostAdjustResponse cached = idempotency.cachedAs(record, CostAdjustResponse.class);
            cached.setIdempotent(true);
            return cached;
        }

        CostAdjustOutcome outcome = costAdjustService.adjustByWorkOrder(req.getWorkOrderNo(),
                req.getMaterialCostAmount());
        CostAdjustResponse response = toResponse(outcome);
        // 幂等记录挂单据号：从「工单」能反查到被哪张成本调整单纠过账
        record.setDocNo(outcome.getDocNo());
        idempotency.markSuccess(record, response);
        return response;
    }

    private CostAdjustResponse toResponse(CostAdjustOutcome outcome) {
        CostAdjustResponse response = new CostAdjustResponse();
        response.setDocNo(outcome.getDocNo());
        response.setWorkOrderNo(outcome.getWorkOrderNo());
        response.setStatus(outcome.getStatus());
        response.setQuantity(outcome.getQuantity());
        response.setRevaluedQty(outcome.getRevaluedQty());
        response.setOldPrice(outcome.getOldPrice());
        response.setNewPrice(outcome.getNewPrice());
        response.setOldAmount(outcome.getOldAmount());
        response.setNewAmount(outcome.getNewAmount());
        response.setDiffAmount(outcome.getDiffAmount());
        response.setBalanceQty(outcome.getBalanceQty());
        response.setSkipped(outcome.skipped());
        response.setSkippedReason(outcome.getSkippedReason());
        response.setIdempotent(false);
        return response;
    }

    /** 便于以后从开放平台侧读单据（本接口暂未使用，留给 M22-C 的差异查询） */
    public InvCostAdjust detail(Long id) {
        return costAdjustService.get(id);
    }
}
