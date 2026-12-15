package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.framework.config.TenantContext;
import com.yichen.purchase.entity.PurchaseOrder;
import com.yichen.purchase.mapper.PurchaseOrderMapper;
import com.yichen.purchase.service.PurchaseOrderService;
import com.yichen.sales.entity.SalesOrder;
import com.yichen.sales.mapper.SalesOrderMapper;
import com.yichen.sales.service.SalesOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 驳回回草稿：仅 REJECTED 可回退、清空审核痕迹、回退后可删除；非法状态拒绝。
 */
@SpringBootTest
@ActiveProfiles("test")
class ReopenOrderIntegrationTest {

    @Autowired private PurchaseOrderService purchaseService;
    @Autowired private SalesOrderService salesService;
    @Autowired private PurchaseOrderMapper purchaseMapper;
    @Autowired private SalesOrderMapper salesMapper;

    private static final String P_DOC = "REOPEN-TEST-P";
    private static final String S_DOC = "REOPEN-TEST-S";

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
        purchaseMapper.delete(new LambdaQueryWrapper<PurchaseOrder>().likeRight(PurchaseOrder::getDocNo, P_DOC));
        salesMapper.delete(new LambdaQueryWrapper<SalesOrder>().likeRight(SalesOrder::getDocNo, S_DOC));
    }

    private PurchaseOrder putPurchase(String status) {
        PurchaseOrder o = new PurchaseOrder();
        o.setDocNo(P_DOC);
        o.setSupplierId(1L);
        o.setOrderDate(LocalDate.now());
        o.setStatus(status);
        if ("REJECTED".equals(status)) {
            o.setAuditorId(99L);
            o.setAuditTime(LocalDateTime.now());
        }
        o.setDeleted(false);
        purchaseMapper.insert(o);
        return o;
    }

    private SalesOrder putSales(String status) {
        SalesOrder o = new SalesOrder();
        o.setDocNo(S_DOC);
        o.setCustomerId(1L);
        o.setOrderDate(LocalDate.now());
        o.setStatus(status);
        if ("REJECTED".equals(status)) {
            o.setAuditorId(99L);
            o.setAuditTime(LocalDateTime.now());
        }
        o.setDeleted(false);
        salesMapper.insert(o);
        return o;
    }

    @Test
    void purchaseReopenRejectedToDraftAndDeletable() {
        PurchaseOrder o = putPurchase("REJECTED");
        purchaseService.reopenToDraft(o.getId());

        PurchaseOrder after = purchaseMapper.selectById(o.getId());
        assertEquals("DRAFT", after.getStatus());
        assertNull(after.getAuditorId(), "回草稿应清空审核人");
        assertNull(after.getAuditTime(), "回草稿应清空审核时间");

        purchaseService.delete(o.getId());
        assertNull(purchaseMapper.selectById(o.getId()), "回草稿后可删除");
    }

    @Test
    void purchaseReopenRejectsNonRejected() {
        PurchaseOrder o = putPurchase("SUBMITTED");
        assertThrows(BusinessException.class, () -> purchaseService.reopenToDraft(o.getId()));
        assertEquals("SUBMITTED", purchaseMapper.selectById(o.getId()).getStatus());
    }

    @Test
    void salesReopenRejectedToDraftAndDeletable() {
        SalesOrder o = putSales("REJECTED");
        salesService.reopenToDraft(o.getId());

        SalesOrder after = salesMapper.selectById(o.getId());
        assertEquals("DRAFT", after.getStatus());
        assertNull(after.getAuditorId());
        assertNull(after.getAuditTime());

        salesService.delete(o.getId());
        assertNull(salesMapper.selectById(o.getId()));
    }

    @Test
    void salesReopenRejectsApproved() {
        SalesOrder o = putSales("APPROVED");
        assertThrows(BusinessException.class, () -> salesService.reopenToDraft(o.getId()));
        assertEquals("APPROVED", salesMapper.selectById(o.getId()).getStatus());
    }
}
