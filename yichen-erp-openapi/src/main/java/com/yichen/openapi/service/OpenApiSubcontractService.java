package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.openapi.dto.SubcontractIssueWriteRequest;
import com.yichen.openapi.dto.SubcontractIssueWriteResponse;
import com.yichen.openapi.dto.SubcontractReceiptWriteRequest;
import com.yichen.openapi.dto.SubcontractReceiptWriteResponse;
import com.yichen.openapi.dto.SubcontractReturnWriteRequest;
import com.yichen.openapi.dto.SubcontractReturnWriteResponse;
import com.yichen.openapi.dto.SubcontractStatusView;
import com.yichen.openapi.dto.SubcontractWriteRequest;
import com.yichen.openapi.dto.SubcontractWriteResponse;
import com.yichen.openapi.entity.SysOpenIdempotency;
import com.yichen.openapi.mapper.SysOpenIdempotencyMapper;
import com.yichen.purchase.dto.SubcontractComponentView;
import com.yichen.purchase.dto.SubcontractDocView;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractIssueView;
import com.yichen.purchase.dto.SubcontractItemView;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractReturnRequest;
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
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
    public static final String API_SUBCONTRACT_ISSUE = "purchase:subcontract-issue";
    public static final String API_SUBCONTRACT_RECEIPT = "purchase:subcontract-receipt";
    /** M121：委外退料（组件退回我方仓库，ERP 记 SCT 退货单） */
    public static final String API_SUBCONTRACT_RETURN = "purchase:subcontract-return";
    public static final String SOURCE_MES_WO = "MES_WO";

    private static final Pattern IDEM_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{4,128}$");
    private static final Pattern EXTERNAL_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");
    private static final int MAX_QUERY_EXTERNAL = 20;
    private static final int MAX_ISSUE_LINES = 200;

    private final SysOpenIdempotencyMapper idemMapper;
    private final SubcontractService subcontractService;
    private final BaseMaterialMapper materialMapper;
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
            item.setMaterialId(resolveMaterialId(line.getMaterialId(), line.getMaterialCode(), "成品"));
            item.setQuantity(line.getQuantity());
            item.setUnitPrice(line.getUnitPrice());
            item.setRemark(line.getRemark());
            List<SubcontractSaveRequest.Component> components = new ArrayList<>();
            for (SubcontractWriteRequest.Component c : line.getComponents() == null
                    ? List.<SubcontractWriteRequest.Component>of() : line.getComponents()) {
                SubcontractSaveRequest.Component component = new SubcontractSaveRequest.Component();
                component.setMaterialId(resolveMaterialId(c.getMaterialId(), c.getMaterialCode(), "组件"));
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

    /**
     * M121 真机：MES 与 ERP 的物料 ID 不同源（同一个物料两边 ID 不同），跨系统只传 ID 会让
     * 「工单里明明有成品」的单子直接 10001「成品物料不存在」。这里以 ID 为准，ID 查不到再按编码兜底；
     * 两者都查不到才报错，报错里点出是哪一行、编码是什么，避免只看到一句「物料不存在」。
     */
    private Long resolveMaterialId(Long materialId, String materialCode, String label) {
        if (materialId != null && materialMapper.selectById(materialId) != null) {
            return materialId;
        }
        if (materialCode != null && !materialCode.isBlank()) {
            BaseMaterial byCode = materialMapper.selectOne(new LambdaQueryWrapper<BaseMaterial>()
                    .eq(BaseMaterial::getCode, materialCode));
            if (byCode != null) {
                return byCode.getId();
            }
        }
        throw new BusinessException(ErrorCode.PARAM_ERROR,
                label + "物料不存在（materialId=" + materialId + ", materialCode=" + materialCode + "）");
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 委外发料（M119）：MES 按工序归集组件发料，这里按 materialId 定位组件并转成 ERP 委外发料单。
     *
     * <p>刻意<b>不</b>走 MES 常规的 {@code /inventory/outbound}：委外发料在 ERP 内由
     * {@code SubcontractService.issue} 一次完成「SUBCON_OUT 出库 + 组件已发量 + 1405 记账」，
     * 再叠一次 outbound 会双扣库存、双记成本（见 docs/subcontract-issue-design.md D4）。</p>
     */
    @Transactional
    public SubcontractIssueWriteResponse issue(String appKey, String bizNo,
                                               SubcontractIssueWriteRequest req, String requestHash) {
        validateIssue(appKey, bizNo, req, requestHash);

        SysOpenIdempotency exists = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .eq(SysOpenIdempotency::getAppKey, appKey)
                .eq(SysOpenIdempotency::getIdemKey, req.getIdempotencyKey())
                .last("LIMIT 1"));
        if (exists != null) {
            if (!requestHash.equals(exists.getRequestHash())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT, "幂等键已用于不同的请求内容");
            }
            if (SysOpenIdempotencyStatus.SUCCESS.equals(exists.getStatus())) {
                return cachedIssueResponse(exists.getResponseJson());
            }
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        PurSubcontract sub = subcontractService.findByDocNo(bizNo);
        if (sub == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "委外单 " + bizNo + " 不存在");
        }
        SubcontractView before = subcontractService.detail(sub.getId());

        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(API_SUBCONTRACT_ISSUE);
        record.setRequestHash(requestHash);
        record.setStatus(SysOpenIdempotencyStatus.PROCESSING);
        record.setDocNo(bizNo);
        record.setRemark("委外发料:" + bizNo + " 行数:" + req.getLines().size());
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        SubcontractIssueRequest issueReq = new SubcontractIssueRequest();
        issueReq.setIssueDate(req.getIssueDate());
        // M124：把 MES 领料单号带到 ERP 发料单头，回填与对账靠它精确匹配
        issueReq.setExternalNo(req.getExternalNo());
        List<SubcontractIssueRequest.Line> lines = new ArrayList<>();
        for (SubcontractIssueWriteRequest.Line line : req.getLines()) {
            SubcontractComponentView comp = resolveComponent(before, line);
            SubcontractIssueRequest.Line issueLine = new SubcontractIssueRequest.Line();
            issueLine.setComponentId(comp.getId());
            issueLine.setQuantity(line.getQuantity());
            issueLine.setBatchNo(line.getBatchNo());
            lines.add(issueLine);
        }
        issueReq.setLines(lines);

        SubcontractView after = subcontractService.issue(sub.getId(), issueReq);

        SubcontractIssueWriteResponse response = new SubcontractIssueWriteResponse();
        response.setBizNo(after.getDocNo());
        response.setExternalNo(after.getExternalNo());
        // 优先用「本次」的单号；漏填时才退回列表（列表倒序，取首条＝最新）
        response.setIssueNo(StringUtils.hasText(after.getLastIssueNo())
                ? after.getLastIssueNo() : latestIssueNo(after));
        response.setPostedLines(lines.size());
        // 委外发料的材料成本：本次出库成本 = 已发料成本累计的增量（ERP 按加权平均结算）
        response.setTotalCostAmount(nz(after.getIssuedAmount()).subtract(nz(before.getIssuedAmount())));
        response.setComponentPending(pendingOf(after, req));
        response.setLines(issueLinesOf(after, response.getIssueNo()));
        response.setIdempotent(false);

        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);
        idemMapper.updateById(record);
        return response;
    }

    /**
     * 委外发料单明细（M124）：MES 回填成本时按委外单号取「全部发料单 + 行成本」，
     * 由 MES 用 {@code externalNo} 与自己的领料单号精确匹配——不按物料/数量/日期猜。
     */
    public List<SubcontractIssueView> issues(String bizNo) {
        if (!StringUtils.hasText(bizNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外单号不能为空");
        }
        PurSubcontract sub = subcontractService.findByDocNo(bizNo);
        if (sub == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "委外单 " + bizNo + " 不存在");
        }
        return subcontractService.listIssues(sub.getId());
    }

    /**
     * 本次发料的行成本（M124）：按发料单号从发料单行读，不重算金额。
     *
     * <p>取不到时返回空列表而不是抛错——库存与凭证已经落账，回执少一段明细不该让整次发料失败
     * （MES 侧会把它记成「待回填」，由回填接口补）。</p>
     */
    private List<SubcontractIssueWriteResponse.IssueLine> issueLinesOf(SubcontractView after, String issueNo) {
        List<SubcontractIssueWriteResponse.IssueLine> out = new ArrayList<>();
        if (!StringUtils.hasText(issueNo) || after.getId() == null) {
            return out;
        }
        for (SubcontractIssueView view : subcontractService.listIssues(after.getId())) {
            if (!issueNo.equals(view.getDocNo())) {
                continue;
            }
            for (SubcontractIssueView.Line line : view.getLines()) {
                SubcontractIssueWriteResponse.IssueLine lv = new SubcontractIssueWriteResponse.IssueLine();
                lv.setLineNo(line.getLineNo());
                lv.setMaterialId(line.getMaterialId());
                lv.setQuantity(line.getQuantity());
                lv.setCostAmount(line.getCostAmount());
                lv.setUnitCost(line.getUnitCost());
                lv.setBatchNo(line.getBatchNo());
                out.add(lv);
            }
            break;
        }
        return out;
    }

    /**
     * 组件定位：按 materialId 匹配，同一物料多行时要求传 componentLineNo。
     * 不接收 ERP 内部组件 id——跨系统传内部 id，单据重建后就失配。
     */
    private SubcontractComponentView resolveComponent(SubcontractView view, SubcontractIssueWriteRequest.Line line) {
        return resolveComponent(view, line.getMaterialId(), line.getComponentLineNo());
    }

    /**
     * 组件定位（发料与退料共用一套，M121 合并）：按 materialId 匹配，同一物料多行时按 componentLineNo 定位。
     * 不接收 ERP 内部组件 id——跨系统传内部 id，单据重建后就失配。
     */
    private SubcontractComponentView resolveComponent(SubcontractView view, Long materialId, Integer componentLineNo) {
        List<SubcontractComponentView> hits = new ArrayList<>();
        for (SubcontractItemView item : view.getItems()) {
            if (item.getComponents() == null) {
                continue;
            }
            for (SubcontractComponentView comp : item.getComponents()) {
                if (!Objects.equals(comp.getMaterialId(), materialId)) {
                    continue;
                }
                if (componentLineNo != null && !Objects.equals(comp.getLineNo(), componentLineNo)) {
                    continue;
                }
                hits.add(comp);
            }
        }
        if (hits.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "委外单 " + view.getDocNo() + " 没有物料 " + materialId + " 的组件行");
        }
        if (hits.size() > 1) {
            // 防御分支：ERP 自己的 validate 已禁止「同一成品行下组件物料重复」，正常单据走不到这里；
            // 留着是为了历史脏数据/将来放开多行组件时不至于随手挑第一行发错料
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "物料 " + materialId + " 在委外单有多行组件，请传 componentLineNo 指明行号");
        }
        return hits.get(0);
    }

    /** 本次发料后各组件的待发量（只回本次涉及的物料，避免把整单组件都吐给调用方） */
    private List<SubcontractIssueWriteResponse.ComponentPending> pendingOf(SubcontractView view,
                                                                          SubcontractIssueWriteRequest req) {
        Set<Long> materialIds = new HashSet<>();
        for (SubcontractIssueWriteRequest.Line line : req.getLines()) {
            materialIds.add(line.getMaterialId());
        }
        List<SubcontractIssueWriteResponse.ComponentPending> result = new ArrayList<>();
        for (SubcontractItemView item : view.getItems()) {
            if (item.getComponents() == null) {
                continue;
            }
            for (SubcontractComponentView comp : item.getComponents()) {
                if (!materialIds.contains(comp.getMaterialId())) {
                    continue;
                }
                SubcontractIssueWriteResponse.ComponentPending pending =
                        new SubcontractIssueWriteResponse.ComponentPending();
                pending.setMaterialId(comp.getMaterialId());
                pending.setLineNo(comp.getLineNo());
                pending.setRequiredQty(nz(comp.getRequiredQty()));
                pending.setIssuedQty(nz(comp.getIssuedQty()));
                pending.setPendingQty(nz(comp.getPendingQty()));
                result.add(pending);
            }
        }
        return result;
    }

    private String latestIssueNo(SubcontractView view) {
        if (view.getIssues() == null || view.getIssues().isEmpty()) {
            return null;
        }
        // issues 是「issue_date desc, id desc」，首条才是最新；取 size-1 会拿到最旧的一张
        return view.getIssues().get(0).getDocNo();
    }

    /**
     * M120 委外收货：MES 把外协厂送回的数量交给 ERP 收货。
     *
     * <p>三件事都交给 {@code SubcontractService.receive} 做（成品入库 {@code SUBCON_IN}、凭证 1405/1408/2202、
     * 加工费应付），这里只负责幂等、定位成品行、把权威金额回给 MES。MES 侧不重算成本。</p>
     */
    public SubcontractReceiptWriteResponse receive(String appKey, String bizNo,
                                                   SubcontractReceiptWriteRequest req, String requestHash) {
        validateReceipt(appKey, bizNo, req, requestHash);
        SysOpenIdempotency exists = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .eq(SysOpenIdempotency::getAppKey, appKey)
                .eq(SysOpenIdempotency::getIdemKey, req.getIdempotencyKey())
                .last("LIMIT 1"));
        if (exists != null) {
            if (!requestHash.equals(exists.getRequestHash())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT, "幂等键已用于不同的请求内容");
            }
            if (SysOpenIdempotencyStatus.SUCCESS.equals(exists.getStatus())) {
                return cachedReceiptResponse(exists.getResponseJson());
            }
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        PurSubcontract sub = subcontractService.findByDocNo(bizNo);
        if (sub == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "委外单 " + bizNo + " 不存在");
        }
        SubcontractView before = subcontractService.detail(sub.getId());

        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(API_SUBCONTRACT_RECEIPT);
        record.setRequestHash(requestHash);
        record.setStatus(SysOpenIdempotencyStatus.PROCESSING);
        record.setDocNo(bizNo);
        record.setRemark("委外收货:" + bizNo + " 行数:" + req.getLines().size());
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        SubcontractReceiptRequest receiptReq = new SubcontractReceiptRequest();
        receiptReq.setReceiptDate(req.getReceiptDate());
        List<SubcontractReceiptRequest.Line> lines = new ArrayList<>();
        for (SubcontractReceiptWriteRequest.Line line : req.getLines()) {
            SubcontractItemView item = resolveItem(before, line);
            SubcontractReceiptRequest.Line receiptLine = new SubcontractReceiptRequest.Line();
            receiptLine.setItemId(item.getId());
            receiptLine.setQuantity(line.getQuantity());
            receiptLine.setBatchNo(line.getBatchNo());
            receiptLine.setSerialNos(line.getSerialNos());
            lines.add(receiptLine);
        }
        receiptReq.setLines(lines);

        SubcontractView after = subcontractService.receive(sub.getId(), receiptReq);
        SubcontractDocView receipt = lastDoc(after.getReceipts(), after.getLastReceiptNo());

        SubcontractReceiptWriteResponse response = new SubcontractReceiptWriteResponse();
        response.setBizNo(after.getDocNo());
        response.setExternalNo(after.getExternalNo());
        response.setReceiptNo(receipt == null ? null : receipt.getDocNo());
        response.setPostedLines(lines.size());
        // 金额取本次收货单头（ERP 权威计算），不用「累计增量」倒推——收货可能把尾差一次吸掉
        response.setComponentCostAmount(receipt == null ? BigDecimal.ZERO : nz(receipt.getComponentCostAmount()));
        response.setProcessingAmount(receipt == null ? BigDecimal.ZERO : nz(receipt.getProcessingAmount()));
        response.setTotalAmount(receipt == null ? BigDecimal.ZERO : nz(receipt.getAmount()));
        response.setItemPending(itemPendingOf(after));
        response.setIdempotent(false);

        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);
        idemMapper.updateById(record);
        return response;
    }

    /**
     * 委外退料（M121）：外协厂没用完的组件退回我方仓库。
     *
     * <p>ERP 侧本来就有 {@code returnComponents}（SCT 退货单 + SUBCON_RET 入库 + 借 1405/贷 1408
     * + 组件 {@code issued} 回减 / {@code returned} 累加），这里只负责三件事：
     * 把 MES 的 {@code materialId} 换成 ERP 内部 {@code componentId}、幂等、把权威结果回给 MES。</p>
     *
     * <p><b>可退量不在这里算</b>：{@code 已发 − 已退 − 按收货比例消耗} 是 ERP 的口径，
     * {@code returnComponents} 自己会拦并给可读文案；开放层再算一遍只会多一处会漂的口径。</p>
     */
    @Transactional
    public SubcontractReturnWriteResponse returnComponents(String appKey, String bizNo,
                                                           SubcontractReturnWriteRequest req, String requestHash) {
        validateReturn(appKey, bizNo, req, requestHash);
        SysOpenIdempotency exists = idemMapper.selectOne(new LambdaQueryWrapper<SysOpenIdempotency>()
                .eq(SysOpenIdempotency::getAppKey, appKey)
                .eq(SysOpenIdempotency::getIdemKey, req.getIdempotencyKey())
                .last("LIMIT 1"));
        if (exists != null) {
            if (!requestHash.equals(exists.getRequestHash())) {
                throw new BusinessException(ErrorCode.IDEMPOTENCY_CONFLICT, "幂等键已用于不同的请求内容");
            }
            if (SysOpenIdempotencyStatus.SUCCESS.equals(exists.getStatus())) {
                return cachedReturnResponse(exists.getResponseJson());
            }
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        PurSubcontract sub = subcontractService.findByDocNo(bizNo);
        if (sub == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "委外单 " + bizNo + " 不存在");
        }
        SubcontractView before = subcontractService.detail(sub.getId());

        SysOpenIdempotency record = new SysOpenIdempotency();
        record.setAppKey(appKey);
        record.setIdemKey(req.getIdempotencyKey());
        record.setApi(API_SUBCONTRACT_RETURN);
        record.setRequestHash(requestHash);
        record.setStatus(SysOpenIdempotencyStatus.PROCESSING);
        record.setDocNo(bizNo);
        record.setRemark("委外退料:" + bizNo + " 行数:" + req.getLines().size());
        try {
            idemMapper.insert(record);
        } catch (DuplicateKeyException e) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "相同幂等键请求正在处理中，请稍后重试");
        }

        SubcontractReturnRequest returnReq = new SubcontractReturnRequest();
        returnReq.setReturnDate(req.getReturnDate());
        List<SubcontractReturnRequest.Line> lines = new ArrayList<>();
        for (SubcontractReturnWriteRequest.Line line : req.getLines()) {
            SubcontractComponentView comp = resolveComponent(before, line.getMaterialId(), line.getComponentLineNo());
            SubcontractReturnRequest.Line returnLine = new SubcontractReturnRequest.Line();
            returnLine.setComponentId(comp.getId());
            returnLine.setQuantity(line.getQuantity());
            returnLine.setBatchNo(line.getBatchNo());
            lines.add(returnLine);
        }
        returnReq.setLines(lines);

        SubcontractView after = subcontractService.returnComponents(sub.getId(), returnReq);
        SubcontractDocView returned = lastDoc(after.getReturns(), after.getLastReturnNo());

        SubcontractReturnWriteResponse response = new SubcontractReturnWriteResponse();
        response.setBizNo(after.getDocNo());
        response.setExternalNo(after.getExternalNo());
        response.setReturnNo(returned == null ? null : returned.getDocNo());
        response.setPostedLines(lines.size());
        // 退货单金额就是退回成本（returnDocs 把 total_cost_amount 映射进 amount），不在开放层重算
        response.setTotalCostAmount(returned == null ? BigDecimal.ZERO : nz(returned.getAmount()));
        response.setComponents(returnedComponentsOf(after, req));
        response.setLines(returnedLinesOf(returned));
        response.setIdempotent(false);

        try {
            record.setResponseJson(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果序列化失败");
        }
        record.setStatus(SysOpenIdempotencyStatus.SUCCESS);
        idemMapper.updateById(record);
        return response;
    }

    /** 本次退货明细（物料 + 数量 + 成本），供 MES 按领料行回写成本 */
    private List<SubcontractReturnWriteResponse.ReturnLine> returnedLinesOf(SubcontractDocView doc) {
        List<SubcontractReturnWriteResponse.ReturnLine> result = new ArrayList<>();
        if (doc == null || doc.getLines() == null) {
            return result;
        }
        int lineNo = 0;
        for (SubcontractDocView.Line line : doc.getLines()) {
            SubcontractReturnWriteResponse.ReturnLine out = new SubcontractReturnWriteResponse.ReturnLine();
            out.setLineNo(++lineNo);
            out.setMaterialId(line.getMaterialId());
            out.setQuantity(nz(line.getQuantity()));
            out.setCostAmount(nz(line.getAmount()));
            out.setUnitCost(nz(line.getUnitCost()));
            result.add(out);
        }
        return result;
    }

    /** 只回本次涉及的组件，数量取退后的状态（MES 一次刷到最新，不必再查一遍） */
    private List<SubcontractReturnWriteResponse.ComponentState> returnedComponentsOf(
            SubcontractView after, SubcontractReturnWriteRequest req) {
        Set<Long> wanted = new HashSet<>();
        for (SubcontractReturnWriteRequest.Line line : req.getLines()) {
            wanted.add(line.getMaterialId());
        }
        List<SubcontractReturnWriteResponse.ComponentState> result = new ArrayList<>();
        if (after.getItems() == null) {
            return result;
        }
        for (SubcontractItemView item : after.getItems()) {
            if (item.getComponents() == null) {
                continue;
            }
            for (SubcontractComponentView comp : item.getComponents()) {
                if (!wanted.contains(comp.getMaterialId())) {
                    continue;
                }
                SubcontractReturnWriteResponse.ComponentState state =
                        new SubcontractReturnWriteResponse.ComponentState();
                state.setMaterialId(comp.getMaterialId());
                state.setMaterialCode(comp.getMaterialCode());
                state.setIssuedQty(nz(comp.getIssuedQty()));
                state.setReturnedQty(nz(comp.getReturnedQty()));
                state.setReturnableQty(comp.getReturnableQty() != null
                        ? nz(comp.getReturnableQty())
                        : nz(comp.getIssuedQty()).subtract(nz(comp.getReturnedQty())));
                result.add(state);
            }
        }
        return result;
    }

    /** 成品行定位：按 materialId 匹配；同物料多行时用 itemLineNo 精确定位（本期 MES 只建一行，走不到该分支） */
    private SubcontractItemView resolveItem(SubcontractView view, SubcontractReceiptWriteRequest.Line line) {
        List<SubcontractItemView> hits = new ArrayList<>();
        for (SubcontractItemView item : view.getItems()) {
            if (!Objects.equals(item.getMaterialId(), line.getMaterialId())) {
                continue;
            }
            if (line.getItemLineNo() != null && item.getLineNo() != null
                    && !line.getItemLineNo().equals(item.getLineNo())) {
                continue;
            }
            hits.add(item);
        }
        if (hits.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该委外单没有这个成品行（物料 " + line.getMaterialId() + "）");
        }
        if (hits.size() > 1) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "同一物料在该委外单里有 " + hits.size() + " 行，请传 itemLineNo 指定");
        }
        return hits.get(0);
    }

    private List<SubcontractReceiptWriteResponse.ItemPending> itemPendingOf(SubcontractView view) {
        List<SubcontractReceiptWriteResponse.ItemPending> result = new ArrayList<>();
        for (SubcontractItemView item : view.getItems()) {
            SubcontractReceiptWriteResponse.ItemPending pending = new SubcontractReceiptWriteResponse.ItemPending();
            pending.setMaterialId(item.getMaterialId());
            pending.setMaterialCode(item.getMaterialCode());
            pending.setQuantity(nz(item.getQuantity()));
            pending.setReceivedQty(nz(item.getReceivedQty()));
            pending.setPendingQty(item.getPendingQty() != null
                    ? nz(item.getPendingQty()) : nz(item.getQuantity()).subtract(nz(item.getReceivedQty())));
            result.add(pending);
        }
        return result;
    }

    /** 取本次单号对应那张（漏填时退回列表首条＝最新，列表是倒序） */
    private SubcontractDocView lastDoc(List<SubcontractDocView> docs, String docNo) {
        if (docs == null || docs.isEmpty()) {
            return null;
        }
        if (StringUtils.hasText(docNo)) {
            for (SubcontractDocView doc : docs) {
                if (docNo.equals(doc.getDocNo())) {
                    return doc;
                }
            }
        }
        return docs.get(0);
    }

    private void validateReceipt(String appKey, String bizNo, SubcontractReceiptWriteRequest req, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
        if (!StringUtils.hasText(bizNo)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外单号不能为空");
        }
        if (req == null || !StringUtils.hasText(req.getIdempotencyKey())
                || !IDEM_PATTERN.matcher(req.getIdempotencyKey()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
        if (req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "收货明细不能为空");
        }
        if (req.getLines().size() > MAX_ISSUE_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一次最多收 " + MAX_ISSUE_LINES + " 行");
        }
        for (SubcontractReceiptWriteRequest.Line line : req.getLines()) {
            if (line.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "收货明细缺少 materialId");
            }
            if (line.getQuantity() == null || line.getQuantity().signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "收货数量必须大于 0");
            }
        }
    }

    private SubcontractReceiptWriteResponse cachedReceiptResponse(String json) {
        if (!StringUtils.hasText(json)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "幂等记录缺少结果，请稍后重试");
        }
        try {
            SubcontractReceiptWriteResponse cached = objectMapper.readValue(json, SubcontractReceiptWriteResponse.class);
            cached.setIdempotent(true);
            return cached;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果解析失败");
        }
    }

    /** 退料入参校验（M121）：与发料同一套幂等键与行数上限，数量必须为正 */
    private void validateReturn(String appKey, String bizNo, SubcontractReturnWriteRequest req, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
        if (req == null || !StringUtils.hasText(req.getIdempotencyKey())
                || !IDEM_PATTERN.matcher(req.getIdempotencyKey()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
        if (!StringUtils.hasText(bizNo) || !EXTERNAL_PATTERN.matcher(bizNo).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外单号必填且合法（1-64 位字母数字及 _.:-）");
        }
        if (req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退料明细不能为空");
        }
        if (req.getLines().size() > MAX_ISSUE_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一次最多退 " + MAX_ISSUE_LINES + " 行");
        }
        for (SubcontractReturnWriteRequest.Line line : req.getLines()) {
            if (line.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "退料明细缺少 materialId");
            }
            if (line.getQuantity() == null || line.getQuantity().signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "退料数量必须大于 0");
            }
        }
    }

    private SubcontractReturnWriteResponse cachedReturnResponse(String json) {
        if (!StringUtils.hasText(json)) {
            throw new BusinessException(ErrorCode.IDEMPOTENCY_PROCESSING, "幂等记录缺少结果，请稍后重试");
        }
        try {
            SubcontractReturnWriteResponse cached =
                    objectMapper.readValue(json, SubcontractReturnWriteResponse.class);
            cached.setIdempotent(true);
            return cached;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果解析失败");
        }
    }

    private void validateIssue(String appKey, String bizNo, SubcontractIssueWriteRequest req, String requestHash) {
        if (!StringUtils.hasText(appKey) || !StringUtils.hasText(requestHash)) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED, "缺少开放平台认证上下文");
        }
        if (req == null || !StringUtils.hasText(req.getIdempotencyKey())
                || !IDEM_PATTERN.matcher(req.getIdempotencyKey()).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "幂等键不合法（4-128 位字母数字及 _.:-）");
        }
        if (!StringUtils.hasText(bizNo) || !EXTERNAL_PATTERN.matcher(bizNo).matches()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "委外单号必填且合法（1-64 位字母数字及 _.:-）");
        }
        if (req.getLines() == null || req.getLines().isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发料明细不能为空");
        }
        if (req.getLines().size() > MAX_ISSUE_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "一次最多发 " + MAX_ISSUE_LINES + " 行");
        }
        for (SubcontractIssueWriteRequest.Line line : req.getLines()) {
            if (line.getMaterialId() == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "发料明细的物料必填");
            }
            if (line.getQuantity() == null || line.getQuantity().signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "发料数量必须大于 0");
            }
        }
    }

    private SubcontractIssueWriteResponse cachedIssueResponse(String json) {
        try {
            SubcontractIssueWriteResponse response =
                    objectMapper.readValue(json, SubcontractIssueWriteResponse.class);
            response.setIdempotent(true);
            return response;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "幂等结果反序列化失败");
        }
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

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
            item.setPendingQty(nz(line.getQuantity()).subtract(item.getReceivedQty()));
            item.setComponentCount(line.getComponents() == null ? 0 : line.getComponents().size());
            List<SubcontractStatusView.Component> components = new ArrayList<>();
            if (line.getComponents() != null) {
                for (SubcontractComponentView comp : line.getComponents()) {
                    SubcontractStatusView.Component component = new SubcontractStatusView.Component();
                    component.setLineNo(comp.getLineNo());
                    component.setMaterialId(comp.getMaterialId());
                    component.setMaterialCode(comp.getMaterialCode());
                    component.setMaterialName(comp.getMaterialName());
                    component.setQtyPerUnit(comp.getQtyPerUnit());
                    component.setRequiredQty(nz(comp.getRequiredQty()));
                    component.setIssuedQty(nz(comp.getIssuedQty()));
                    // M124：已发料成本（1408 上挂的金额），MES 用它交叉校验各次发料行成本之和
                    component.setIssuedAmount(nz(comp.getIssuedAmount()));
                    // M121：可退量直接取 buildView 算好的值（与 returnComponents 校验同一口径，不在这里重算）
                    component.setReturnedQty(nz(comp.getReturnedQty()));
                    component.setReturnableQty(comp.getReturnableQty() != null
                            ? nz(comp.getReturnableQty())
                            : nz(comp.getIssuedQty()).subtract(nz(comp.getReturnedQty())));
                    component.setPendingQty(nz(comp.getPendingQty()));
                    components.add(component);
                }
            }
            item.setComponents(components);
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
