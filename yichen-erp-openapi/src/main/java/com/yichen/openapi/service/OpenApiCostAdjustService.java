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
        // M22-C-3：targetAmount 是参与计算的总成本；不传时退回 materialCostAmount（兼容 M22-B 调用方）
        java.math.BigDecimal target = req.getTargetAmount() != null
                ? req.getTargetAmount() : req.getMaterialCostAmount();
        if (target == null || target.compareTo(java.math.BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "targetAmount（目标总成本，模板：材料 + 人工 + 费用）必须大于 0");
        }
        // materialCostAmount 在 M22-B 里就是「总额」的同义词，只有调用方同时给了 targetAmount 或
        // 人工 / 费用明细，才说明它这次是按分项发的；否则不能把它当材料明细落库，
        // 否则老调用方的单据会多出一句「（材料 12.6）」这种把总额说成材料的假明细
        boolean explicitBreakdown = req.getTargetAmount() != null
                || req.getLaborCostAmount() != null || req.getOverheadCostAmount() != null;
        java.math.BigDecimal materialPart = explicitBreakdown ? req.getMaterialCostAmount() : null;

        // 有分项时必须自洽：三项和与总额差 ≤ 0.01。差得多说明调用方自己算错了，
        // 此时按总额入账会让单据上的明细与金额自相矛盾，不如直接拒绝
        java.math.BigDecimal sum = java.math.BigDecimal.ZERO;
        boolean hasBreakdown = false;
        for (java.math.BigDecimal part : new java.math.BigDecimal[]{
                materialPart, req.getLaborCostAmount(), req.getOverheadCostAmount()}) {
            if (part != null) {
                sum = sum.add(part);
                hasBreakdown = true;
            }
        }
        if (hasBreakdown && sum.subtract(target).abs().compareTo(new java.math.BigDecimal("0.01")) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "分项之和 " + sum.stripTrailingZeros().toPlainString()
                            + " 与 targetAmount " + target.stripTrailingZeros().toPlainString()
                            + " 相差超过 0.01，请核对");
        }

        String summary = "工单 " + req.getWorkOrderNo() + " 成本重估到 "
                + target.stripTrailingZeros().toPlainString();
        SysOpenIdempotency record = idempotency.begin(API, appKey, req.getIdempotencyKey(), requestHash,
                null, summary);
        if (idempotency.isReplay(record)) {
            CostAdjustResponse cached = idempotency.cachedAs(record, CostAdjustResponse.class);
            cached.setIdempotent(true);
            return cached;
        }

        CostAdjustOutcome outcome = costAdjustService.adjustByWorkOrder(req.getWorkOrderNo(), target,
                materialPart, req.getLaborCostAmount(), req.getOverheadCostAmount());
        CostAdjustResponse response = toResponse(outcome);
        // 幂等记录挂单据号：从「工单」能反查到被哪张成本调整单纠过账
        record.setDocNo(outcome.getDocNos() == null ? outcome.getDocNo() : outcome.getDocNos());
        idempotency.markSuccess(record, response);
        return response;
    }

    private CostAdjustResponse toResponse(CostAdjustOutcome outcome) {
        CostAdjustResponse response = new CostAdjustResponse();
        response.setDocNo(outcome.getDocNo());
        response.setDocNos(outcome.getDocNos());
        response.setWorkOrderNo(outcome.getWorkOrderNo());
        response.setStatus(outcome.getStatus());
        response.setQuantity(outcome.getQuantity());
        response.setRevaluedQty(outcome.getRevaluedQty());
        response.setOldPrice(outcome.getOldPrice());
        response.setNewPrice(outcome.getNewPrice());
        response.setOldAmount(outcome.getOldAmount());
        response.setNewAmount(outcome.getNewAmount());
        response.setDiffAmount(outcome.getDiffAmount());
        response.setRealizedQty(outcome.getRealizedQty());
        response.setRealizedDiffAmount(outcome.getRealizedDiffAmount());
        response.setTargetAmount(outcome.getTargetAmount());
        response.setMaterialCostAmount(outcome.getMaterialCostAmount());
        response.setLaborCostAmount(outcome.getLaborCostAmount());
        response.setOverheadCostAmount(outcome.getOverheadCostAmount());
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
