package com.yichen.common.spi;

import java.util.Collection;
import java.util.Map;

/**
 * 按「业务 id」反查凭证号的出口（M106 对账）。
 *
 * <p>方向与 {@link ProductionVoucherPort} 一致：openapi 要对账就得知道每条库存流水有没有凭证，
 * 而 openapi 不依赖 finance（业务模块之间不互相依赖）。接口放 common，finance 实现，
 * openapi 用 {@code ObjectProvider} 可选注入；拿不到实现时返回空 Map，调用方把凭证号留空。</p>
 *
 * <p>为什么只按 bizId 查、不带 bizType：调用方一次要查的是「这批 MES 推送记录」，
 * 它们的 bizType 可能是 {@code PROD_ISSUE} / {@code PROD_RECEIPT} / {@code PROD_RETURN} 三种混合，
 * 而一个 bizId（幂等记录 id）只会产生一张凭证，按 id 查比按「类型 + id」成对查简单且不会漏。</p>
 *
 * <p>只查 {@code status='POSTED'} 的凭证：作废凭证（VOID）在账上已经不存在，把它当成「已记账」
 * 会让对账漏掉真实缺口。</p>
 */
public interface VoucherLookupPort {

    /**
     * @param bizIds 业务 id 集合（生产出入库场景是 MES 幂等记录 id）
     * @return bizId → 凭证号；同一 bizId 有多张时取凭证号最小的一张（红冲后重记会留下两张，
     *         对账只关心「有没有记过」，任取一张即可）。没有任何凭证的 id 不出现在返回值里。
     */
    Map<Long, String> findVoucherNos(Collection<Long> bizIds);
}
