package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.common.spi.VoucherLookupPort;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * {@link VoucherLookupPort} 的财务侧实现（M106 对账用）。
 *
 * <p>只认 {@code POSTED}：作废凭证在账上已不存在，当成「已记账」会让对账漏掉真实缺口。
 * 同一 bizId 出现多张（红冲后重记）时取凭证号最小的那张——对账只问「记过没有」，不问记了几次。
 */
@Service
@RequiredArgsConstructor
public class VoucherLookupServiceImpl implements VoucherLookupPort {

    private final FinVoucherMapper voucherMapper;

    @Override
    public Map<Long, String> findVoucherNos(Collection<Long> bizIds) {
        if (bizIds == null || bizIds.isEmpty()) {
            return Map.of();
        }
        Set<Long> ids = new LinkedHashSet<>();
        bizIds.stream().filter(Objects::nonNull).forEach(ids::add);
        if (ids.isEmpty()) {
            return Map.of();
        }
        // 分批：调用方一次可能送几百个 id，PostgreSQL 单条 IN 列表过长会走不了索引
        Map<Long, String> result = new HashMap<>();
        List<Long> all = List.copyOf(ids);
        for (int i = 0; i < all.size(); i += 500) {
            List<Long> chunk = all.subList(i, Math.min(all.size(), i + 500));
            List<FinVoucher> rows = voucherMapper.selectList(Wrappers.<FinVoucher>lambdaQuery()
                    .select(FinVoucher::getBizId, FinVoucher::getDocNo)
                    .in(FinVoucher::getBizId, chunk)
                    .eq(FinVoucher::getStatus, "POSTED")
                    .orderByAsc(FinVoucher::getDocNo));
            for (FinVoucher row : rows) {
                // orderByAsc(docNo) + putIfAbsent：同 bizId 多张时留下号最小的
                if (row.getBizId() != null && row.getDocNo() != null) {
                    result.putIfAbsent(row.getBizId(), row.getDocNo());
                }
            }
        }
        return result;
    }
}
