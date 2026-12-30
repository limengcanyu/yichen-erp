package com.yichen.openapi.controller;

import com.yichen.common.Result;
import com.yichen.openapi.dto.CostAdjustRequest;
import com.yichen.openapi.dto.CostAdjustResponse;
import com.yichen.openapi.dto.QualityReleaseRequest;
import com.yichen.openapi.dto.QualityReleaseResponse;
import com.yichen.openapi.dto.RequisitionWriteRequest;
import com.yichen.openapi.dto.RequisitionWriteResponse;
import com.yichen.openapi.dto.SalesPromiseWriteRequest;
import com.yichen.openapi.dto.SalesPromiseWriteResponse;
import com.yichen.openapi.dto.StockWriteRequest;
import com.yichen.openapi.dto.StockWriteResponse;
import com.yichen.openapi.dto.SubcontractIssueWriteRequest;
import com.yichen.openapi.dto.SubcontractIssueWriteResponse;
import com.yichen.openapi.dto.SubcontractReceiptWriteRequest;
import com.yichen.openapi.dto.SubcontractReceiptWriteResponse;
import com.yichen.openapi.dto.SubcontractReturnWriteRequest;
import com.yichen.openapi.dto.SubcontractReturnWriteResponse;
import com.yichen.openapi.dto.SubcontractWriteRequest;
import com.yichen.openapi.dto.SubcontractWriteResponse;
import com.yichen.openapi.service.OpenApiCostAdjustService;
import com.yichen.openapi.service.OpenApiQualityReleaseService;
import com.yichen.openapi.service.OpenApiRequisitionService;
import com.yichen.openapi.service.OpenApiSubcontractService;
import com.yichen.openapi.service.OpenApiWriteService;
import com.yichen.openapi.service.SalesPromiseWriteService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * 开放平台写接口：由 OpenApiSignatureFilter 完成 HMAC 签名认证与租户注入，
 * 写操作额外要求 inventory:write scope，并通过请求体 idempotencyKey 保证幂等。
 */
@RestController
@RequestMapping("/api/v1/open/v1")
@RequiredArgsConstructor
public class OpenApiWriteController {

    private final OpenApiWriteService writeService;
    private final OpenApiRequisitionService requisitionService;
    private final OpenApiQualityReleaseService qualityReleaseService;
    private final OpenApiCostAdjustService costAdjustService;
    private final SalesPromiseWriteService salesPromiseService;
    private final OpenApiSubcontractService subcontractService;

    /** MES 工单完工入库 */
    @PostMapping("/inventory/inbound")
    @PreAuthorize("hasAuthority('SCOPE_inventory:write')")
    public Result<StockWriteResponse> inbound(@RequestBody StockWriteRequest req,
                                              HttpServletRequest request) {
        return Result.ok(writeService.write(appKey(request), OpenApiWriteService.API_INBOUND,
                req, bodyHash(request)));
    }

    /** 委外领料 / 生产领料出库 */
    @PostMapping("/inventory/outbound")
    @PreAuthorize("hasAuthority('SCOPE_inventory:write')")
    public Result<StockWriteResponse> outbound(@RequestBody StockWriteRequest req,
                                               HttpServletRequest request) {
        return Result.ok(writeService.write(appKey(request), OpenApiWriteService.API_OUTBOUND,
                req, bodyHash(request)));
    }

    /**
     * 质检判定回写：MES 检验单确认后按判定自动搬库存状态
     * （合格/让步 → 非限制，不合格 → 冻结），无需仓库再手开状态转移单
     */
    @PostMapping("/inventory/quality-release")
    @PreAuthorize("hasAuthority('SCOPE_inventory:write')")
    public Result<QualityReleaseResponse> qualityRelease(@RequestBody QualityReleaseRequest req,
                                                         HttpServletRequest request) {
        return Result.ok(qualityReleaseService.release(appKey(request), req, bodyHash(request)));
    }

    /**
     * 产成品成本重估（M22-B）：MES 事后补齐领料成本后，把已按默认价入库的成品金额
     * 纠正到工单实际材料成本（只调金额不调数量，另记 COST_ADJ 流水与调整单）
     */
    @PostMapping("/inventory/cost-adjust")
    @PreAuthorize("hasAuthority('SCOPE_inventory:write')")
    public Result<CostAdjustResponse> costAdjust(@RequestBody CostAdjustRequest req,
                                                 HttpServletRequest request) {
        return Result.ok(costAdjustService.adjust(appKey(request), req, bodyHash(request)));
    }

    /** MES 净需求 → ERP 采购申请（请购单） */
    @PostMapping("/purchase/requisitions")
    @PreAuthorize("hasAuthority('SCOPE_purchase:write')")
    public Result<RequisitionWriteResponse> requisition(@RequestBody RequisitionWriteRequest req,
                                                        HttpServletRequest request) {
        return Result.ok(requisitionService.write(appKey(request), req, bodyHash(request)));
    }

    /**
     * 销售承诺日回写（M28）：MES 交期承诺算出能交的日子后落到销售订单行。
     * 只更 promised_date 一列，且不参与 MRP 需求日——需求日永远取客户要求日。
     */
    @PostMapping("/sales/promises")
    @PreAuthorize("hasAuthority('SCOPE_sales:write')")
    public Result<SalesPromiseWriteResponse> salesPromises(@RequestBody SalesPromiseWriteRequest req,
                                                           HttpServletRequest request) {
        return Result.ok(salesPromiseService.write(appKey(request), req, bodyHash(request)));
    }

    /**
     * MES 委外工序 → ERP 委外加工单（M118）：一个工单的一个委外工序建一张单，建完即提交。
     * 业务键 externalNo + sourceRef 与 idempotencyKey 双重幂等，重推不会重复建单。
     */
    @PostMapping("/purchase/subcontracts")
    @PreAuthorize("hasAuthority('SCOPE_purchase:write')")
    public Result<SubcontractWriteResponse> subcontract(@RequestBody SubcontractWriteRequest req,
                                                        HttpServletRequest request) {
        return Result.ok(subcontractService.write(appKey(request), req, bodyHash(request)));
    }

    /** MES 委外发料（M119）：由 ERP 一次完成 SUBCON_OUT 出库与记账，不走 outbound */
    @PostMapping("/purchase/subcontracts/{bizNo}/issues")
    @PreAuthorize("hasAuthority('SCOPE_purchase:write')")
    public Result<SubcontractIssueWriteResponse> subcontractIssue(@PathVariable String bizNo,
                                                                  @RequestBody SubcontractIssueWriteRequest req,
                                                                  HttpServletRequest request) {
        return Result.ok(subcontractService.issue(appKey(request), bizNo, req, bodyHash(request)));
    }

    /** MES 委外收货（M120）：ERP 收货入库为准，MES 完工入库按已收量扣减 */
    @PostMapping("/purchase/subcontracts/{bizNo}/receipts")
    @PreAuthorize("hasAuthority('SCOPE_purchase:write')")
    public Result<SubcontractReceiptWriteResponse> subcontractReceipt(@PathVariable String bizNo,
                                                                      @RequestBody SubcontractReceiptWriteRequest req,
                                                                      HttpServletRequest request) {
        return Result.ok(subcontractService.receive(appKey(request), bizNo, req, bodyHash(request)));
    }

    /** MES 委外退料（M121）：组件退回我方仓库，ERP 记 SCT 退货单并回冲 1408（不再走普通反向入库） */
    @PostMapping("/purchase/subcontracts/{bizNo}/returns")
    @PreAuthorize("hasAuthority('SCOPE_purchase:write')")
    public Result<SubcontractReturnWriteResponse> subcontractReturn(@PathVariable String bizNo,
                                                                    @RequestBody SubcontractReturnWriteRequest req,
                                                                    HttpServletRequest request) {
        return Result.ok(subcontractService.returnComponents(appKey(request), bizNo, req, bodyHash(request)));
    }

    private String appKey(HttpServletRequest request) {
        return (String) request.getAttribute("openapi.appKey");
    }

    private String bodyHash(HttpServletRequest request) {
        return (String) request.getAttribute("openapi.bodyHash");
    }
}
