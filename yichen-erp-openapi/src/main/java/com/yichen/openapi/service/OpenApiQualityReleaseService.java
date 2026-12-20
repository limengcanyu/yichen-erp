package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.inventory.dto.StatusTransferRequest;
import com.yichen.inventory.entity.InvStatusTransfer;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.inventory.service.InvStatusTransferService;
import com.yichen.inventory.service.InventoryService;
import com.yichen.openapi.dto.QualityReleaseRequest;
import com.yichen.openapi.dto.QualityReleaseResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * 质检判定回写（M15）：MES 判定确认后自动搬 ERP 库存状态。
 *
 * <p>对标 SAP QM 的 UD（Usage Decision）：判定一落，系统按检验结论自动做 321（质检→非限制）
 * 或 343（非限制→冻结）、344（冻结→非限制），不必仓库再手开状态转移单。
 *
 * <p>三个刻意的取舍：
 * <ul>
 *   <li><b>数量取自 ERP 台账，不信调用方</b>：入库后可能已手工做过部分转移，按 MES 报的数量搬会超量或留残留；</li>
 *   <li><b>源状态按实际余量推导</b>：落点取决于入库时上报的质量结论（MES 会在完工回写里带最新判定），
 *       所以不能假设源状态固定是质检库，顺序 QC → 非限制 → 冻结挑第一个有量的；</li>
 *   <li><b>无流水/已在目标状态返回 skipped 而不是报错</b>：这类情况重试多少次结果都一样，
 *       报错只会让 MES 的 outbox 无意义地退避重试，最后 DEAD 还要人去捞。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class OpenApiQualityReleaseService {

    public static final String API = "inventory:quality-release";

    /** MES 完工入库流水类型 */
    private static final String TRANS_TYPE_MES_IN = "MES_IN";

    /** 允许的检验判定 */
    private static final Set<String> DECISIONS = Set.of("PASS", "CONCESSION", "FAIL");

    /** 挑源状态的优先级：先放质检、再回收非限制、最后解冻 */
    private static final List<String> SOURCE_ORDER = List.of(
            InventoryService.STATUS_QC,
            InventoryService.STATUS_UNRESTRICTED,
            InventoryService.STATUS_BLOCKED);

    private final OpenApiIdempotencySupport idempotency;
    private final InvTransactionMapper transactionMapper;
    private final InventoryService inventoryService;
    private final InvStatusTransferService transferService;

    @Transactional
    public QualityReleaseResponse release(String appKey, QualityReleaseRequest req, String requestHash) {
        idempotency.requireContext(appKey, requestHash);
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求体不能为空");
        }
        idempotency.validateKey(req.getIdempotencyKey());
        if (!StringUtils.hasText(req.getExternalNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "externalNo（MES 工单号）必填");
        }
        if (!StringUtils.hasText(req.getInspectionNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "inspectionNo（检验单号）必填");
        }
        String decision = req.getDecision() == null ? "" : req.getDecision().trim().toUpperCase();
        if (!DECISIONS.contains(decision)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "检验判定不合法（PASS/CONCESSION/FAIL）");
        }

        String summary = "检验单 " + req.getInspectionNo() + " 判定 " + decision
                + "，工单 " + req.getExternalNo();
        SysOpenIdempotency record = idempotency.begin(API, appKey, req.getIdempotencyKey(), requestHash,
                null, summary);
        if (idempotency.isReplay(record)) {
            QualityReleaseResponse cached = idempotency.cachedAs(record, QualityReleaseResponse.class);
            cached.setIdempotent(true);
            return cached;
        }

        QualityReleaseResponse response = doRelease(req, decision, record);
        // 跳过也要缓存：否则 MES 每重投一次就多查一遍流水，且响应语义不稳定
        idempotency.markSuccess(record, response);
        return response;
    }

    private QualityReleaseResponse doRelease(QualityReleaseRequest req, String decision, SysOpenIdempotency record) {
        String to = "FAIL".equals(decision) ? InventoryService.STATUS_BLOCKED : InventoryService.STATUS_UNRESTRICTED;

        InvTransaction inbound = latestInbound(req.getExternalNo());
        if (inbound == null) {
            return QualityReleaseResponse.skipped("未找到工单 " + req.getExternalNo() + " 的完工入库流水");
        }
        // M16：按「入库流水上的批次」定位台账行，多批次物料不能把别的批次的量算进来
        String batchNo = inbound.getBatchNo();
        InvStock stock = inventoryService.getStock(inbound.getMaterialId(), inbound.getWarehouseId(), batchNo);
        if (stock == null) {
            return QualityReleaseResponse.skipped("该物料在批次 " + batchNo + " 下无库存台账");
        }

        String from = pickSource(stock, to);
        if (from == null) {
            BigDecimal atTarget = InventoryService.statusQty(stock, to);
            if (atTarget.signum() > 0) {
                return QualityReleaseResponse.skipped("已处于" + InventoryService.statusLabel(to) + "，无需重复放行");
            }
            return QualityReleaseResponse.skipped("该物料在该仓当前无可转移库存");
        }

        BigDecimal qty = InventoryService.statusQty(stock, from);
        if (qty == null || qty.signum() <= 0) {
            return QualityReleaseResponse.skipped("该物料在该仓当前无可转移库存");
        }

        StatusTransferRequest transferReq = new StatusTransferRequest();
        transferReq.setFromStatus(from);
        transferReq.setToStatus(to);
        transferReq.setRemark(buildRemark(req, decision));
        StatusTransferRequest.Item item = new StatusTransferRequest.Item();
        item.setMaterialId(inbound.getMaterialId());
        item.setWarehouseId(inbound.getWarehouseId());
        item.setBatchNo(batchNo);
        item.setQuantity(qty);
        transferReq.setItems(List.of(item));

        InvStatusTransfer transfer = transferService.create(transferReq);
        // 系统代审必须走 markApproved，不能走 approve：approve 现在会先按规则起审批流，
        // 一旦管理员给「库存状态转移」配了规则，MES 的质量放行就会静默变成「等人审」（设计文档 §11 测试 #22）
        transferService.markApproved(transfer.getId());
        // 幂等记录挂转移单号，便于从「检验单」反查到「哪几张库存单被改过」
        record.setDocNo(transfer.getDocNo());

        InvStock after = inventoryService.getStock(inbound.getMaterialId(), inbound.getWarehouseId(), batchNo);
        QualityReleaseResponse response = new QualityReleaseResponse();
        response.setBizNo(transfer.getDocNo());
        response.setFromStatus(from);
        response.setToStatus(to);
        response.setQuantity(qty);
        response.setBalanceQty(after == null ? BigDecimal.ZERO : InventoryService.statusQty(after, to));
        response.setSkipped(false);
        return response;
    }

    /** 该工单最近一条完工入库流水（MES 回写时把工单号写进 biz_no，入库行数量为正） */
    private InvTransaction latestInbound(String externalNo) {
        return transactionMapper.selectOne(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getBizNo, externalNo)
                .eq(InvTransaction::getTransType, TRANS_TYPE_MES_IN)
                .gt(InvTransaction::getQuantity, BigDecimal.ZERO)
                .orderByDesc(InvTransaction::getId)
                .last("LIMIT 1"));
    }

    /** 按 QC → 非限制 → 冻结 找第一个「不是目标状态且有余量」的状态 */
    private String pickSource(InvStock stock, String to) {
        for (String candidate : SOURCE_ORDER) {
            if (candidate.equals(to)) {
                continue;
            }
            BigDecimal qty = InventoryService.statusQty(stock, candidate);
            if (qty != null && qty.signum() > 0) {
                return candidate;
            }
        }
        return null;
    }

    private String buildRemark(QualityReleaseRequest req, String decision) {
        StringBuilder sb = new StringBuilder("MES 检验单 ").append(req.getInspectionNo())
                .append(" 判定 ").append(decisionLabel(decision)).append(" 自动放行");
        if (StringUtils.hasText(req.getRemark())) {
            sb.append('：').append(req.getRemark());
        }
        String value = sb.toString();
        return value.length() > 400 ? value.substring(0, 400) : value;
    }

    private static String decisionLabel(String decision) {
        switch (decision) {
            case "PASS":
                return "合格";
            case "CONCESSION":
                return "让步接收";
            default:
                return "不合格";
        }
    }
}
