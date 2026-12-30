package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.openapi.dto.ReceiptBreakdownView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 完工入库分项完整性（M125，只读）。
 *
 * <p>存在的理由：MES 侧 {@code finished_cost_amount} 只有金额口径，用它判断「要不要重估」会漏掉
 * 「金额恰好一致、但 ERP 入库流水三列分项全空」这批（真机 71 笔完工入库里 64 笔是这个形态）。
 * 补分项不需要动金额——ERP 的 {@code InvCostAdjustService} 在「金额一致（SKIPPED）」分支里
 * 同样会回填三列，所以 MES 只要把带分项的重估请求发过来就行；本接口负责告诉它「发给谁」。
 *
 * <p>只读：不改流水、不产生凭证。判据与生产成本报表的 {@code RECEIPT_UNSPLIT} 严格同口径
 * （三列全 NULL 才算未拆），避免「报表说缺、清单说齐」。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpenApiReceiptBreakdownService {

    private static final String TRANS_TYPE_MES_IN = "MES_IN";
    private static final String BIZ_TYPE_MES_WORK_ORDER = "MES_WORK_ORDER";

    /** 单批上限：口径与 /inventory/transactions 一致，防止一次拖全库 */
    private static final int MAX_BATCH = 100;

    private final InvTransactionMapper transactionMapper;

    /**
     * @param workOrderNos 工单号列表（空 = 返回空数组，刻意不扫全库：调用方不点名就不猜它要什么）
     */
    public List<ReceiptBreakdownView> breakdowns(List<String> workOrderNos) {
        if (workOrderNos == null || workOrderNos.isEmpty()) {
            return List.of();
        }
        Set<String> wanted = new LinkedHashSet<>();
        for (String no : workOrderNos) {
            if (no == null || no.isBlank()) {
                continue;
            }
            wanted.add(no.trim());
            if (wanted.size() >= MAX_BATCH) {
                break;
            }
        }
        if (wanted.isEmpty()) {
            return List.of();
        }
        List<InvTransaction> rows = transactionMapper.selectList(new LambdaQueryWrapper<InvTransaction>()
                .eq(InvTransaction::getTransType, TRANS_TYPE_MES_IN)
                .eq(InvTransaction::getBizType, BIZ_TYPE_MES_WORK_ORDER)
                .in(InvTransaction::getBizNo, wanted));
        List<ReceiptBreakdownView> out = new ArrayList<>();
        for (String no : wanted) {
            ReceiptBreakdownView view = new ReceiptBreakdownView();
            view.setWorkOrderNo(no);
            view.setReceiptCount(0);
            view.setUnsplitCount(0);
            view.setUnsplitAmount(BigDecimal.ZERO);
            view.setReceiptAmount(BigDecimal.ZERO);
            out.add(view);
        }
        for (InvTransaction row : rows) {
            ReceiptBreakdownView view = out.stream()
                    .filter(v -> v.getWorkOrderNo().equals(row.getBizNo()))
                    .findFirst().orElse(null);
            if (view == null) {
                continue;
            }
            BigDecimal amount = row.getCostAmount() == null ? BigDecimal.ZERO : row.getCostAmount();
            view.setReceiptCount(view.getReceiptCount() + 1);
            view.setReceiptAmount(view.getReceiptAmount().add(amount));
            if (row.getMaterialCostAmount() == null
                    && row.getLaborCostAmount() == null
                    && row.getOverheadCostAmount() == null) {
                view.setUnsplitCount(view.getUnsplitCount() + 1);
                view.setUnsplitAmount(view.getUnsplitAmount().add(amount));
            }
        }
        return out;
    }
}
