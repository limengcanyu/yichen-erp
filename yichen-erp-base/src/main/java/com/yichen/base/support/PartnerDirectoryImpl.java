package com.yichen.base.support;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseCustomer;
import com.yichen.base.entity.BaseSupplier;
import com.yichen.base.mapper.BaseCustomerMapper;
import com.yichen.base.mapper.BaseSupplierMapper;
import com.yichen.common.spi.PartnerDirectory;
import com.yichen.common.spi.PartnerProfile;
import com.yichen.common.spi.PartnerRef;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link PartnerDirectory} 的实现：客户 / 供应商的编码名称只读查询。
 *
 * <p>注意：{@code BaseCustomer} / {@code BaseSupplier} 都继承 BaseEntity，多租户拦截器会自动拼 tenant_id，
 * 所以这里两个 mapper 的查询天然是「本租户」的，不需要额外条件。
 */
@Component
@RequiredArgsConstructor
public class PartnerDirectoryImpl implements PartnerDirectory {

    private final BaseCustomerMapper customerMapper;
    private final BaseSupplierMapper supplierMapper;

    @Override
    public Map<Long, PartnerRef> load(String type, Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) return Collections.emptyMap();
        Map<Long, PartnerRef> map = new LinkedHashMap<>();
        if (TYPE_CUSTOMER.equals(type)) {
            for (BaseCustomer c : customerMapper.selectBatchIds(ids)) {
                map.put(c.getId(), new PartnerRef(c.getId(), c.getCode(), c.getName(), c.getCreditDays()));
            }
        } else if (TYPE_SUPPLIER.equals(type)) {
            for (BaseSupplier s : supplierMapper.selectBatchIds(ids)) {
                map.put(s.getId(), new PartnerRef(s.getId(), s.getCode(), s.getName(), s.getCreditDays()));
            }
        }
        return map;
    }

    /**
     * 抬头信息（M83）：客户/供应商主数据里联系人电话地址都齐备，一次 selectById 就够。
     * <p>查不到（已软删 / 跨租户）返回 null，让对账单降级显示，不抛异常。
     */
    @Override
    public PartnerProfile profile(String type, Long id) {
        if (id == null) return null;
        if (TYPE_CUSTOMER.equals(type)) {
            BaseCustomer c = customerMapper.selectById(id);
            if (c == null) return null;
            return new PartnerProfile(c.getId(), c.getCode(), c.getName(), c.getContact(), c.getPhone(),
                    c.getEmail(), c.getAddress(), c.getCreditDays());
        }
        if (TYPE_SUPPLIER.equals(type)) {
            BaseSupplier s = supplierMapper.selectById(id);
            if (s == null) return null;
            return new PartnerProfile(s.getId(), s.getCode(), s.getName(), s.getContact(), s.getPhone(),
                    s.getEmail(), s.getAddress(), s.getCreditDays());
        }
        return null;
    }

    @Override
    public List<Long> search(String type, String keyword, int limit) {
        if (keyword == null || keyword.isBlank()) return List.of();
        String kw = keyword.trim();
        int size = limit > 0 ? limit : 200;
        if (TYPE_CUSTOMER.equals(type)) {
            return customerMapper.selectList(new LambdaQueryWrapper<BaseCustomer>()
                            .and(w -> w.like(BaseCustomer::getCode, kw).or().like(BaseCustomer::getName, kw))
                            .last("LIMIT " + size))
                    .stream().map(BaseCustomer::getId).toList();
        }
        if (TYPE_SUPPLIER.equals(type)) {
            return supplierMapper.selectList(new LambdaQueryWrapper<BaseSupplier>()
                            .and(w -> w.like(BaseSupplier::getCode, kw).or().like(BaseSupplier::getName, kw))
                            .last("LIMIT " + size))
                    .stream().map(BaseSupplier::getId).toList();
        }
        return List.of();
    }
}
