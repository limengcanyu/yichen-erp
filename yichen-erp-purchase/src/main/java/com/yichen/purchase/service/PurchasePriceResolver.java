package com.yichen.purchase.service;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.purchase.dto.PurchasePriceQuoteView;
import com.yichen.purchase.entity.PurchasePriceAgreement;
import com.yichen.purchase.mapper.PurchasePriceAgreementMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 采购取价器（M136，设计 D3）：协议命中 > 物料参考进价 > 无。
 *
 * <p>订单、取价接口、将来别的模块一律走这里，保证「界面看到的价」与「保存落库的价」是同一套口径——
 * 前端自己算一遍是这条链最容易出错的地方（M135 已踩过一次）。</p>
 *
 * <p>本类只算「价」，不查最近成交：那部分属于提示信息（设计 D7），由
 * {@code PurchasePriceAgreementService.quote} 补上，避免取价器依赖服务形成环。</p>
 */
@Component
@RequiredArgsConstructor
public class PurchasePriceResolver {

    private final PurchasePriceAgreementMapper agreementMapper;
    private final BaseMaterialMapper materialMapper;

    /**
     * @param supplierId 供应商 id，可空（空 = 只可能回落物料参考进价）
     * @param materialId 物料 id，可空（空 = 无价）
     * @param date       取价基准日（单据日期），可空（按今天）；补录上月单不该取到本月价
     */
    public PurchasePriceQuoteView resolve(Long supplierId, Long materialId, LocalDate date) {
        LocalDate day = date != null ? date : LocalDate.now();

        PurchasePriceQuoteView view = new PurchasePriceQuoteView();
        if (materialId == null) {
            view.setPrice(BigDecimal.ZERO);
            view.setSource(PurchasePriceQuoteView.NONE);
            return view;
        }

        BaseMaterial material = materialMapper.selectById(materialId);
        BigDecimal materialPrice = material != null && material.getPurchasePrice() != null
                ? material.getPurchasePrice() : BigDecimal.ZERO;
        view.setMaterialPrice(materialPrice);

        if (supplierId != null) {
            PurchasePriceAgreement hit = agreementMapper.selectMatch(supplierId, materialId, day);
            if (hit != null && hit.getPrice() != null) {
                view.setPrice(hit.getPrice());
                view.setSource(PurchasePriceQuoteView.AGREEMENT);
                view.setAgreementId(hit.getId());
                view.setAgreementPrice(hit.getPrice());
                view.setValidFrom(hit.getValidFrom());
                view.setValidTo(hit.getValidTo());
                return view;
            }
        }

        if (materialPrice.compareTo(BigDecimal.ZERO) > 0) {
            view.setPrice(materialPrice);
            view.setSource(PurchasePriceQuoteView.MATERIAL);
            return view;
        }

        view.setPrice(BigDecimal.ZERO);
        view.setSource(PurchasePriceQuoteView.NONE);
        return view;
    }
}
