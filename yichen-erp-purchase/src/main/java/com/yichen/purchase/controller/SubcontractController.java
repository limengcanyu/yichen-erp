package com.yichen.purchase.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.yichen.common.Result;
import com.yichen.purchase.dto.SubcontractIssueRequest;
import com.yichen.purchase.dto.SubcontractReceiptRequest;
import com.yichen.purchase.dto.SubcontractReturnRequest;
import com.yichen.purchase.dto.SubcontractSaveRequest;
import com.yichen.purchase.dto.SubcontractView;
import com.yichen.purchase.entity.PurSubcontract;
import com.yichen.purchase.service.SubcontractService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 委外加工（M60）：加工单 CRUD + 审批提交 + 发料 / 收货 / 退料 / 关单。
 *
 * <p>审批的「通过/驳回」走既有 /api/v1/workflow（M30），本控制器只负责发起。</p>
 */
@RestController
@RequestMapping("/api/v1/purchase/subcontracts")
@RequiredArgsConstructor
public class SubcontractController {

    private final SubcontractService subcontractService;

    @GetMapping
    @PreAuthorize("hasAuthority('purchase:subcontract')")
    public Result<IPage<PurSubcontract>> page(@RequestParam(defaultValue = "1") long pageNum,
                                              @RequestParam(defaultValue = "20") long pageSize,
                                              @RequestParam(required = false) String keyword,
                                              @RequestParam(required = false) String status,
                                              @RequestParam(required = false) Long supplierId) {
        return Result.ok(subcontractService.page(pageNum, pageSize, keyword, status, supplierId));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:subcontract')")
    public Result<SubcontractView> detail(@PathVariable Long id) {
        return Result.ok(subcontractService.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('purchase:subcontract:edit')")
    public Result<Long> create(@RequestBody SubcontractSaveRequest req) {
        return Result.ok(subcontractService.create(req));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:subcontract:edit')")
    public Result<Void> update(@PathVariable Long id, @RequestBody SubcontractSaveRequest req) {
        subcontractService.update(id, req);
        return Result.ok();
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('purchase:subcontract:delete')")
    public Result<Void> delete(@PathVariable Long id) {
        subcontractService.deleteSubcontract(id);
        return Result.ok();
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAuthority('purchase:subcontract:submit')")
    public Result<Void> submit(@PathVariable Long id) {
        subcontractService.submit(id);
        return Result.ok();
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasAuthority('purchase:subcontract:audit')")
    public Result<Void> approve(@PathVariable Long id) {
        subcontractService.approve(id);
        return Result.ok();
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasAuthority('purchase:subcontract:audit')")
    public Result<Void> reject(@PathVariable Long id, @RequestBody(required = false) Map<String, String> body) {
        subcontractService.reject(id, body == null ? null : body.get("comment"));
        return Result.ok();
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasAuthority('purchase:subcontract:audit')")
    public Result<SubcontractView> close(@PathVariable Long id) {
        return Result.ok(subcontractService.close(id));
    }

    @PostMapping("/{id}/issues")
    @PreAuthorize("hasAuthority('purchase:subcontract:issue')")
    public Result<SubcontractView> issue(@PathVariable Long id, @RequestBody SubcontractIssueRequest req) {
        return Result.ok(subcontractService.issue(id, req));
    }

    @PostMapping("/{id}/receipts")
    @PreAuthorize("hasAuthority('purchase:subcontract:receive')")
    public Result<SubcontractView> receive(@PathVariable Long id, @RequestBody SubcontractReceiptRequest req) {
        return Result.ok(subcontractService.receive(id, req));
    }

    @PostMapping("/{id}/returns")
    @PreAuthorize("hasAuthority('purchase:subcontract:receive')")
    public Result<SubcontractView> returnComponents(@PathVariable Long id,
                                                    @RequestBody SubcontractReturnRequest req) {
        return Result.ok(subcontractService.returnComponents(id, req));
    }
}
