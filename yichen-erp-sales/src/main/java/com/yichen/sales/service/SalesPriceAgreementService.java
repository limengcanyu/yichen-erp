package com.yichen.sales.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.sales.dto.PriceQuoteView;
import com.yichen.sales.dto.SalesPriceAgreementRequest;
import com.yichen.sales.entity.SalesPriceAgreement;
import com.yichen.sales.mapper.SalesPriceAgreementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 客户价格协议（M135）。
 *
 * <p>核心不是 CRUD，而是两条判据：
 * <ul>
 *   <li><b>同档位不得重复</b>：同客户同物料下，「相同 {@code minQty} 且生效区间相交」一律拒绝（设计 D4）。
 *       唯一索引只挡「键完全相同」，挡不住「同档位、时间部分重叠」——后者会让取价有两个候选，
 *       按 SQL 排序取一条就静默忽略了另一条。</li>
 *   <li><b>停用行仍占键</b>：校验必须把 DISABLED 行一起比（设计 D5），
 *       否则用户建一条撞车的新行会收到数据库唯一索引原文。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class SalesPriceAgreementService {

    /** keyword 反查客户/物料时的上限：价格协议是主数据，模糊搜不需要全表 */
    private static final int LOOKUP_LIMIT = 200;

    private final SalesPriceAgreementMapper agreementMapper;
    private final BaseCustomerMapper customerMapper;
    private final BaseMaterialMapper materialMapper;
    private final PriceResolver priceResolver;
    /** M139 准入闸（停用 / 暂停发货） */
    private final com.yichen.base.service.CustomerService customerService;

    public IPage<SalesPriceAgreement> page(long pageNum, long pageSize, String keyword,
                                           Long customerId, Long materialId, String status) {
        LambdaQueryWrapper<SalesPriceAgreement> wrapper = new LambdaQueryWrapper<>();
        if (customerId != null) {
            wrapper.eq(SalesPriceAgreement::getCustomerId, customerId);
        }
        if (materialId != null) {
            wrapper.eq(SalesPriceAgreement::getMaterialId, materialId);
        }
        if (StringUtils.hasText(status)) {
            wrapper.eq(SalesPriceAgreement::getStatus, status);
        }
        if (StringUtils.hasText(keyword)) {
            List<Long> customerIds = matchingCustomers(keyword);
            List<Long> materialIds = matchingMaterials(keyword);
            wrapper.and(w -> {
                w.like(SalesPriceAgreement::getRemark, keyword);
                if (!customerIds.isEmpty()) {
                    w.or().in(SalesPriceAgreement::getCustomerId, customerIds);
                }
                if (!materialIds.isEmpty()) {
                    w.or().in(SalesPriceAgreement::getMaterialId, materialIds);
                }
            });
        }
        wrapper.orderByDesc(SalesPriceAgreement::getUpdatedTime);
        IPage<SalesPriceAgreement> page = agreementMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillNames(page.getRecords());
        return page;
    }

    public SalesPriceAgreement detail(Long id) {
        SalesPriceAgreement agreement = require(id);
        fillNames(List.of(agreement));
        return agreement;
    }

    /** 取价（开单/报价调用，只读，不校验写权限） */
    public PriceQuoteView quote(Long customerId, Long materialId, BigDecimal quantity, LocalDate date) {
        return priceResolver.resolve(customerId, materialId, quantity, date);
    }

    @Transactional
    public SalesPriceAgreement create(SalesPriceAgreementRequest req) {
        validate(req);
        SalesPriceAgreement entity = new SalesPriceAgreement();
        apply(entity, req);
        entity.setStatus(SalesPriceAgreement.ENABLED);
        assertNoOverlap(entity.getCustomerId(), entity.getMaterialId(), entity.getMinQty(),
                entity.getValidFrom(), entity.getValidTo(), null);
        agreementMapper.insert(entity);
        fillNames(List.of(entity));
        return entity;
    }

    @Transactional
    public SalesPriceAgreement update(Long id, SalesPriceAgreementRequest req) {
        SalesPriceAgreement entity = require(id);
        validate(req);
        apply(entity, req);
        assertNoOverlap(entity.getCustomerId(), entity.getMaterialId(), entity.getMinQty(),
                entity.getValidFrom(), entity.getValidTo(), id);
        // updateById 会跳过 null（AGENTS 坑 16/61）：validFrom/validTo/remark 必须显式置空
        agreementMapper.updateById(entity);
        agreementMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<SalesPriceAgreement>()
                .eq(SalesPriceAgreement::getId, id)
                .set(SalesPriceAgreement::getValidFrom, entity.getValidFrom())
                .set(SalesPriceAgreement::getValidTo, entity.getValidTo())
                .set(SalesPriceAgreement::getRemark, entity.getRemark())
                .set(SalesPriceAgreement::getUpdatedTime, java.time.LocalDateTime.now()));
        fillNames(List.of(entity));
        return entity;
    }

    /** 启停：停用只是不再参与取价，行仍占唯一索引键（设计 D5） */
    @Transactional
    public SalesPriceAgreement setStatus(Long id, String status) {
        if (!SalesPriceAgreement.ENABLED.equals(status) && !SalesPriceAgreement.DISABLED.equals(status)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "状态只能是 ENABLED 或 DISABLED");
        }
        SalesPriceAgreement entity = require(id);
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

    private SalesPriceAgreement require(Long id) {
        SalesPriceAgreement entity = id == null ? null : agreementMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "客户价格协议不存在: " + id);
        }
        return entity;
    }

    private void validate(SalesPriceAgreementRequest req) {
        if (req.getCustomerId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "客户不能为空");
        }
        if (req.getMaterialId() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不能为空");
        }
        // M139 准入闸：停用 30009 / 暂停发货 30010（报价条款不该给停用/暂停客户维护）
        customerService.requireShippable(req.getCustomerId());
        BaseMaterial material = materialMapper.selectById(req.getMaterialId());
        if (material == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料不存在: " + req.getMaterialId());
        }
        if (req.getMinQty() != null && req.getMinQty().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "数量下界必须大于 0");
        }
        if (req.getPrice() == null || req.getPrice().compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "协议单价不能为空且不能为负数");
        }
        if (req.getValidFrom() != null && req.getValidTo() != null
                && req.getValidTo().isBefore(req.getValidFrom())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "生效截止日不能早于生效起始日");
        }
    }

    private void apply(SalesPriceAgreement entity, SalesPriceAgreementRequest req) {
        entity.setCustomerId(req.getCustomerId());
        entity.setMaterialId(req.getMaterialId());
        entity.setMinQty(req.getMinQty() == null ? BigDecimal.ONE : req.getMinQty());
        entity.setPrice(req.getPrice());
        entity.setValidFrom(req.getValidFrom());
        entity.setValidTo(req.getValidTo());
        entity.setRemark(req.getRemark());
    }

    /**
     * 冲突校验（设计 D4）：同档位 + 生效区间相交 → 拒绝。
     *
     * <p>区间端点：{@code null} 当无穷；首尾相接（{@code a.to = 2026-12-31}、{@code b.from = 2027-01-01}）不算相交，
     * 这正是「2027 年涨价」的标准写法。</p>
     */
    private void assertNoOverlap(Long customerId, Long materialId, BigDecimal minQty,
                                 LocalDate from, LocalDate to, Long excludeId) {
        for (SalesPriceAgreement other : agreementMapper.selectByCustomerMaterial(customerId, materialId, excludeId)) {
            if (other.getMinQty() == null || other.getMinQty().compareTo(minQty) != 0) {
                continue;
            }
            LocalDate otherFrom = other.getValidFrom();
            LocalDate otherTo = other.getValidTo();
            boolean apart = (to != null && otherFrom != null && to.isBefore(otherFrom))
                    || (otherTo != null && from != null && otherTo.isBefore(from));
            if (apart) {
                continue;
            }
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该客户该物料的数量档位 " + plain(minQty) + " 已有一条生效区间重叠的协议"
                            + "（" + rangeText(otherFrom, otherTo) + "，状态 " + other.getStatus()
                            + "）：请改这条的档位或有效期，或停用后替换它");
        }
    }

    private static String plain(BigDecimal value) {
        return value == null ? "" : value.stripTrailingZeros().toPlainString();
    }

    private static String rangeText(LocalDate from, LocalDate to) {
        return (from == null ? "不限" : from.toString()) + " ~ " + (to == null ? "不限" : to.toString());
    }

    // ------------------------------------------------------------ 展示字段回填

    private List<Long> matchingCustomers(String keyword) {
        return customerMapper.selectList(new LambdaQueryWrapper<BaseCustomer>()
                        .and(w -> w.like(BaseCustomer::getName, keyword).or().like(BaseCustomer::getCode, keyword))
                        .last("LIMIT " + LOOKUP_LIMIT))
                .stream().map(BaseCustomer::getId).collect(Collectors.toList());
    }

    private List<Long> matchingMaterials(String keyword) {
        return materialMapper.selectList(new LambdaQueryWrapper<BaseMaterial>()
                        .and(w -> w.like(BaseMaterial::getCode, keyword).or().like(BaseMaterial::getName, keyword))
                        .last("LIMIT " + LOOKUP_LIMIT))
                .stream().map(BaseMaterial::getId).collect(Collectors.toList());
    }

    /**
     * 回填客户名称与物料编码/名称（坑 58：列表、详情、取价三个出口都要过这里，
     * 漏一个就会出现「列表显示名字、详情显示 id」）。
     */
    private void fillNames(List<SalesPriceAgreement> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Long> customerIds = rows.stream().map(SalesPriceAgreement::getCustomerId)
                .filter(java.util.Objects::nonNull).distinct().collect(Collectors.toList());
        List<Long> materialIds = rows.stream().map(SalesPriceAgreement::getMaterialId)
                .filter(java.util.Objects::nonNull).distinct().collect(Collectors.toList());

        Map<Long, BaseCustomer> customers = new HashMap<>();
        if (!customerIds.isEmpty()) {
            customerMapper.selectBatchIds(customerIds).forEach(c -> customers.put(c.getId(), c));
        }
        Map<Long, BaseMaterial> materials = new HashMap<>();
        if (!materialIds.isEmpty()) {
            materialMapper.selectBatchIds(materialIds).forEach(m -> materials.put(m.getId(), m));
        }

        for (SalesPriceAgreement row : rows) {
            BaseCustomer customer = customers.get(row.getCustomerId());
            row.setCustomerName(customer == null ? null : customer.getName());
            BaseMaterial material = materials.get(row.getMaterialId());
            row.setMaterialCode(material == null ? null : material.getCode());
            row.setMaterialName(material == null ? null : material.getName());
        }
    }

    /** 供其它模块复用：把展示字段填全的副本（订单/报价详情回显价格来源时用） */
    public List<SalesPriceAgreement> decorate(List<SalesPriceAgreement> rows) {
        List<SalesPriceAgreement> copy = rows == null ? new ArrayList<>() : new ArrayList<>(rows);
        fillNames(copy);
        return copy;
    }
}
