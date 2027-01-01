package com.yichen.sales.service;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.sales.dto.PriceQuoteView;
import com.yichen.sales.entity.SalesPriceAgreement;
import com.yichen.sales.mapper.SalesPriceAgreementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 取价器（M135，设计 D3）：协议命中 > 物料参考价 > 无。
 *
 * <p>订单、报价单、取价接口一律走这里，保证「界面看到的价」与「保存落库的价」是同一套口径——
 * 前端自己算一遍是这条链最容易出错的地方（改一处忘另一处）。</p>
 *
 * <p>数量为空按 1 处理（开单默认 1 件）：空数量落不到第一档会让价直接掉到参考价，
 * 用户看到的默认价就不是协议价了。</p>
 */
@Component
@RequiredArgsConstructor
public class PriceResolver {

    private final SalesPriceAgreementMapper agreementMapper;
    private final BaseMaterialMapper materialMapper;

    /**
     * @param customerId 客户 id，可空（空 = 只可能回落物料参考价）
     * @param materialId 物料 id，可空（空 = 无价）
     * @param quantity   数量，可空（按 1 处理）
     * @param date       取价基准日（单据日期），可空（按今天）
     */
    public PriceQuoteView resolve(Long customerId, Long materialId, BigDecimal quantity, LocalDate date) {
        LocalDate day = date != null ? date : LocalDate.now();
        BigDecimal qty = quantity != null && quantity.compareTo(BigDecimal.ZERO) > 0
                ? quantity : BigDecimal.ONE;

        PriceQuoteView view = new PriceQuoteView();
        if (materialId == null) {
            view.setPrice(BigDecimal.ZERO);
            view.setSource(PriceQuoteView.NONE);
            return view;
        }

        BaseMaterial material = materialMapper.selectById(materialId);
        BigDecimal materialPrice = material != null && material.getSalePrice() != null
                ? material.getSalePrice() : BigDecimal.ZERO;
        view.setMaterialPrice(materialPrice);

        if (customerId != null) {
            SalesPriceAgreement hit = agreementMapper.selectMatch(customerId, materialId, qty, day);
            if (hit != null && hit.getPrice() != null) {
                view.setPrice(hit.getPrice());
                view.setSource(PriceQuoteView.AGREEMENT);
                view.setAgreementId(hit.getId());
                view.setAgreementPrice(hit.getPrice());
                view.setMinQty(hit.getMinQty());
                view.setValidFrom(hit.getValidFrom());
                view.setValidTo(hit.getValidTo());
                return view;
            }
        }

        if (materialPrice.compareTo(BigDecimal.ZERO) > 0) {
            view.setPrice(materialPrice);
            view.setSource(PriceQuoteView.MATERIAL);
            return view;
        }

        view.setPrice(BigDecimal.ZERO);
        view.setSource(PriceQuoteView.NONE);
        return view;
    }
}
