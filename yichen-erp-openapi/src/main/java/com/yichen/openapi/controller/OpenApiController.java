package com.yichen.openapi.controller;

import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.dto.SerialAvailableView;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.Result;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.entity.InvStock;
import com.yichen.openapi.dto.InventoryCostView;
import com.yichen.openapi.dto.OpenBatchStockView;
import com.yichen.openapi.dto.OpenPage;
import com.yichen.openapi.dto.OpenSalesItemView;
import com.yichen.openapi.dto.OpenStockSummaryView;
import com.yichen.openapi.dto.OpenApiTransactionView;
import com.yichen.openapi.dto.PurchaseInTransitBucketView;
import com.yichen.openapi.dto.PurchaseInTransitView;
import com.yichen.openapi.dto.ReceiptBreakdownView;
import com.yichen.openapi.dto.RequisitionProgressView;
import com.yichen.openapi.dto.SubcontractStatusView;
import com.yichen.purchase.dto.SubcontractIssueView;
import com.yichen.openapi.service.OpenApiBatchQueryService;
import com.yichen.openapi.service.OpenApiQueryService;
import com.yichen.openapi.service.OpenApiReceiptBreakdownService;
import com.yichen.openapi.service.OpenApiSubcontractService;
import com.yichen.openapi.service.OpenApiTransactionService;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.sales.entity.SalesOrder;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 开放平台只读同步接口：由 OpenApiSignatureFilter 完成签名认证，scope 控制访问范围。
 */
@RestController
@RequestMapping("/api/v1/open/v1")
@RequiredArgsConstructor
public class OpenApiController {

    private final OpenApiQueryService queryService;
    private final OpenApiTransactionService transactionService;
    private final OpenApiBatchQueryService batchQueryService;
    private final OpenApiSubcontractService subcontractService;
    private final OpenApiReceiptBreakdownService receiptBreakdownService;

    @GetMapping("/ping")
    public Result<Map<String, Object>> ping(Authentication authentication) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("app", authentication.getName());
        data.put("tenantId", String.valueOf(TenantContext.getTenantId()));
        data.put("serverTime", LocalDateTime.now().toString());
        data.put("scopes", authentication.getAuthorities().stream()
                .map(a -> a.getAuthority())
                .filter(a -> a.startsWith("SCOPE_"))
                .map(a -> a.substring(6))
                .sorted().toList());
        return Result.ok(data);
    }

    @GetMapping("/base/materials")
    @PreAuthorize("hasAuthority('SCOPE_base:read')")
    public Result<OpenPage<BaseMaterial>> materials(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.materials(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @GetMapping("/base/customers")
    @PreAuthorize("hasAuthority('SCOPE_base:read')")
    public Result<OpenPage<BaseCustomer>> customers(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.customers(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @GetMapping("/base/suppliers")
    @PreAuthorize("hasAuthority('SCOPE_base:read')")
    public Result<OpenPage<BaseSupplier>> suppliers(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.suppliers(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @GetMapping("/base/warehouses")
    @PreAuthorize("hasAuthority('SCOPE_base:read')")
    public Result<OpenPage<BaseWarehouse>> warehouses(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.warehouses(pageNum, pageSize, keyword, updatedTimeAfter));
    }

    @GetMapping("/inventory/stocks")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<OpenPage<InvStock>> stocks(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) Long materialId,
            @RequestParam(required = false) Long warehouseId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.stocks(pageNum, pageSize, materialId, warehouseId, updatedTimeAfter));
    }

    /**
     * 批次级可用库存（M112）：MES 领料选批的数据源。
     *
     * <p>只回真实批次桶，<b>刻意不返回 {@code DEFAULT}</b>（那是「不按批次管理」的公共桶，
     * 当批次返回会诱导下游造假批次）。某物料无任何行 = 该物料应「不选批次、由 ERP 自动 FIFO」。
     * 按到期日 FEFO 排序（无到期日排最后），排序只在这里做。
     */
    @GetMapping("/inventory/batches")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<List<OpenBatchStockView>> batches(
            @RequestParam(defaultValue = "") String materialIds,
            @RequestParam Long warehouseId,
            @RequestParam(defaultValue = "true") boolean onlyAvailable) {
        List<Long> wanted = materialIds.isBlank() ? List.of()
                : java.util.Arrays.stream(materialIds.split(",")).map(String::trim)
                        .filter(s -> !s.isEmpty()).map(Long::valueOf).toList();
        return Result.ok(batchQueryService.batches(wanted, warehouseId, onlyAvailable));
    }

    /**
     * 按业务单号反查库存流水（M106 对账）：MES 用它核对「推过去的单，ERP 落成了什么」。
     *
     * <p>{@code bizNos} 为逗号分隔的业务单号（领料单号 / 退料单号 / 工单号），单批上限 100；
     * 只返回 MES 生产流水（{@code MES_WORK_ORDER} 入库 / {@code MES_ISSUE} 出库），并带上关联凭证号。
     */
    @GetMapping("/inventory/transactions")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<List<OpenApiTransactionView>> transactions(
            @RequestParam(defaultValue = "") String bizNos) {
        List<String> wanted = bizNos.isBlank() ? List.of()
                : java.util.Arrays.stream(bizNos.split(",")).map(String::trim).toList();
        return Result.ok(transactionService.byBizNos(wanted));
    }

    /**
     * 可选序列号清单（M67）：给 MES 领料/退料/报废的「选号」弹窗用。
     *
     * <p>只返回 {@code inv_stock} 非限制量 &gt; 0 且档案 ACTIVE 的件；物料不存在 / 不按序列号管理 /
     * 该仓无在库件，一律 <b>空数组</b>而不是报错（客户端据此显示不同文案）。
     */
    @GetMapping("/inventory/serials")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<List<SerialAvailableView>> serials(
            @RequestParam Long materialId,
            @RequestParam(required = false) Long warehouseId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "500") int limit) {
        return Result.ok(queryService.serials(materialId, warehouseId, keyword, limit));
    }

    /**
     * 按物料批量汇总库存（M24-B）：MRP 净需求抵减用。跨仓跨批求和，只回有台账行的物料（没返回 = 结存 0）。
     * 物料最多 50 个，超出抛 10001 而不是静默截断。
     */
    @GetMapping("/inventory/stock-summary")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<List<OpenStockSummaryView>> stockSummary(
            @RequestParam(defaultValue = "") String materialIds) {
        List<Long> wanted = materialIds.isBlank() ? List.of()
                : java.util.Arrays.stream(materialIds.split(",")).map(String::trim)
                        .filter(s -> !s.isEmpty()).map(Long::valueOf).toList();
        return Result.ok(queryService.stockSummary(wanted));
    }

    @GetMapping("/purchase/orders")
    @PreAuthorize("hasAuthority('SCOPE_purchase:read')")
    public Result<OpenPage<PurchaseOrder>> purchaseOrders(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.purchaseOrders(pageNum, pageSize, keyword, status, updatedTimeAfter));
    }

    /**
     * 采购申请执行进度（MES 回查）：一次最多 20 个 PR 单号，逗号分隔。
     * 查不到的单号返回 status = MISSING，与「未转单」区分开。
     */
    @GetMapping("/purchase/requisitions/status")
    @PreAuthorize("hasAuthority('SCOPE_purchase:read')")
    public Result<List<RequisitionProgressView>> requisitionStatus(
            @RequestParam(defaultValue = "") String docNos) {
        List<String> wanted = docNos.isBlank() ? List.of() : List.of(docNos.split(","));
        return Result.ok(queryService.requisitionProgress(wanted));
    }

    /**
     * 委外加工单状态回查（M118）：按 MES 工单号批量，最多 20 个，逗号分隔。
     * MES 下发前查「是否已建单」，收货后查「收了多少」——行上带 receivedQty。
     */
    @GetMapping("/purchase/subcontracts")
    @PreAuthorize("hasAuthority('SCOPE_purchase:read')")
    public Result<List<SubcontractStatusView>> subcontracts(
            @RequestParam(defaultValue = "") String externalNos) {
        List<String> wanted = externalNos.isBlank() ? List.of() : List.of(externalNos.split(","));
        return Result.ok(subcontractService.status(wanted));
    }

    /**
     * 委外发料单明细（M124）：按委外单号取该单全部发料单 + 行成本。
     *
     * <p>MES 回填委外发料成本时用它：每张 ERP 发料单带 {@code externalNo}（MES 领料单号），
     * 两边按单号精确匹配，不按物料/数量/日期猜。M124 之前的老单 {@code externalNo} 为空，
     * MES 侧会如实计入「未匹配」。</p>
     */
    @GetMapping("/purchase/subcontracts/{bizNo}/issues")
    @PreAuthorize("hasAuthority('SCOPE_purchase:read')")
    public Result<List<SubcontractIssueView>> subcontractIssues(@PathVariable String bizNo) {
        return Result.ok(subcontractService.issues(bizNo));
    }

    /**
     * 完工入库分项完整性（M125 只读）：MES 用它决定「哪些工单还需要发一次重估」。
     *
     * <p>为什么要它：{@code finished_cost_amount} 只是金额口径，「金额对了但流水三列分项全空」
     * 这批用金额判不出来（真机 71 笔完工入库里 64 笔是这个形态）。补分项不动金额——
     * ERP 在「目标金额一致（SKIPPED）」分支里同样回填三列，所以 MES 只需把带分项的重估请求发过来。
     *
     * <p>scope 用 {@code inventory:read} 而不是新开 {@code production:read}：数据源就是
     * {@code inv_transaction}，与 {@code /inventory/transactions} 同域；新开 scope 会让已发凭据的
     * 开放应用（真机 MES 用的那个）直接 403，需要运维改数据才能恢复。
     */
    @GetMapping("/production/receipt-breakdowns")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<List<ReceiptBreakdownView>> receiptBreakdowns(
            @RequestParam(defaultValue = "") String workOrderNos) {
        List<String> wanted = workOrderNos.isBlank() ? List.of()
                : java.util.Arrays.stream(workOrderNos.split(",")).map(String::trim).toList();
        return Result.ok(receiptBreakdownService.breakdowns(wanted));
    }

    /**
     * 采购在途（MES 算建议采购量）：按物料批量，最多 50 个；只返回有在途的物料。
     */
    @GetMapping("/purchase/in-transit")
    @PreAuthorize("hasAuthority('SCOPE_purchase:read')")
    public Result<List<PurchaseInTransitView>> purchaseInTransit(
            @RequestParam(defaultValue = "") String materialIds) {
        List<Long> wanted = materialIds.isBlank() ? List.of()
                : java.util.Arrays.stream(materialIds.split(",")).map(String::trim)
                        .filter(s -> !s.isEmpty()).map(Long::valueOf).toList();
        return Result.ok(queryService.purchaseInTransit(wanted));
    }

    /**
     * 采购在途按到货日分档（M24-F）：MES 的 MRP 用它在需求日的维度上抵减在途。
     *
     * <p>与 {@code /purchase/in-transit} 并行存在：老 MES 继续读汇总口径，新 MES 读分档，
     * 升级窗口内不会出现「旧客户端把新结构读成 0」的静默错算。
     */
    @GetMapping("/purchase/in-transit/dated")
    @PreAuthorize("hasAuthority('SCOPE_purchase:read')")
    public Result<List<PurchaseInTransitBucketView>> purchaseInTransitDated(
            @RequestParam(defaultValue = "") String materialIds) {
        List<Long> wanted = materialIds.isBlank() ? List.of()
                : java.util.Arrays.stream(materialIds.split(",")).map(String::trim)
                        .filter(s -> !s.isEmpty()).map(Long::valueOf).toList();
        return Result.ok(queryService.purchaseInTransitDated(wanted));
    }

    /**
     * 库存成本回读（M21-A）：按业务单号（MES 发料/退料 externalNo）批量拿成本，最多 50 个。
     * 一张单多行时返回多行流水；查不到不补空行。
     */
    @GetMapping("/inventory/costs")
    @PreAuthorize("hasAuthority('SCOPE_inventory:read')")
    public Result<List<InventoryCostView>> inventoryCosts(
            @RequestParam(defaultValue = "") String bizNos) {
        List<String> wanted = bizNos.isBlank() ? List.of() : List.of(bizNos.split(","));
        return Result.ok(queryService.transactionCosts(wanted));
    }

    /**
     * 待交销售订单行（M24-A）：MRP 的需求源。只回已审核订单里还有未交量的行。
     * 行交期为空时退回订单日期并置 dateFallback=true。
     */
    @GetMapping("/sales/open-items")
    @PreAuthorize("hasAuthority('SCOPE_sales:read')")
    public Result<OpenPage<OpenSalesItemView>> openSalesItems(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "200") long pageSize,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "结束日期不能早于开始日期");
        }
        return Result.ok(queryService.openSalesItems(pageNum, pageSize, from, to));
    }

    @GetMapping("/sales/orders")
    @PreAuthorize("hasAuthority('SCOPE_sales:read')")
    public Result<OpenPage<SalesOrder>> salesOrders(
            @RequestParam(defaultValue = "1") long pageNum,
            @RequestParam(defaultValue = "50") long pageSize,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime updatedTimeAfter) {
        return Result.ok(queryService.salesOrders(pageNum, pageSize, keyword, status, updatedTimeAfter));
    }
}
