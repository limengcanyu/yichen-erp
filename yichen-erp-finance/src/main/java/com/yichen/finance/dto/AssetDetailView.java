package com.yichen.finance.dto;

import com.yichen.finance.entity.FinAsset;
import com.yichen.finance.entity.FinAssetDepreciation;
import lombok.Data;

import java.util.List;

/**
 * 资产卡片详情：卡片本体 + 折旧明细（期间倒序）。
 */
@Data
public class AssetDetailView {
    private FinAsset asset;
    private List<FinAssetDepreciation> depreciations;
}
