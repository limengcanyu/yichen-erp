package com.yichen.finance.service;

import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.ProductionVoucherPort;
import com.yichen.finance.dto.VoucherPostRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 生产领料 / 完工入库自动记账（M41，见 {@code docs/production-cost-voucher-design.md}）。
 *
 * <p>两条方向互为镜像，金额永远取库存流水的 {@code cost_amount}，不在这里重算（设计文档 C4）：
 * <ul>
 *   <li>领料出库 → 借 5001 生产成本 / 贷 1405 库存商品；</li>
 *   <li>完工入库 → 借 1405 库存商品 / 贷 5001 生产成本（材料）+ 贷 5002 生产成本差异（工费）。</li>
 * </ul>
 * 金额为负（红冲/退货）时方向翻转，而不是写负数分录——{@code FinanceService.post}
 * 不接受负数金额，硬传会报「每条分录的借方或贷方必须有且仅有一个正数金额」。
 *
 * <p><b>M86 完工拆行</b>（{@code docs/receipt-cost-split-design.md} D1–D5）：
 * 完工入库带上材料分项时，贷方按「材料 / 工费」拆成 5001 与 5002 两段，金额之和恒等于借 1405 的总额，
 * 所以存货成本一分不动，只是让 5001 只承担材料、工费落到差异科目。
 * 没有材料分项（null/≤0）或工费段为 0 时不拆，退化成原来的两行——历史 65 笔走的就是这条路径。
 *
 * <p>幂等由 {@code biz_type + biz_id} 唯一约束保证：MES 重复推送、重试都不会多记一张。
 */
@Service
@RequiredArgsConstructor
public class ProductionVoucherPoster implements ProductionVoucherPort {

    private static final String STOCK = "1405";
    private static final String PRODUCTION = "5001";
    private static final String PRODUCTION_VARIANCE = "5002";
    /** M86 只有完工入库拆行；领料、退料的本金只有材料 */
    private static final String BIZ_RECEIPT = "PROD_RECEIPT";

    private final FinanceService financeService;

    @Override
    public void postProduction(ProductionVoucher voucher) {
        BigDecimal amount = voucher.amount() == null ? BigDecimal.ZERO : voucher.amount();
        // 金额为 0 没有分录可写：物料从没建过成本时会走到这里（设计文档 C5 / §5.4）。
        // 不留空凭证，也不报错——库存本身已经动了，记账这一步只是没有金额可记。
        if (amount.signum() == 0) {
            return;
        }
        // 方向：receipt 且金额为正 → 借存货；金额为负时整个方向翻转
        boolean debitStock = voucher.receipt() == (amount.signum() > 0);
        BigDecimal abs = amount.abs();

        String label = voucher.label() == null
                ? (voucher.receipt() ? "完工入库" : "领料出库") : voucher.label();
        String summary = label + "-" + (voucher.bizNo() == null ? "" : voucher.bizNo());

        BigDecimal material = materialPart(voucher, abs);
        BigDecimal fee = material == null ? BigDecimal.ZERO : abs.subtract(material);

        List<VoucherPostRequest.Line> lines = new ArrayList<>(3);
        if (debitStock) {
            lines.add(line(STOCK, summary, abs, false));
            lines.add(line(PRODUCTION, summary, material == null ? abs : material, true));
            // 工费段为 0 时不加这一行：0 金额分录会被 FinanceService.post 直接拒（坑 35）
            if (fee.signum() > 0) {
                lines.add(line(PRODUCTION_VARIANCE, summary, fee, true));
            }
        } else {
            lines.add(line(PRODUCTION, summary, material == null ? abs : material, false));
            if (fee.signum() > 0) {
                lines.add(line(PRODUCTION_VARIANCE, summary, fee, false));
            }
            lines.add(line(STOCK, summary, abs, true));
        }

        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(voucher.bizType());
        req.setBizId(voucher.bizId());
        req.setBizNo(voucher.bizNo());
        req.setVoucherDate(voucher.voucherDate());
        req.setRemark(label + "自动记账：" + (voucher.bizNo() == null ? "" : voucher.bizNo())
                + (voucher.workOrderNo() == null ? "" : "（工单 " + voucher.workOrderNo() + "）")
                + (fee.signum() > 0 ? "（材料 " + material.toPlainString()
                        + " / 工费 " + fee.toPlainString() + "）" : ""));
        req.setLines(lines);
        try {
            financeService.post(req);
        } catch (BusinessException e) {
            // 期间已关账：不自动改到当期，也不放弃记账（静默换期间比报错可怕，见 M33/M37 口径）
            if (e.getCode() == ErrorCode.PERIOD_CLOSED.getCode()) {
                throw new BusinessException(ErrorCode.PERIOD_CLOSED,
                        "生产出入库凭证日期所属期间已关账，本次"
                                + (voucher.receipt() ? "完工入库" : "领料出库")
                                + "不能记账；请先反关账或改由当期补录");
            }
            throw e;
        }
    }

    /**
     * 材料部分：{@code min(materialCost, |amount|)}，只在「完工入库 + 材料额 > 0」时返回非 null。
     *
     * <p>领料与退料恒为 null（D4）；材料分项缺失为 null（D2，不猜比例）；
     * 材料额超过总额时截到总额，避免 5001 被借成负数（真机 {@code WO202612240004} 那种偏斜数据）。
     */
    private BigDecimal materialPart(ProductionVoucher voucher, BigDecimal abs) {
        if (!BIZ_RECEIPT.equals(voucher.bizType())) {
            return null;
        }
        BigDecimal materialCost = voucher.materialCost();
        if (materialCost == null || materialCost.signum() <= 0) {
            return null;
        }
        BigDecimal material = materialCost.min(abs);
        return material.signum() > 0 ? material : null;
    }

    private VoucherPostRequest.Line line(String subjectCode, String summary, BigDecimal amount, boolean credit) {
        VoucherPostRequest.Line line = new VoucherPostRequest.Line();
        line.setSubjectCode(subjectCode);
        line.setSummary(summary);
        if (credit) {
            line.setCreditAmount(amount);
        } else {
            line.setDebitAmount(amount);
        }
        return line;
    }
}
