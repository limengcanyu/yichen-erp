package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.SurchargeRateView;
import com.yichen.finance.entity.FinSurchargeRate;
import com.yichen.finance.mapper.FinSurchargeRateMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

/**
 * 附加税费率配置（M149，设计见 {@code docs/tax-payment-design.md} D8）。
 *
 * <p>只影响计提页的<b>默认值</b>，不改变「税率落单据快照」这条（M148 D2）：用户在计提页
 * 仍可改，改动只落单据、不回写配置。
 *
 * <p>取值链（M148 的 {@code compute()} 从这里取）：配置表 → 上一张计提单快照 → 系统默认 7%/3%/2%。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SurchargeRateService {

    /** 政策只有这三档，自定义一定会错 */
    public static final Set<BigDecimal> CITY_RATE_CHOICES =
            Set.of(new BigDecimal("0.01"), new BigDecimal("0.05"), new BigDecimal("0.07"));
    public static final BigDecimal DEFAULT_CITY_RATE = new BigDecimal("0.07");
    public static final BigDecimal DEFAULT_EDU_RATE = new BigDecimal("0.03");
    public static final BigDecimal DEFAULT_LOCAL_EDU_RATE = new BigDecimal("0.02");

    private static final int RATE_SCALE = 6;
    /** 教育费附加 / 地方教育附加的合理上限（0.10 = 10%，现实最高 3%） */
    private static final BigDecimal MAX_SURCHARGE_RATE = new BigDecimal("0.10");

    private final FinSurchargeRateMapper rateMapper;

    // ---------------------------------------------------------------- 读

    public SurchargeRateView view() {
        FinSurchargeRate row = findRow();
        SurchargeRateView v = new SurchargeRateView();
        v.setConfigured(row != null);
        v.setCityRate(row != null && row.getCityRate() != null ? row.getCityRate() : DEFAULT_CITY_RATE);
        v.setEduRate(row != null && row.getEduRate() != null ? row.getEduRate() : DEFAULT_EDU_RATE);
        v.setLocalEduRate(row != null && row.getLocalEduRate() != null
                ? row.getLocalEduRate() : DEFAULT_LOCAL_EDU_RATE);
        return v;
    }

    /** 配置的城建税率，没有配置返回 {@code null}（调用方自己决定退化到哪一档） */
    public BigDecimal cityRateOrNull() {
        FinSurchargeRate row = findRow();
        return row == null ? null : row.getCityRate();
    }

    public BigDecimal eduRateOrDefault() {
        FinSurchargeRate row = findRow();
        return row != null && row.getEduRate() != null ? row.getEduRate() : DEFAULT_EDU_RATE;
    }

    public BigDecimal localEduRateOrDefault() {
        FinSurchargeRate row = findRow();
        return row != null && row.getLocalEduRate() != null ? row.getLocalEduRate() : DEFAULT_LOCAL_EDU_RATE;
    }

    // ---------------------------------------------------------------- 写

    @Transactional
    public SurchargeRateView save(BigDecimal cityRate, BigDecimal eduRate, BigDecimal localEduRate) {
        BigDecimal city = normalize(cityRate, DEFAULT_CITY_RATE, "城建税率");
        if (!CITY_RATE_CHOICES.contains(city.setScale(2, RoundingMode.HALF_UP))) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "城建税率只能是 7%、5% 或 1%（市区 / 县城与镇 / 其他），收到 "
                            + city.stripTrailingZeros().toPlainString());
        }
        BigDecimal edu = normalize(eduRate, DEFAULT_EDU_RATE, "教育费附加率");
        BigDecimal localEdu = normalize(localEduRate, DEFAULT_LOCAL_EDU_RATE, "地方教育附加率");
        assertRange(edu, "教育费附加率");
        assertRange(localEdu, "地方教育附加率");

        FinSurchargeRate row = findRow();
        boolean create = row == null;
        if (create) {
            row = new FinSurchargeRate();
            row.setId(IdWorker.getId());
            row.setDocNo("SURCHARGE-RATE");
        }
        row.setCityRate(city);
        row.setEduRate(edu);
        row.setLocalEduRate(localEdu);
        if (create) {
            try {
                rateMapper.insert(row);
            } catch (org.springframework.dao.DuplicateKeyException e) {
                // 并发首建：唯一索引兜住（坑 25）
                FinSurchargeRate again = findRow();
                if (again == null) throw e;
                again.setCityRate(city);
                again.setEduRate(edu);
                again.setLocalEduRate(localEdu);
                requireUpdated(rateMapper.updateById(again));
            }
        } else {
            requireUpdated(rateMapper.updateById(row));
        }

        log.info("M149 附加税费率配置更新：城建 {} 教育 {} 地方 {}",
                city.toPlainString(), edu.toPlainString(), localEdu.toPlainString());
        return view();
    }

    // ---------------------------------------------------------------- 杂项

    private FinSurchargeRate findRow() {
        return rateMapper.selectOne(new LambdaQueryWrapper<FinSurchargeRate>().last("LIMIT 1"));
    }

    private BigDecimal normalize(BigDecimal value, BigDecimal byDefault, String what) {
        BigDecimal v = value == null ? byDefault : value;
        if (v.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, what + "不能为负数");
        }
        return v.setScale(RATE_SCALE, RoundingMode.HALF_UP);
    }

    private void assertRange(BigDecimal rate, String what) {
        if (rate.compareTo(MAX_SURCHARGE_RATE) > 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    what + " 不能超过 " + MAX_SURCHARGE_RATE.multiply(new BigDecimal("100")).stripTrailingZeros()
                            .toPlainString() + "%");
        }
    }

    private void requireUpdated(int rows) {
        // updateById 更新 0 行不抛异常（坑 52）
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "附加税费率配置已被他人修改，请刷新重试");
        }
    }
}
