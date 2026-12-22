package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.finance.dto.ReceivableCreditSnapshot;
import com.yichen.finance.entity.FinReceivable;
import com.yichen.finance.mapper.FinReceivableMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户信用里的「应收侧」只读聚合（M47）。
 *
 * <p><b>为什么放在 finance</b>：未结应收、逾期天数都是财务口径，finance 拥有它；
 * 而「敞口多少、能不能再发货」需要未交订单，只有 sales 知道。所以这里只回答
 * 「这个客户欠多少、逾期多久」，不做任何额度判定（finance 不反向依赖 sales）。</p>
 */
@Service
@RequiredArgsConstructor
public class CustomerCreditQueryService {

    /** IN 分片：与项目其它批量查询一致（500 一条 SQL） */
    private static final int IN_CHUNK = 500;

    private final FinReceivableMapper receivableMapper;

    /**
     * 批量取应收快照。**没有未结应收的客户也会出现在结果里（全 0）**——
     * 调用方直接 {@code map.get(customerId)} 即可，不必判空（与 M40「只回有数据的行」相反，
     * 因为这里是按客户拼视图，缺行会让「额度 10 万、占用 0」这种正常客户凭空消失）。
     */
    public Map<Long, ReceivableCreditSnapshot> creditsOf(Collection<Long> customerIds) {
        Map<Long, ReceivableCreditSnapshot> result = new HashMap<>();
        if (customerIds == null || customerIds.isEmpty()) {
            return result;
        }
        List<Long> ids = customerIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        LocalDate today = LocalDate.now();
        for (int from = 0; from < ids.size(); from += IN_CHUNK) {
            List<Long> chunk = ids.subList(from, Math.min(from + IN_CHUNK, ids.size()));
            for (ReceivableCreditSnapshot s : receivableMapper.creditByCustomers(chunk, today)) {
                result.put(s.getCustomerId(), s);
            }
        }
        for (Long id : ids) {
            result.putIfAbsent(id, empty(id));
        }
        return result;
    }

    /** 单客户快照（预检 / 明细抽屉用） */
    public ReceivableCreditSnapshot creditOf(Long customerId) {
        if (customerId == null) {
            return empty(null);
        }
        return creditsOf(List.of(customerId)).get(customerId);
    }

    /**
     * 该客户的未结应收明细（新的在前）。逾期天数由调用方按 {@code due_date} 与今天算，
     * 避免把「今天」这个概念散落在两处。
     */
    public List<FinReceivable> openReceivables(Long customerId) {
        if (customerId == null) {
            return new ArrayList<>();
        }
        return receivableMapper.selectList(new LambdaQueryWrapper<FinReceivable>()
                .eq(FinReceivable::getCustomerId, customerId)
                .ne(FinReceivable::getStatus, "SETTLED")
                .orderByAsc(FinReceivable::getDueDate)
                .orderByDesc(FinReceivable::getId));
    }

    private static ReceivableCreditSnapshot empty(Long customerId) {
        ReceivableCreditSnapshot s = new ReceivableCreditSnapshot();
        s.setCustomerId(customerId);
        s.setUnsettledAmount(BigDecimal.ZERO);
        s.setOverdueAmount(BigDecimal.ZERO);
        s.setOverdueCount(0);
        s.setMaxOverdueDays(0);
        s.setOpenCount(0);
        return s;
    }
}
