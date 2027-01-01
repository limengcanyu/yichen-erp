package com.yichen.purchase.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.service.SupplierService;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.purchase.dto.PurchasePriceAgreementRequest;
import com.yichen.purchase.dto.PurchasePriceQuoteView;
import com.yichen.purchase.entity.PurchasePriceAgreement;
import com.yichen.purchase.entity.PurchaseReceive;
import com.yichen.purchase.entity.PurchaseReceiveItem;
import com.yichen.purchase.mapper.PurchasePriceAgreementMapper;
import com.yichen.purchase.mapper.PurchaseReceiveItemMapper;
import com.yichen.purchase.mapper.PurchaseReceiveMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 供应商价格协议（M136）。
 *
 * <p>核心不是 CRUD，而是三条判据：
 * <ul>
 *   <li><b>同供应商同物料不得有两条「生效区间相交」的价</b>（设计 D5）：唯一索引只挡「键完全相同」，
 *       挡不住「同物料、时间部分重叠」——后者会让取价有两个候选，按 SQL 排序取一条就静默忽略了另一条
 *       （AGENTS 坑 24）。</li>
 *   <li><b>停用行仍占键</b>：校验必须把 DISABLED 行一起比，否则用户建一条撞车的新行会收到数据库唯一索引原文
 *       （AGENTS 坑 240）。</li>
 *   <li><b>最近成交只提示、不参与取价</b>（设计 D7）：最近一笔常是急单价，直接当默认价会把异常价扩散成基线。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class PurchasePriceAgreementService {

    /** keyword 反查供应商/物料时的上限：价格协议是主数据，模糊搜不需要全表 */
    private static final int LOOKUP_LIMIT = 200;

    /** 最近成交只给 3 笔：再多也看不过来，页面是「提示」不是「行情表」 */
    private static final int RECENT_DEAL_LIMIT = 3;

    /** 加权均价窗口（天） */
    private static final int AVG_WINDOW_DAYS = 90;

    /** 取最近成交时先捞的明細条数：一单多行很常见，先按日期粗略过滤再排序 */
    private static final int RECENT_SCAN_LIMIT = 300;

    private final PurchasePriceAgreementMapper agreementMapper;
    private final BaseSupplierMapper supplierMapper;
    /** 供应商准入（M138） */
    private final SupplierService supplierService;
    private final BaseMaterialMapper materialMapper;
    private final PurchaseReceiveItemMapper receiveItemMapper;
    private final PurchaseReceiveMapper receiveMapper;
    private final PurchasePriceResolver priceResolver;

    public IPage<PurchasePriceAgreement> page(long pageNum, long pageSize, String keyword,
                                              Long supplierId, Long materialId, String status) {
        LambdaQueryWrapper<PurchasePriceAgreement> wrapper = new LambdaQueryWrapper<>();
        if (supplierId != null) {
            wrapper.eq(PurchasePriceAgreement::getSupplierId, supplierId);
        }
        if (materialId != null) {
            wrapper.eq(PurchasePriceAgreement::getMaterialId, materialId);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(PurchasePriceAgreement::getStatus, status);
        }
        if (StringUtils.hasText(keyword)) {
            List<Long> supplierIds = matchingSuppliers(keyword);
            List<Long> materialIds = matchingMaterials(keyword);
            wrapper.and(w -> {
                w.like(PurchasePriceAgreement::getRemark, keyword);
                if (!supplierIds.isEmpty()) {
                    w.or().in(PurchasePriceAgreement::getSupplierId, supplierIds);
                }
                if (!materialIds.isEmpty()) {
                    w.or().in(PurchasePriceAgreement::getMaterialId, materialIds);
                }
            });
        }
        wrapper.orderByDesc(PurchasePriceAgreement::getUpdatedTime);
        IPage<PurchasePriceAgreement> page = agreementMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillNames(page.getRecords());
        return page;
    }

    public PurchasePriceAgreement detail(Long id) {
        PurchasePriceAgreement agreement = require(id);
        fillNames(List.of(agreement));
        return agreement;
    }

    /**
     * 取价（开单调用，只读，不校验写权限）。
     *
     * <p>价格部分交给 {@link PurchasePriceResolver}，本方法只补「最近成交」提示（设计 D7）。</p>
     */
    public PurchasePriceQuoteView quote(Long supplierId, Long materialId, LocalDate date) {
        PurchasePriceQuoteView view = priceResolver.resolve(supplierId, materialId, date);
        if (materialId != null) {
            fillRecentDeals(view, materialId);
        }
        return view;
    }

    @Transactional
    public PurchasePriceAgreement create(PurchasePriceAgreementRequest req) {
        validate(req);
        PurchasePriceAgreement entity = new PurchasePriceAgreement();
        apply(entity, req);
        entity.setStatus(PurchasePriceAgreement.ENABLED);
        assertNoOverlap(entity.getSupplierId(), entity.getMaterialId(),
                entity.getValidFrom(), entity.getValidTo(), null);
        agreementMapper.insert(entity);
        fillNames(List.of(entity));
        return entity;
    }

    @Transactional
    public PurchasePriceAgreement update(Long id, PurchasePriceAgreementRequest req) {
        PurchasePriceAgreement entity = require(id);
        validate(req);
        apply(entity, req);
        assertNoOverlap(entity.getSupplierId(), entity.getMaterialId(),
                entity.getValidFrom(), entity.getValidTo(), id);
        // updateById 会跳过 null（AGENTS 坑 16/61）：validFrom/validTo/remark 必须显式置空
        agreementMapper.updateById(entity);
        agreementMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<PurchasePriceAgreement>()
                .eq(PurchasePriceAgreement::getId, id)
                .set(PurchasePriceAgreement::getValidFrom, entity.getValidFrom())
                .set(PurchasePriceAgreement::getValidTo, entity.getValidTo())
                .set(PurchasePriceAgreement::getRemark, entity.getRemark())
                .set(PurchasePriceAgreement::getUpdatedTime, java.time.LocalDateTime.now()));
        fillNames(List.of(entity));
        return entity;
    }

    /** 启停：停用只是不再参与取价，行仍占唯一索引键（设计 D5） */
    @Transactional
    public PurchasePriceAgreement setStatus(Long id, String status) {
        if (!PurchasePriceAgreement.ENABLED.equals(status) && !PurchasePriceAgreement.DISABLED.equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "状态只能是 ENABLED 或 DISABLED");
        }
        PurchasePriceAgreement entity = require(id);
        entity.setStatus(status);
        agreementMapper.updateById(entity);
        fillNames(List.of(entity));
        return entity;
    }

    @Transactional
    public void delete(Long id) {
        require(id);
        agreementMapper.deleteById(id);
    }

    // ------------------------------------------------------------------ 内部

    private PurchasePriceAgreement require(Long id) {
        PurchasePriceAgreement entity = id == null ? null : agreementMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "供应商价格协议不存在: " + id);
        }
        return entity;
    }

    private void validate(PurchasePriceAgreementRequest req) {
        if (req.getSupplierId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "供应商不能为空");
        }
        if (req.getMaterialId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不能为空");
        }
        // M138 准入：给停用/暂停的供应商谈新价没有意义
        supplierService.requirePurchasable(req.getSupplierId());
        BaseMaterial material = materialMapper.selectById(req.getMaterialId());
        if (material == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在: " + req.getMaterialId());
        }
        if (req.getPrice() == null || req.getPrice().compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "协议单价不能为空且不能为负数");
        }
        if (req.getValidFrom() != null && req.getValidTo() != null
                && req.getValidTo().isBefore(req.getValidFrom())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "生效截止日不能早于生效起始日");
        }
    }

    private void apply(PurchasePriceAgreement entity, PurchasePriceAgreementRequest req) {
        entity.setSupplierId(req.getSupplierId());
        entity.setMaterialId(req.getMaterialId());
        entity.setPrice(req.getPrice());
        entity.setValidFrom(req.getValidFrom());
        entity.setValidTo(req.getValidTo());
        entity.setRemark(req.getRemark());
    }

    /**
     * 冲突校验（设计 D5）：同供应商同物料 + 生效区间相交 → 拒绝。
     *
     * <p>区间端点：{@code null} 当无穷；首尾相接（{@code a.to = 2026-12-31}、{@code b.from = 2027-01-01}）不算相交，
     * 这正是「2027 年改价」的标准写法；两端都不限的两条必然相交，必须报错——它们会让取价有两个候选。</p>
     */
    private void assertNoOverlap(Long supplierId, Long materialId,
                                 LocalDate from, LocalDate to, Long excludeId) {
        for (PurchasePriceAgreement other : agreementMapper.selectBySupplierMaterial(supplierId, materialId, excludeId)) {
            LocalDate otherFrom = other.getValidFrom();
            LocalDate otherTo = other.getValidTo();
            boolean apart = (to != null && otherFrom != null && to.isBefore(otherFrom))
                    || (otherTo != null && from != null && otherTo.isBefore(from));
            if (apart) {
                continue;
            }
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该供应商该物料已有一条生效区间重叠的协议（" + rangeText(otherFrom, otherTo)
                            + "，状态 " + other.getStatus()
                            + "）：请改这条的有效期，或停用后替换它");
        }
    }

    private static String rangeText(LocalDate from, LocalDate to) {
        return (from == null ? "不限" : from.toString()) + " ~ " + (to == null ? "不限" : to.toString());
    }

    // ------------------------------------------------------- 最近成交（设计 D7）

    /**
     * 补「最近成交价」提示：口径与既有「采购价格趋势」报表一致——取 {@code purchase_receive_item.price}、
     * 按 {@code purchase_receive.receive_date}，只认已过账（{@code APPROVED}）入库单。
     *
     * <p>不用订单价：订单价未必成交（改单、退货、议价都在实际入库前发生）。
     * 两表分两次查而不是 join —— 租户拦截器在 join 上补条件的行为不可靠（同 M135 口径）。</p>
     */
    private void fillRecentDeals(PurchasePriceQuoteView view, Long materialId) {
        List<PurchaseReceiveItem> items = receiveItemMapper.selectList(new LambdaQueryWrapper<PurchaseReceiveItem>()
                .eq(PurchaseReceiveItem::getMaterialId, materialId)
                .orderByDesc(PurchaseReceiveItem::getId)
                .last("LIMIT " + RECENT_SCAN_LIMIT));
        if (items.isEmpty()) {
            return;
        }
        List<Long> receiveIds = items.stream().map(PurchaseReceiveItem::getReceiveId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        if (receiveIds.isEmpty()) {
            return;
        }
        Map<Long, PurchaseReceive> heads = new HashMap<>();
        receiveMapper.selectBatchIds(receiveIds).forEach(h -> heads.put(h.getId(), h));

        LocalDate today = LocalDate.now();
        LocalDate windowFrom = today.minusDays(AVG_WINDOW_DAYS);

        List<PurchasePriceQuoteView.Deal> deals = new ArrayList<>();
        BigDecimal windowQty = BigDecimal.ZERO;
        BigDecimal windowAmount = BigDecimal.ZERO;
        for (PurchaseReceiveItem item : items) {
            PurchaseReceive head = heads.get(item.getReceiveId());
            // 只认已过账入库单：草稿/已提交的入库行还没真正入库，价不具参考性（设计 D7）
            if (head == null || head.getReceiveDate() == null || !"APPROVED".equals(head.getStatus())) {
                continue;
            }
            PurchasePriceQuoteView.Deal deal = new PurchasePriceQuoteView.Deal();
            deal.setDate(head.getReceiveDate());
            deal.setPrice(item.getPrice() == null ? BigDecimal.ZERO : item.getPrice());
            deal.setQuantity(item.getQuantity() == null ? BigDecimal.ZERO : item.getQuantity());
            deal.setSupplierId(head.getSupplierId());
            deals.add(deal);

            if (!head.getReceiveDate().isBefore(windowFrom)) {
                windowQty = windowQty.add(deal.getQuantity());
                windowAmount = windowAmount.add(deal.getPrice().multiply(deal.getQuantity()));
            }
        }
        if (deals.isEmpty()) {
            return;
        }
        deals.sort(Comparator.comparing(PurchasePriceQuoteView.Deal::getDate).reversed());
        view.setLastDeals(deals.size() > RECENT_DEAL_LIMIT ? new ArrayList<>(deals.subList(0, RECENT_DEAL_LIMIT)) : deals);
        fillDealSupplierNames(view.getLastDeals());

        if (windowQty.compareTo(BigDecimal.ZERO) > 0) {
            view.setAvg90d(windowAmount.divide(windowQty, 4, RoundingMode.HALF_UP));
            view.setAvgFrom(windowFrom);
            view.setAvgTo(today);
        }
    }

    private void fillDealSupplierNames(List<PurchasePriceQuoteView.Deal> deals) {
        if (deals == null || deals.isEmpty()) {
            return;
        }
        List<Long> ids = deals.stream().map(PurchasePriceQuoteView.Deal::getSupplierId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, String> names = new HashMap<>();
        supplierMapper.selectBatchIds(ids).forEach(s -> names.put(s.getId(), s.getName()));
        deals.forEach(d -> d.setSupplierName(names.get(d.getSupplierId())));
    }

    // ------------------------------------------------------------ 展示字段回填

    private List<Long> matchingSuppliers(String keyword) {
        return supplierMapper.selectList(new LambdaQueryWrapper<BaseSupplier>()
                        .and(w -> w.like(BaseSupplier::getName, keyword).or().like(BaseSupplier::getCode, keyword))
                        .last("LIMIT " + LOOKUP_LIMIT))
                .stream().map(BaseSupplier::getId).collect(Collectors.toList());
    }

    private List<Long> matchingMaterials(String keyword) {
        return materialMapper.selectList(new LambdaQueryWrapper<BaseMaterial>()
                        .and(w -> w.like(BaseMaterial::getCode, keyword).or().like(BaseMaterial::getName, keyword))
                        .last("LIMIT " + LOOKUP_LIMIT))
                .stream().map(BaseMaterial::getId).collect(Collectors.toList());
    }

    /**
     * 回填供应商名称与物料编码/名称（坑 58：列表、详情两个出口都要过这里，
     * 漏一个就会出现「列表显示名字、详情显示 id」）。
     */
    private void fillNames(List<PurchasePriceAgreement> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Long> supplierIds = rows.stream().map(PurchasePriceAgreement::getSupplierId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());
        List<Long> materialIds = rows.stream().map(PurchasePriceAgreement::getMaterialId)
                .filter(Objects::nonNull).distinct().collect(Collectors.toList());

        Map<Long, BaseSupplier> suppliers = new HashMap<>();
        if (!supplierIds.isEmpty()) {
            supplierMapper.selectBatchIds(supplierIds).forEach(s -> suppliers.put(s.getId(), s));
        }
        Map<Long, BaseMaterial> materials = new HashMap<>();
        if (!materialIds.isEmpty()) {
            materialMapper.selectBatchIds(materialIds).forEach(m -> materials.put(m.getId(), m));
        }

        for (PurchasePriceAgreement row : rows) {
            BaseSupplier supplier = suppliers.get(row.getSupplierId());
            row.setSupplierName(supplier == null ? null : supplier.getName());
            BaseMaterial material = materials.get(row.getMaterialId());
            row.setMaterialCode(material == null ? null : material.getCode());
            row.setMaterialName(material == null ? null : material.getName());
        }
    }
}
