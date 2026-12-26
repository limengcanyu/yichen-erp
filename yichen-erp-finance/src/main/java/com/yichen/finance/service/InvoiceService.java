package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.PurchaseOrderTrace;
import com.yichen.common.spi.PurchaseReceiveTrace;
import com.yichen.common.spi.ReceiveLine;
import com.yichen.common.spi.ReturnAmountTrace;
import com.yichen.finance.constant.VoucherBizType;
import com.yichen.finance.dto.InvoiceCreateRequest;
import com.yichen.finance.dto.InvoiceIssueRequest;
import com.yichen.finance.dto.InvoiceItemRequest;
import com.yichen.finance.dto.RedInvoiceCreateRequest;
import com.yichen.finance.dto.RedInvoiceItemRequest;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinInvoice;
import com.yichen.finance.entity.FinInvoiceItem;
import com.yichen.finance.entity.FinPayable;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinInvoiceItemMapper;
import com.yichen.finance.mapper.FinInvoiceMapper;
import com.yichen.finance.mapper.FinPayableMapper;
import com.yichen.finance.mapper.FinReceivableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 发票管理：销项关联应收、进项关联应付；支持部分开票、作废释放额度。
 * 仅做业务登记，不对接税局，也不重复生成已由出入库审核完成的记账凭证。
 */
@Service
@RequiredArgsConstructor
public class InvoiceService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** M104：价差科目（材料成本差异）与应付科目 */
    private static final String SUBJECT_PRICE_DIFF = "1404";
    private static final String SUBJECT_PAYABLE = "2202";
    /** M104：超开容差 = 应付额的 10%（对标 SAP tolerance key，但刻意不建配置表） */
    private static final BigDecimal PRICE_DIFF_TOLERANCE = new BigDecimal("0.10");
    /** M104：分币级忽略阈值——4 位小数金额，界面只显示 2 位，比「分」更小的差额不出凭证（坑 42） */
    private static final BigDecimal PRICE_DIFF_MIN = new BigDecimal("0.005");

    private final FinInvoiceMapper invoiceMapper;
    private final FinInvoiceItemMapper invoiceItemMapper;
    private final FinReceivableMapper receivableMapper;
    private final FinPayableMapper payableMapper;
    /** purchase 模块提供的「入库单 ↔ 采购订单」查询；单模块场景可能不存在 */
    private final ObjectProvider<PurchaseOrderTrace> traceProvider;
    /** purchase 模块提供的「入库行 + 已开票数量」读写；缺失时退化为只能按总额开票 */
    private final ObjectProvider<PurchaseReceiveTrace> receiveTraceProvider;
    /** purchase / sales 提供的「退货单金额」只读查询（M46 红冲上限）；缺失时跳过该校验 */
    private final ObjectProvider<ReturnAmountTrace> returnAmountProvider;
    /** M104：价差凭证走统一过账入口（幂等键 = bizType + 发票 id） */
    private final FinanceService financeService;

    @Transactional
    public FinInvoice create(InvoiceCreateRequest req) {
        String type = normalizeType(req.getInvoiceType());
        if (req.getTargetId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择关联应收单或应付单");
        }
        List<InvoiceItemRequest> itemReqs = req.getItems() == null ? List.of() : req.getItems().stream()
                .filter(it -> it != null && it.getReceiveItemId() != null)
                .toList();
        TargetInfo target = loadTarget(type, req.getTargetId());
        if (!itemReqs.isEmpty()) {
            return createWithItems(type, target, itemReqs, req);
        }
        BigDecimal amount = positiveAmount(req.getAmount());
        // M104：进项允许「开满即结清」，额度上限放宽到「剩余 + 应付额 10% 的价差容差」；销项仍是硬上限
        if ("INPUT".equals(type)) {
            ensureWithinTolerance(target, amount);
        } else {
            ensureWithinLimit(target, amount);
        }

        FinInvoice invoice = new FinInvoice();
        invoice.setInvoiceType(type);
        invoice.setDirection(FinInvoice.DIRECTION_NORMAL);
        invoice.setTargetId(target.id());
        invoice.setSourceNo(target.bizNo());
        invoice.setPartnerId(target.partnerId());
        invoice.setAmount(amount);
        invoice.setStatus("DRAFT");
        invoice.setRemark(req.getRemark());
        invoice.setDocNo(nextDocNo("OUTPUT".equals(type) ? "XF" : "JX"));
        invoiceMapper.insert(invoice);
        return invoice;
    }

    /**
     * 按入库行开票（M12-K-B）：每行对应一条入库单行，数量不得超过该行未开票数量。
     * 头金额由行汇总，仍受「应付剩余可开票额」约束。
     */
    private FinInvoice createWithItems(String type, TargetInfo target,
                                       List<InvoiceItemRequest> itemReqs, InvoiceCreateRequest req) {
        if (!"INPUT".equals(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "只有进项发票可以按入库行开票");
        }
        PurchaseReceiveTrace trace = receiveTraceProvider.getIfAvailable();
        if (trace == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "行级开票不可用：采购模块未启用");
        }
        if (!"PURCHASE_RECEIVE".equals(target.bizType()) || target.bizId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该应付单不是采购入库产生，不能按入库行开票");
        }
        Map<Long, ReceiveLine> lineMap = new HashMap<>();
        for (ReceiveLine line : trace.receiveLines(target.bizId())) {
            lineMap.put(line.receiveItemId(), line);
        }

        List<FinInvoiceItem> items = new ArrayList<>(itemReqs.size());
        BigDecimal total = BigDecimal.ZERO;
        int lineNo = 1;
        for (InvoiceItemRequest itemReq : itemReqs) {
            ReceiveLine line = lineMap.get(itemReq.getReceiveItemId());
            if (line == null) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "入库行不存在或不属于该应付单：" + itemReq.getReceiveItemId());
            }
            BigDecimal qty = itemReq.getQuantity();
            if (qty == null || qty.signum() <= 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "开票数量必须大于 0");
            }
            BigDecimal qty4 = qty.setScale(4, RoundingMode.HALF_UP);
            if (qty4.compareTo(line.openQty()) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "开票数量超过入库行剩余可开票数量（剩余 " + line.openQty().toPlainString() + "）");
            }
            BigDecimal price = itemReq.getPrice() != null
                    ? itemReq.getPrice().setScale(4, RoundingMode.HALF_UP)
                    : zeroIfNull(line.price()).setScale(4, RoundingMode.HALF_UP);
            if (price.signum() < 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR, "开票单价不能为负数");
            }
            BigDecimal amount = qty4.multiply(price).setScale(4, RoundingMode.HALF_UP);

            FinInvoiceItem item = new FinInvoiceItem();
            item.setLineNo(lineNo++);
            item.setReceiveItemId(line.receiveItemId());
            item.setOrderItemId(line.orderItemId());
            item.setMaterialId(line.materialId());
            item.setQuantity(qty4);
            item.setPrice(price);
            item.setAmount(amount);
            item.setStatus("NORMAL");
            items.add(item);
            total = total.add(amount);
        }

        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票金额必须大于 0");
        }
        if (req.getAmount() != null && req.getAmount().subtract(total).abs().compareTo(new BigDecimal("0.01")) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "发票总额与明细行合计不一致（明细合计 " + total.toPlainString() + "）");
        }
        ensureWithinTolerance(target, total);

        FinInvoice invoice = new FinInvoice();
        invoice.setInvoiceType(type);
        invoice.setDirection(FinInvoice.DIRECTION_NORMAL);
        invoice.setTargetId(target.id());
        invoice.setSourceNo(target.bizNo());
        invoice.setPartnerId(target.partnerId());
        invoice.setAmount(total);
        invoice.setStatus("DRAFT");
        invoice.setRemark(req.getRemark());
        invoice.setDocNo(nextDocNo("JX"));
        invoiceMapper.insert(invoice);
        for (FinInvoiceItem item : items) {
            item.setInvoiceId(invoice.getId());
            invoiceItemMapper.insert(item);
        }
        invoice.setItems(items);
        return invoice;
    }

    /**
     * 建红字发票（M46）：只冲金额，不生成凭证、不改原发票状态、不动退货单。
     *
     * <p>与正常票的三点差别：① 金额上限是「原发票金额 − 已红冲累计」，不是往来单剩余额度；
     * ② 明细行从原发票行继承物料/单价/入库行，只允许改数量与金额；③ 单号前缀 HZ。</p>
     */
    @Transactional
    public FinInvoice createRed(RedInvoiceCreateRequest req) {
        if (req == null || req.getOriginalInvoiceId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请选择要红冲的原发票");
        }
        FinInvoice original = requireInvoice(req.getOriginalInvoiceId());
        if (FinInvoice.DIRECTION_RED.equals(original.getDirection())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "红字发票不能再被红冲");
        }
        if (!"ISSUED".equals(original.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有已开票的原发票可以红冲（当前状态 " + original.getStatus() + "）");
        }
        String bizType = trimToNull(req.getSourceBizType());
        Long bizId = req.getSourceBizId();
        if ((bizType == null) != (bizId == null)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "退货单类型与退货单 id 必须同时提供");
        }
        if (bizType != null) {
            String expected = "INPUT".equals(original.getInvoiceType()) ? "PUR_RET" : "SAL_RET";
            if (!expected.equals(bizType)) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "退货单类型与发票类型不匹配（销项对应 SAL_RET、进项对应 PUR_RET）");
            }
            Long dup = invoiceMapper.selectCount(new LambdaQueryWrapper<FinInvoice>()
                    .eq(FinInvoice::getDirection, FinInvoice.DIRECTION_RED)
                    .eq(FinInvoice::getOriginalInvoiceId, original.getId())
                    .eq(FinInvoice::getSourceBizType, bizType)
                    .eq(FinInvoice::getSourceBizId, bizId));
            if (dup > 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "该退货单已就该原发票开过红字发票，不能重复红冲");
            }
        }

        BigDecimal limit = redLimitOf(original);
        if (limit.signum() <= 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "该发票已全额红冲，不能再次红冲");
        }
        List<FinInvoiceItem> originalItems = listItems(original.getId());
        // M63：原票是「按总额开」时没有明细行，红字也就没有明细——只回冲应付的已开票金额，
        // 没有入库行可回退（applyInvoicedQty 对空明细直接 return）。
        // 首版这里无条件要求「进项必须有明细行」，等于让跨月开错的总额票永远改不了
        // （作废被「跨月不能作废」拦、红冲被这道守卫拦），委外加工费只能按总额开，必然踩到。
        Map<Long, FinInvoiceItem> originItemMap = new HashMap<>();
        for (FinInvoiceItem item : originalItems) {
            originItemMap.put(item.getId(), item);
        }
        Map<Long, BigDecimal> usedQty = redItemUsedQty(original.getId());

        List<RedInvoiceItemRequest> itemReqs = req.getItems() == null ? List.of()
                : req.getItems().stream().filter(it -> it != null).toList();
        List<FinInvoiceItem> items = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        int lineNo = 1;
        if (itemReqs.isEmpty()) {
            // 整单红冲：按原发票行全额复制；原票是「总额开票」没有明细行时直接沿用原票金额
            for (FinInvoiceItem src : originalItems) {
                FinInvoiceItem item = redItemFrom(src, src.getQuantity(), src.getAmount(), lineNo++);
                items.add(item);
                total = total.add(item.getAmount());
            }
            if (items.isEmpty()) {
                // 原票是「按总额开」，没有行可以比对：D2 允许只按金额部分红冲
                // （req.amount 缺省＝整单冲，沿用原票金额）
                total = req.getAmount() != null
                        ? req.getAmount().setScale(4, RoundingMode.HALF_UP)
                        : zeroIfNull(original.getAmount());
            }
        } else {
            for (RedInvoiceItemRequest itemReq : itemReqs) {
                if (itemReq.getOriginalItemId() == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "红冲明细必须指定原发票行");
                }
                FinInvoiceItem src = originItemMap.get(itemReq.getOriginalItemId());
                if (src == null) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "原发票行不存在：" + itemReq.getOriginalItemId());
                }
                BigDecimal qty = itemReq.getQuantity() != null ? itemReq.getQuantity() : src.getQuantity();
                if (qty == null || qty.signum() <= 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR, "红冲数量必须大于 0");
                }
                BigDecimal qty4 = qty.setScale(4, RoundingMode.HALF_UP);
                BigDecimal canRed = zeroIfNull(src.getQuantity())
                        .subtract(usedQty.getOrDefault(src.getId(), BigDecimal.ZERO));
                if (qty4.compareTo(canRed) > 0) {
                    throw new BusinessException(ErrorCode.PARAM_ERROR,
                            "红冲数量超过该行可红冲数量（剩余 " + canRed.toPlainString() + "）");
                }
                BigDecimal amount = itemReq.getAmount() != null
                        ? itemReq.getAmount().setScale(4, RoundingMode.HALF_UP)
                        : qty4.multiply(zeroIfNull(src.getPrice())).setScale(4, RoundingMode.HALF_UP);
                FinInvoiceItem item = redItemFrom(src, qty4, amount, lineNo++);
                items.add(item);
                total = total.add(item.getAmount());
            }
        }
        if (total.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "红冲金额必须大于 0");
        }
        // 只有「有明细行」时才可能不一致；总额票的 total 本身就取自 req.amount（D2）
        if (req.getAmount() != null && !items.isEmpty() && req.getAmount().subtract(total).abs()
                .compareTo(new BigDecimal("0.01")) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "红冲总额与明细行合计不一致（明细合计 " + total.toPlainString() + "）");
        }
        if (total.compareTo(limit) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "红冲金额超过可红冲额度（剩余 " + limit.toPlainString() + "）");
        }
        if (bizId != null) {
            // 采购退货与销售退货各有一个实现，各自只认自己的 bizType，这里取第一个能给出金额的
            BigDecimal returnAmount = null;
            for (ReturnAmountTrace trace : returnAmountProvider.orderedStream().toList()) {
                returnAmount = trace.returnAmount(bizType, bizId);
                if (returnAmount != null) {
                    break;
                }
            }
            if (returnAmount != null && total.compareTo(returnAmount) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "红冲金额超过退货单金额（退货单 " + returnAmount.toPlainString() + "）");
            }
        }

        FinInvoice red = new FinInvoice();
        red.setInvoiceType(original.getInvoiceType());
        red.setDirection(FinInvoice.DIRECTION_RED);
        red.setOriginalInvoiceId(original.getId());
        red.setSourceBizType(bizType);
        red.setSourceBizId(bizId);
        red.setTargetId(original.getTargetId());
        red.setSourceNo(original.getSourceNo());
        red.setPartnerId(original.getPartnerId());
        red.setAmount(total);
        red.setStatus("DRAFT");
        red.setRemark(req.getRemark());
        red.setDocNo(nextDocNo("HZ"));
        invoiceMapper.insert(red);
        for (FinInvoiceItem item : items) {
            item.setInvoiceId(red.getId());
            invoiceItemMapper.insert(item);
        }
        red.setItems(items);
        red.setOriginalDocNo(original.getDocNo());
        return red;
    }

    /**
     * 开票：税局号码必填、类型内唯一。
     * 正常票累加往来单已开票额与入库行已开票数量；红字票反向冲减（M46）。
     */
    @Transactional
    public FinInvoice issue(Long id, InvoiceIssueRequest req) {
        FinInvoice invoice = requireInvoice(id);
        if (!"DRAFT".equals(invoice.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有草稿状态的发票可以开票");
        }
        if (!StringUtils.hasText(req.getInvoiceNo())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票号码不能为空");
        }
        String invoiceNo = req.getInvoiceNo().trim();
        Long duplicate = invoiceMapper.selectCount(new LambdaQueryWrapper<FinInvoice>()
                .eq(FinInvoice::getInvoiceType, invoice.getInvoiceType())
                .eq(FinInvoice::getInvoiceNo, invoiceNo));
        if (duplicate > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该发票号码已登记，不能重复开票");
        }

        boolean red = FinInvoice.DIRECTION_RED.equals(invoice.getDirection());
        TargetInfo target = loadTarget(invoice.getInvoiceType(), invoice.getTargetId());
        LocalDate voucherDate = req.getInvoiceDate() != null ? req.getInvoiceDate() : LocalDate.now();
        // M104：本票要记的价差（0 = 不记）；红冲时取自原票的反向
        BigDecimal priceDiff = BigDecimal.ZERO;
        if (red) {
            // 草稿期间可能已有别的红字开出去，开票时按最新上限再校验一次
            FinInvoice original = requireInvoice(invoice.getOriginalInvoiceId());
            BigDecimal limit = redLimitOf(original);
            if (invoice.getAmount().compareTo(limit) > 0) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "红冲金额超过可红冲额度（剩余 " + limit.toPlainString() + "）");
            }
            BigDecimal newInvoiced = target.invoicedAmount().subtract(invoice.getAmount());
            if (newInvoiced.signum() < 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "关联往来单已开票金额不足，不能红冲");
            }
            // 按原票自己的价差反向（不按当前余额重算，见设计 §5.2 推演）
            priceDiff = zeroIfNull(original.getPriceDiffAmount()).negate();
            updateTargetInvoiced(invoice.getInvoiceType(), target, newInvoiced,
                    priceDiff.signum() == 0 ? null : target.totalAmount().subtract(zeroIfNull(original.getPriceDiffAmount())));
            // 红字回退入库行的已开票数量
            applyInvoicedQty(invoice.getId(), true);
        } else {
            // M104：只有进项发票才结价差；销项发票金额与应收不一致属「开票差异」，口径不同，不做
            BigDecimal amount = invoice.getAmount();
            BigDecimal remaining = target.totalAmount().subtract(target.invoicedAmount());
            BigDecimal newInvoiced = target.invoicedAmount().add(amount);
            boolean settle = "INPUT".equals(invoice.getInvoiceType())
                    && (amount.compareTo(remaining) >= 0 || Boolean.TRUE.equals(req.getFinalSettle()));
            if (settle) {
                if (amount.compareTo(remaining) > 0) {
                    BigDecimal over = amount.subtract(remaining);
                    BigDecimal cap = target.totalAmount().multiply(PRICE_DIFF_TOLERANCE)
                            .setScale(4, RoundingMode.HALF_UP);
                    if (over.compareTo(cap) > 0) {
                        throw new BusinessException(ErrorCode.PARAM_ERROR,
                                "超出价差容差：本次超出 " + over.toPlainString()
                                        + "，上限 " + cap.toPlainString() + "（应付额的 10%）");
                    }
                }
                priceDiff = newInvoiced.subtract(target.totalAmount()).setScale(4, RoundingMode.HALF_UP);
                if (priceDiff.abs().compareTo(PRICE_DIFF_MIN) < 0) {
                    priceDiff = BigDecimal.ZERO;
                }
                updateTargetInvoiced(invoice.getInvoiceType(), target, newInvoiced,
                        priceDiff.signum() == 0 ? null : newInvoiced.setScale(4, RoundingMode.HALF_UP));
            } else {
                // 部分开票：仍不允许超开（超开却没有结清，差额无处安放）
                ensureWithinLimit(target, amount);
                updateTargetInvoiced(invoice.getInvoiceType(), target, newInvoiced, null);
            }
            // 行级累加：条件更新兜住并发，任何一行超开都回滚整张发票
            applyInvoicedQty(invoice.getId(), false);
        }

        invoice.setInvoiceNo(invoiceNo);
        invoice.setInvoiceTitle(req.getInvoiceTitle());
        invoice.setTaxNo(req.getTaxNo());
        invoice.setInvoiceDate(voucherDate);
        invoice.setIssuedTime(LocalDateTime.now());
        invoice.setStatus("ISSUED");
        if (priceDiff.signum() != 0) {
            invoice.setPriceDiffAmount(priceDiff);
        }
        invoiceMapper.updateById(invoice);
        if (priceDiff.signum() != 0) {
            postPriceDiffVoucher(invoice, priceDiff, voucherDate, VoucherBizType.INVOICE_PRICE_DIFF.getCode());
        }
        return invoice;
    }

    /**
     * 作废：当月才能作废，跨月必须红冲（M46）。作废红字票时把冲掉的额度加回来。
     *
     * <p>三条守卫：① 只有 ISSUED 可作废；② 开票日期必须在当月（税局口径：跨月只能红冲，
     * 否则原号码会被释放并可被复用，是税务硬错误）；③ 原票已开红字时不能作废，
     * 否则「原票没了、红字还挂着」，已开票金额会变成负数。</p>
     */
    @Transactional
    public FinInvoice voidInvoice(Long id) {
        FinInvoice invoice = requireInvoice(id);
        if (!"ISSUED".equals(invoice.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "只有已开票发票可以作废");
        }
        boolean red = FinInvoice.DIRECTION_RED.equals(invoice.getDirection());
        LocalDate invoiceDate = invoice.getInvoiceDate();
        if (invoiceDate == null
                || !YearMonth.from(invoiceDate).equals(YearMonth.from(LocalDate.now()))) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "跨月发票不能作废（开票日期 " + (invoiceDate == null ? "-" : invoiceDate)
                            + "），请改为开具红字发票");
        }
        if (!red) {
            Long redIssued = invoiceMapper.selectCount(new LambdaQueryWrapper<FinInvoice>()
                    .eq(FinInvoice::getDirection, FinInvoice.DIRECTION_RED)
                    .eq(FinInvoice::getOriginalInvoiceId, invoice.getId())
                    .eq(FinInvoice::getStatus, "ISSUED"));
            if (redIssued > 0) {
                throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                        "该发票已开具红字发票，不能作废（请先作废红字发票）");
            }
        }
        TargetInfo target = loadTarget(invoice.getInvoiceType(), invoice.getTargetId());
        BigDecimal newInvoiced = red
                ? target.invoicedAmount().add(invoice.getAmount())
                : target.invoicedAmount().subtract(invoice.getAmount());
        if (!red && newInvoiced.signum() < 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "关联往来单已开票金额异常，不能作废");
        }
        // M104：本票记过的价差反向一次，并把应付额回退（用本票自己的 price_diff_amount，不按当前余额重算）
        BigDecimal ownDiff = zeroIfNull(invoice.getPriceDiffAmount());
        updateTargetInvoiced(invoice.getInvoiceType(), target, newInvoiced,
                ownDiff.signum() == 0 ? null : target.totalAmount().subtract(ownDiff));
        // 正常票作废 = 回退；红字票作废 = 把冲掉的加回来
        applyInvoicedQty(invoice.getId(), !red);
        invoice.setStatus("VOID");
        invoice.setVoidTime(LocalDateTime.now());
        invoiceMapper.updateById(invoice);
        if (ownDiff.signum() != 0) {
            postPriceDiffVoucher(invoice, ownDiff.negate(), invoice.getInvoiceDate() != null
                    ? invoice.getInvoiceDate() : LocalDate.now(),
                    VoucherBizType.INVOICE_PRICE_DIFF_REVERSAL.getCode());
        }
        return invoice;
    }

    public IPage<FinInvoice> page(long pageNum, long pageSize, String invoiceType,
                                  String status, String keyword, Long targetId) {
        return page(pageNum, pageSize, invoiceType, status, keyword, targetId, null, null);
    }

    /**
     * 列表（M12-K-A 加「来源采购订单」两跳筛选）。
     * purchaseOrderNo 只对进项发票有意义：发票 → 应付 → 入库单 → 采购订单。
     */
    public IPage<FinInvoice> page(long pageNum, long pageSize, String invoiceType,
                                  String status, String keyword, Long targetId, String purchaseOrderNo) {
        return page(pageNum, pageSize, invoiceType, status, keyword, targetId, purchaseOrderNo, null);
    }

    /** 列表（M46 加 direction 筛选：NORMAL 正常票 / RED 红字票 / ALL 或空 全部） */
    public IPage<FinInvoice> page(long pageNum, long pageSize, String invoiceType,
                                  String status, String keyword, Long targetId,
                                  String purchaseOrderNo, String direction) {
        LambdaQueryWrapper<FinInvoice> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(invoiceType)) wrapper.eq(FinInvoice::getInvoiceType, normalizeType(invoiceType));
        if (StringUtils.hasText(status)) wrapper.eq(FinInvoice::getStatus, status);
        if (StringUtils.hasText(direction) && !"ALL".equalsIgnoreCase(direction)) {
            wrapper.eq(FinInvoice::getDirection, direction.trim().toUpperCase());
        }
        if (targetId != null) wrapper.eq(FinInvoice::getTargetId, targetId);
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinInvoice::getDocNo, keyword)
                    .or().like(FinInvoice::getInvoiceNo, keyword));
        }
        if (StringUtils.hasText(purchaseOrderNo)) {
            if (invoiceType != null && !"INPUT".equalsIgnoreCase(invoiceType)) {
                // 销项没有采购订单，按采购订单筛必然是空集
                return new Page<>(pageNum, pageSize);
            }
            PurchaseOrderTrace trace = traceProvider.getIfAvailable();
            if (trace == null) {
                return new Page<>(pageNum, pageSize);
            }
            Set<Long> receiveIds = trace.receiveIdsByOrderNo(purchaseOrderNo);
            if (receiveIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            List<Long> payableIds = payableIdsByReceiveIds(receiveIds);
            if (payableIds.isEmpty()) {
                return new Page<>(pageNum, pageSize);
            }
            wrapper.eq(FinInvoice::getInvoiceType, "INPUT").in(FinInvoice::getTargetId, payableIds);
        }
        wrapper.orderByDesc(FinInvoice::getCreatedTime);
        IPage<FinInvoice> page = invoiceMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillPurchaseOrderNo(page.getRecords());
        fillOriginalDocNo(page.getRecords());
        return page;
    }

    /** 列表展示字段：进项发票回填来源采购订单号（两次批量查询，不做 N+1） */
    private void fillPurchaseOrderNo(List<FinInvoice> invoices) {
        PurchaseOrderTrace trace = traceProvider.getIfAvailable();
        if (trace == null || invoices.isEmpty()) {
            return;
        }
        Set<Long> payableIds = invoices.stream()
                .filter(inv -> "INPUT".equals(inv.getInvoiceType()) && inv.getTargetId() != null)
                .map(FinInvoice::getTargetId)
                .collect(Collectors.toSet());
        if (payableIds.isEmpty()) {
            return;
        }
        Map<Long, Long> receiveIdByPayable = payableMapper.selectBatchIds(payableIds).stream()
                .filter(ap -> "PURCHASE_RECEIVE".equals(ap.getBizType()) && ap.getBizId() != null)
                .collect(Collectors.toMap(FinPayable::getId, FinPayable::getBizId));
        Map<Long, String> orderNoByReceive = trace.orderNoByReceiveIds(receiveIdByPayable.values());
        for (FinInvoice invoice : invoices) {
            Long receiveId = receiveIdByPayable.get(invoice.getTargetId());
            if (receiveId != null) {
                invoice.setPurchaseOrderNo(orderNoByReceive.get(receiveId));
            }
        }
    }

    /** 入库单 id 集合 → 对应应付单 id（PURCHASE_RECEIVE） */
    private List<Long> payableIdsByReceiveIds(Collection<Long> receiveIds) {
        return payableMapper.selectList(new LambdaQueryWrapper<FinPayable>()
                        .eq(FinPayable::getBizType, "PURCHASE_RECEIVE")
                        .in(FinPayable::getBizId, receiveIds))
                .stream().map(FinPayable::getId).toList();
    }

    public FinInvoice detail(Long id) {
        FinInvoice invoice = requireInvoice(id);
        invoice.setItems(listItems(id));
        fillOriginalDocNo(List.of(invoice));
        return invoice;
    }

    /** 红字票回填原发票号（一次 in 查，避免 N+1） */
    private void fillOriginalDocNo(List<FinInvoice> invoices) {
        Set<Long> originalIds = invoices.stream()
                .map(FinInvoice::getOriginalInvoiceId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (originalIds.isEmpty()) {
            return;
        }
        Map<Long, String> docNos = invoiceMapper.selectList(new LambdaQueryWrapper<FinInvoice>()
                        .select(FinInvoice::getId, FinInvoice::getDocNo)
                        .in(FinInvoice::getId, originalIds))
                .stream().collect(Collectors.toMap(FinInvoice::getId, FinInvoice::getDocNo, (a, b) -> a));
        for (FinInvoice invoice : invoices) {
            if (invoice.getOriginalInvoiceId() != null) {
                invoice.setOriginalDocNo(docNos.get(invoice.getOriginalInvoiceId()));
            }
        }
    }

    /** 发票明细行（按行号） */
    public List<FinInvoiceItem> listItems(Long invoiceId) {
        return invoiceItemMapper.selectList(new LambdaQueryWrapper<FinInvoiceItem>()
                .eq(FinInvoiceItem::getInvoiceId, invoiceId)
                .orderByAsc(FinInvoiceItem::getLineNo));
    }

    /**
     * 按入库行开票的候选行：该应付单对应入库单里还有未开票数量的行（M12-K-B）。
     */
    public List<ReceiveLine> openReceiveLines(Long payableId) {
        FinPayable payable = payableMapper.selectById(payableId);
        if (payable == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "关联应付单不存在");
        }
        if (!"PURCHASE_RECEIVE".equals(payable.getBizType()) || payable.getBizId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "该应付单不是采购入库产生，没有入库行可开票");
        }
        PurchaseReceiveTrace trace = receiveTraceProvider.getIfAvailable();
        if (trace == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "行级开票不可用：采购模块未启用");
        }
        return trace.receiveLines(payable.getBizId()).stream()
                .filter(line -> line.openQty().signum() > 0)
                .toList();
    }

    /** 发票行 → 入库行已开票数量累加（reverse=true 回退） */
    private void applyInvoicedQty(Long invoiceId, boolean reverse) {
        List<FinInvoiceItem> items = listItems(invoiceId);
        if (items.isEmpty()) {
            return;
        }
        Map<Long, BigDecimal> delta = new LinkedHashMap<>();
        for (FinInvoiceItem item : items) {
            if (item.getReceiveItemId() == null || item.getQuantity() == null) {
                continue;
            }
            BigDecimal qty = reverse ? item.getQuantity().negate() : item.getQuantity();
            delta.merge(item.getReceiveItemId(), qty, BigDecimal::add);
        }
        if (delta.isEmpty()) {
            return;
        }
        PurchaseReceiveTrace trace = receiveTraceProvider.getIfAvailable();
        if (trace == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    reverse ? "行级开票不可用，无法回退已开票数量" : "行级开票不可用：采购模块未启用");
        }
        int updated = trace.incrementInvoicedQty(delta);
        if (updated < delta.size()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    reverse ? "入库行已开票数量异常，无法回退，请联系管理员核对" 
                            : "入库行已开票数量超出本次入库数量，请刷新后重试");
        }
    }

    /** 原发票的剩余可红冲额度 = 原发票金额 − 已开票红字累计（DRAFT 与 VOID 不占额度） */
    private BigDecimal redLimitOf(FinInvoice original) {
        BigDecimal used = BigDecimal.ZERO;
        List<Object> amounts = invoiceMapper.selectObjs(new LambdaQueryWrapper<FinInvoice>()
                .select(FinInvoice::getAmount)
                .eq(FinInvoice::getDirection, FinInvoice.DIRECTION_RED)
                .eq(FinInvoice::getOriginalInvoiceId, original.getId())
                .eq(FinInvoice::getStatus, "ISSUED"));
        for (Object value : amounts) {
            if (value instanceof BigDecimal amount) {
                used = used.add(amount);
            }
        }
        return zeroIfNull(original.getAmount()).subtract(used);
    }

    /** 原发票各行已被「已开票红字」占用的数量：originalItemId → Σquantity */
    private Map<Long, BigDecimal> redItemUsedQty(Long originalInvoiceId) {
        List<Long> redIds = invoiceMapper.selectList(new LambdaQueryWrapper<FinInvoice>()
                        .select(FinInvoice::getId)
                        .eq(FinInvoice::getDirection, FinInvoice.DIRECTION_RED)
                        .eq(FinInvoice::getOriginalInvoiceId, originalInvoiceId)
                        .eq(FinInvoice::getStatus, "ISSUED"))
                .stream().map(FinInvoice::getId).toList();
        if (redIds.isEmpty()) {
            return Map.of();
        }
        List<FinInvoiceItem> items = invoiceItemMapper.selectList(new LambdaQueryWrapper<FinInvoiceItem>()
                .in(FinInvoiceItem::getInvoiceId, redIds)
                .isNotNull(FinInvoiceItem::getOriginalItemId));
        Map<Long, BigDecimal> used = new HashMap<>();
        for (FinInvoiceItem item : items) {
            used.merge(item.getOriginalItemId(), zeroIfNull(item.getQuantity()), BigDecimal::add);
        }
        return used;
    }

    /**
     * 红字行：物料/单价/入库行/订单行从原行继承，只换数量与金额。
     * 单价按「金额 ÷ 数量」重算，保证行内自洽（部分折让时行单价会跟着变）。
     */
    private FinInvoiceItem redItemFrom(FinInvoiceItem src, BigDecimal quantity,
                                       BigDecimal amount, int lineNo) {
        BigDecimal qty = quantity == null ? BigDecimal.ZERO : quantity.setScale(4, RoundingMode.HALF_UP);
        BigDecimal amt = amount == null ? BigDecimal.ZERO : amount.setScale(4, RoundingMode.HALF_UP);
        if (qty.signum() <= 0 || amt.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "红冲数量与金额必须大于 0");
        }
        FinInvoiceItem item = new FinInvoiceItem();
        item.setLineNo(lineNo);
        item.setOriginalItemId(src.getId());
        item.setReceiveItemId(src.getReceiveItemId());
        item.setOrderItemId(src.getOrderItemId());
        item.setMaterialId(src.getMaterialId());
        item.setQuantity(qty);
        item.setPrice(amt.divide(qty, 4, RoundingMode.HALF_UP));
        item.setAmount(amt);
        item.setStatus("NORMAL");
        return item;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private FinInvoice requireInvoice(Long id) {
        FinInvoice invoice = invoiceMapper.selectById(id);
        if (invoice == null) throw new BusinessException(ErrorCode.NOT_FOUND, "发票记录不存在");
        return invoice;
    }

    private TargetInfo loadTarget(String type, Long id) {
        if ("OUTPUT".equals(type)) {
            FinReceivable ar = receivableMapper.selectById(id);
            if (ar == null) throw new BusinessException(ErrorCode.NOT_FOUND, "关联应收单不存在");
            return new TargetInfo(ar.getId(), ar.getCustomerId(), zeroIfNull(ar.getAmount()),
                    zeroIfNull(ar.getInvoicedAmount()), ar.getVersion(), ar.getBizNo(),
                    ar.getBizType(), ar.getBizId());
        }
        FinPayable ap = payableMapper.selectById(id);
        if (ap == null) throw new BusinessException(ErrorCode.NOT_FOUND, "关联应付单不存在");
        return new TargetInfo(ap.getId(), ap.getSupplierId(), zeroIfNull(ap.getAmount()),
                zeroIfNull(ap.getInvoicedAmount()), ap.getVersion(), ap.getBizNo(),
                ap.getBizType(), ap.getBizId());
    }

    /**
     * M104 价差凭证：超支「借 1404 材料成本差异 / 贷 2202 应付账款」，节约反向。
     *
     * <p>金额为 0 一律不调用——{@code FinanceService.post} 会以「每条分录必须有且仅有一个正数金额」拒掉（坑 35）。
     * 幂等键是 {@code bizType + 发票 id}：同一张票重复开票/重放不会重复记账；作废用
     * {@link VoucherBizType#INVOICE_PRICE_DIFF_REVERSAL} 才能与开票那张区分开。</p>
     */
    private void postPriceDiffVoucher(FinInvoice invoice, BigDecimal diff, LocalDate date, String bizType) {
        if (diff == null || diff.signum() == 0) {
            return;
        }
        BigDecimal abs = diff.abs().setScale(4, RoundingMode.HALF_UP);
        VoucherPostRequest.Line diffLine = new VoucherPostRequest.Line();
        VoucherPostRequest.Line payableLine = new VoucherPostRequest.Line();
        if (diff.signum() > 0) {
            diffLine.setSubjectCode(SUBJECT_PRICE_DIFF);
            diffLine.setDebitAmount(abs);
            diffLine.setSummary("发票高于入库（超支）");
            payableLine.setSubjectCode(SUBJECT_PAYABLE);
            payableLine.setCreditAmount(abs);
            payableLine.setSummary("应付按发票额调整");
        } else {
            payableLine.setSubjectCode(SUBJECT_PAYABLE);
            payableLine.setDebitAmount(abs);
            payableLine.setSummary("应付按发票额调整");
            diffLine.setSubjectCode(SUBJECT_PRICE_DIFF);
            diffLine.setCreditAmount(abs);
            diffLine.setSummary("发票低于入库（节约）");
        }
        VoucherPostRequest req = new VoucherPostRequest();
        req.setBizType(bizType);
        req.setBizId(invoice.getId());
        req.setBizNo(invoice.getDocNo());
        req.setVoucherDate(date);
        req.setRemark("采购发票价差 " + invoice.getDocNo());
        req.setLines(new ArrayList<>(List.of(diffLine, payableLine)));
        financeService.post(req);
    }

    /**
     * M104：进项发票的额度上限 = 剩余可开票额 + 价差容差（应付额的 10%）。
     * 超了报出两个数字，让用户看清「还能开多少」和「容差放宽了多少」。
     */
    private void ensureWithinTolerance(TargetInfo target, BigDecimal amount) {
        BigDecimal remaining = target.totalAmount().subtract(target.invoicedAmount());
        BigDecimal tolerance = target.totalAmount().multiply(PRICE_DIFF_TOLERANCE)
                .setScale(4, RoundingMode.HALF_UP);
        BigDecimal cap = remaining.add(tolerance);
        if (amount.compareTo(cap) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "开票金额超出价差容差：最多 " + cap.toPlainString() + "（剩余 " + remaining.toPlainString()
                            + " + 容差 " + tolerance.toPlainString() + "）");
        }
    }

    private void ensureWithinLimit(TargetInfo target, BigDecimal amount) {
        BigDecimal remaining = target.totalAmount().subtract(target.invoicedAmount());
        if (amount.compareTo(remaining) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "开票金额超过可开票额度（剩余 " + remaining.toPlainString() + "）");
        }
    }

    /** 通过往来单 version 乐观锁防止并发开票突破额度 */
    private void updateTargetInvoiced(String type, TargetInfo target, BigDecimal newAmount) {
        updateTargetInvoiced(type, target, newAmount, null);
    }

    /**
     * 通过往来单 version 乐观锁防止并发开票突破额度。
     *
     * <p>M104：{@code newTotal} 非空时同一次 update 里把「应付/应收额」也改掉——价差结清要把
     * {@code amount} 对齐到发票额，分两次写会在 version 上撞车，表现为「价差记了、应付没调」（坑 52 的另一面）。</p>
     */
    private void updateTargetInvoiced(String type, TargetInfo target, BigDecimal newInvoiced,
                                      BigDecimal newTotal) {
        int updated;
        BigDecimal invoiced = newInvoiced.setScale(4, RoundingMode.HALF_UP);
        BigDecimal total = newTotal == null ? null : newTotal.setScale(4, RoundingMode.HALF_UP);
        if ("OUTPUT".equals(type)) {
            FinReceivable ar = new FinReceivable();
            ar.setId(target.id());
            ar.setVersion(target.version());
            ar.setInvoicedAmount(invoiced);
            ar.setAmount(total);
            updated = receivableMapper.updateById(ar);
        } else {
            FinPayable ap = new FinPayable();
            ap.setId(target.id());
            ap.setVersion(target.version());
            ap.setInvoicedAmount(invoiced);
            ap.setAmount(total);
            updated = payableMapper.updateById(ap);
        }
        if (updated == 0) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS, "往来单已被其他操作修改，请刷新后重试");
        }
    }

    private String normalizeType(String type) {
        if (!"OUTPUT".equalsIgnoreCase(type) && !"INPUT".equalsIgnoreCase(type)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票类型只能是 OUTPUT 或 INPUT");
        }
        return type.toUpperCase();
    }

    private BigDecimal positiveAmount(BigDecimal value) {
        if (value == null || value.signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "发票金额必须大于 0");
        }
        return value.setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private String nextDocNo(String prefix) {
        String p = prefix + LocalDate.now().format(DOC_DATE_FMT) + "-";
        FinInvoice max = invoiceMapper.selectOne(new LambdaQueryWrapper<FinInvoice>()
                .likeRight(FinInvoice::getDocNo, p)
                .orderByDesc(FinInvoice::getDocNo)
                .last("LIMIT 1"));
        int seq = 1;
        if (max != null && max.getDocNo() != null) {
            try {
                seq = Integer.parseInt(max.getDocNo().substring(p.length())) + 1;
            } catch (NumberFormatException ignored) {
            }
        }
        return p + String.format("%03d", seq);
    }

    private record TargetInfo(Long id, Long partnerId, BigDecimal totalAmount,
                              BigDecimal invoicedAmount, Integer version, String bizNo,
                              String bizType, Long bizId) {
    }
}
