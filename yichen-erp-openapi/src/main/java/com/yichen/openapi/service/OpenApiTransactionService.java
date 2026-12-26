package com.yichen.openapi.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.VoucherLookupPort;
import com.yichen.inventory.entity.InvTransaction;
import com.yichen.inventory.mapper.InvTransactionMapper;
import com.yichen.openapi.dto.OpenApiTransactionView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按业务单号反查库存流水（M106 对账）。
 *
 * <p>只查 MES 生产流水，白名单有两个 biz_type（真机实测，2026-12）：完工入库与退料是
 * {@code MES_WORK_ORDER}，领料出库是 {@code MES_ISSUE}——{@code OpenApiWriteService} 里
 * 出库那行写的就是 {@code MES_ISSUE}，与入库不对称。只认一个会把领料单全报成「ERP 无流水」。
 * 采购入库、销售出库等内部单据的流水不在白名单，开放接口不该把它们暴露给 MES。
 *
 * <p>凭证号靠 {@link VoucherLookupPort} 懒取（{@code ObjectProvider}，坑 29）：finance 未装配时
 * 凭证号全为 null，接口本身不失败——对账侧此时会报 VOUCHER_MISSING 假差异，
 * 所以单体部署必须带 finance 模块（部署形态天然满足）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpenApiTransactionService {

    /** 单批上限：MES 一次最多送 100 个单号，超出报错而不是静默截断（截断会让对账漏单） */
    private static final int MAX_BIZ_NOS = 100;

    /** MES 生产流水：完工入库 / 退料入库 = MES_WORK_ORDER，领料出库 = MES_ISSUE */
    private static final List<String> MES_BIZ_TYPES = List.of("MES_WORK_ORDER", "MES_ISSUE");

    private final InvTransactionMapper transactionMapper;
    private final ObjectProvider<VoucherLookupPort> voucherLookupPort;

    public List<OpenApiTransactionView> byBizNos(List<String> rawBizNos) {
        if (rawBizNos == null || rawBizNos.isEmpty()) {
            return List.of();
        }
        Set<String> bizNos = new LinkedHashSet<>();
        rawBizNos.stream()
                .filter(StringUtils::hasText)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .forEach(bizNos::add);
        if (bizNos.isEmpty()) {
            return List.of();
        }
        if (bizNos.size() > MAX_BIZ_NOS) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "bizNos 单次最多 " + MAX_BIZ_NOS + " 个，当前 " + bizNos.size() + " 个");
        }

        List<InvTransaction> rows = transactionMapper.selectList(Wrappers.<InvTransaction>lambdaQuery()
                .in(InvTransaction::getBizType, MES_BIZ_TYPES)
                .in(InvTransaction::getBizNo, bizNos)
                .orderByAsc(InvTransaction::getBizNo)
                .orderByAsc(InvTransaction::getId));
        if (rows.isEmpty()) {
            return List.of();
        }

        // 凭证号：bizId 就是 MES 幂等记录 id，一次推送的流水与凭证必然同值
        Set<Long> bizIds = new LinkedHashSet<>();
        rows.stream().map(InvTransaction::getBizId).filter(java.util.Objects::nonNull).forEach(bizIds::add);
        Map<Long, String> voucherNos = Map.of();
        VoucherLookupPort port = voucherLookupPort.getIfAvailable();
        if (port != null && !bizIds.isEmpty()) {
            try {
                voucherNos = port.findVoucherNos(bizIds);
            } catch (Exception e) {
                // 凭证号查不到不影响流水本身：对账会报 VOUCHER_MISSING，人工再看总账即可
                log.warn("按 bizId 反查凭证号失败，本次返回空凭证号：{}", e.getMessage());
            }
        }

        List<OpenApiTransactionView> result = new ArrayList<>(rows.size());
        for (InvTransaction row : rows) {
            OpenApiTransactionView view = new OpenApiTransactionView();
            view.setBizNo(row.getBizNo());
            view.setTransType(row.getTransType());
            view.setMaterialId(row.getMaterialId() == null ? null : String.valueOf(row.getMaterialId()));
            view.setQuantity(row.getQuantity());
            view.setCostAmount(row.getCostAmount());
            view.setBizType(row.getBizType());
            view.setVoucherNo(row.getBizId() == null ? null : voucherNos.get(row.getBizId()));
            result.add(view);
        }
        return result;
    }
}
