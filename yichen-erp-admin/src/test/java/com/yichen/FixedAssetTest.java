package com.yichen;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.common.BusinessException;
import com.yichen.finance.dto.AssetRequest;
import com.yichen.finance.dto.AssetSummaryView;
import com.yichen.finance.dto.DepreciationRollbackResult;
import com.yichen.finance.dto.DepreciationRunResult;
import com.yichen.finance.entity.FinAsset;
import com.yichen.finance.entity.FinAssetDepreciation;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAssetDepreciationMapper;
import com.yichen.finance.mapper.FinAssetMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import com.yichen.finance.service.FinPeriodService;
import com.yichen.finance.service.FinanceService;
import com.yichen.finance.service.FixedAssetService;
import com.yichen.framework.config.TenantContext;
import com.yichen.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M39 固定资产（设计见 docs/fixed-asset-design.md）。
 *
 * <p>四条口径最容易被改坏：折旧额在启用时定格、最后一期取剩余补差、反计提走逻辑删除、
 * 折旧凭证 biz_id 是 yyyyMM 整数。数值全部用可整除的锚点，只有用例 6 故意用除不尽的原值。
 */
class FixedAssetTest extends PostgresIntegrationTest {

    /** 基准：2026-01 起启用，期间固定 2026-01..，测试库 fin_period 无行 = 全部未关账 */
    private static final LocalDate ACQUIRE_DATE = LocalDate.of(2026, 1, 10);
    private static final LocalDate IN_SERVICE_DATE = LocalDate.of(2026, 1, 15);
    private static final String P01 = "2026-01";
    private static final String P02 = "2026-02";
    private static final String P03 = "2026-03";

    @Autowired private FixedAssetService assetService;
    @Autowired private FinPeriodService periodService;
    @Autowired private FinAssetMapper assetMapper;
    @Autowired private FinAssetDepreciationMapper depreciationMapper;
    @Autowired private FinVoucherMapper voucherMapper;
    @Autowired private FinVoucherLineMapper voucherLineMapper;

    @BeforeEach
    void setUp() {
        TenantContext.setTenantId(1L);
    }

    // ------------------------------------------------------------ 1 新建

    @Test
    @DisplayName("1 新建卡片：DRAFT、编号 FA 开头、月折旧额仍为 null")
    void createDraft() {
        FinAsset asset = create("12000", "0.05", 24);

        assertEquals("DRAFT", asset.getStatus());
        assertTrue(asset.getDocNo().startsWith("FA"), "编号应以 FA 开头，实际 " + asset.getDocNo());
        assertEquals(0, new BigDecimal("12000").compareTo(asset.getOriginalValue()));
        assertEquals(24, asset.getUsefulLifeMonths());
        assertNull(asset.getMonthlyDepreciation(), "草稿阶段不该算月折旧额（启用时才定格）");
        assertEquals("STRAIGHT_LINE", asset.getDepreciationMethod());
    }

    // ------------------------------------------------------------ 2 启用

    @Test
    @DisplayName("2 启用：残值 600 / 月折旧 475 / 净值=原值，购入凭证 借1601 贷1002")
    void activateFreezesMonthlyAndPostsAcquisition() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());

        assertEquals("IN_USE", asset.getStatus());
        assertEquals(0, new BigDecimal("600").compareTo(asset.getResidualValue()));
        assertEquals(0, new BigDecimal("475").compareTo(asset.getMonthlyDepreciation()));
        assertEquals(0, BigDecimal.ZERO.compareTo(asset.getAccumulatedDepreciation()));
        assertEquals(0, new BigDecimal("12000").compareTo(asset.getNetBookValue()));
        assertEquals(IN_SERVICE_DATE, asset.getInServiceDate());

        FinVoucher v = voucher(FinanceService.BIZ_TYPE_ASSET_ACQUISITION, asset.getId());
        assertNotNull(v, "启用必须落购入凭证");
        assertEquals(0, new BigDecimal("12000").compareTo(line(v, "1601").getDebitAmount()));
        assertEquals(0, new BigDecimal("12000").compareTo(line(v, "1002").getCreditAmount()));
        assertEquals(v.getDocNo(), asset.getVoucherNo());
    }

    // ------------------------------------------------------------ 3 启用幂等

    @Test
    @DisplayName("3 二次启用：抛 30002，不生成第二张凭证")
    void activateTwiceRejected() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());

        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.activate(asset.getId(), activateReq()));
        assertEquals(30002, e.getCode());
        assertEquals(1, countVoucher(FinanceService.BIZ_TYPE_ASSET_ACQUISITION, asset.getId()));
    }

    // ------------------------------------------------------------ 4 启用后改原值

    @Test
    @DisplayName("4 已启用后改原值：抛 10001，库里原值未变")
    void updateAfterActivateRejected() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());

        AssetRequest req = request("99999", "0.05", 24);
        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.update(asset.getId(), req));
        assertEquals(10001, e.getCode());
        assertEquals(0, new BigDecimal("12000").compareTo(assetMapper.selectById(asset.getId()).getOriginalValue()));
    }

    // ------------------------------------------------------------ 5 计提一个月

    @Test
    @DisplayName("5 计提一个月：1 行折旧 + 1 张凭证，累计 475 / 净值 11525")
    void runOneMonth() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());

        DepreciationRunResult result = assetService.runDepreciation(P01);
        assertEquals(1, result.getAssetCount());
        assertEquals(0, new BigDecimal("475").compareTo(result.getTotalAmount()));

        FinAsset after = assetMapper.selectById(asset.getId());
        assertEquals(0, new BigDecimal("475").compareTo(after.getAccumulatedDepreciation()));
        assertEquals(0, new BigDecimal("11525").compareTo(after.getNetBookValue()));

        List<FinAssetDepreciation> rows = depreciation(P01);
        assertEquals(1, rows.size());
        assertEquals(asset.getDocNo() + "-" + P01, rows.get(0).getDocNo());
        assertEquals(0, new BigDecimal("475").compareTo(rows.get(0).getAccumulatedAfter()));
        assertEquals(0, new BigDecimal("11525").compareTo(rows.get(0).getNetBookValueAfter()));

        FinVoucher v = voucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202601L);
        assertNotNull(v, "折旧凭证 biz_id 必须是 yyyyMM 整数 202601");
        assertEquals(0, new BigDecimal("475").compareTo(line(v, "6602").getDebitAmount()));
        assertEquals(0, new BigDecimal("475").compareTo(line(v, "1602").getCreditAmount()));
        assertEquals(v.getDocNo(), rows.get(0).getVoucherNo());
    }

    // ------------------------------------------------------------ 6 尾差

    @Test
    @DisplayName("6 尾差：1000 / 残值率 0.1 / 7 期，提满后累计恰好 900.0000、净值 100.0000")
    void lastPeriodAbsorbsRemainder() {
        FinAsset asset = assetService.activate(create("1000", "0.1", 7).getId(), activateReq());
        BigDecimal monthly = asset.getMonthlyDepreciation();
        assertEquals(0, new BigDecimal("128.5714").compareTo(monthly));

        for (int i = 1; i <= 7; i++) {
            assetService.runDepreciation(String.format("2026-%02d", i));
        }

        FinAsset after = assetMapper.selectById(asset.getId());
        assertEquals(0, new BigDecimal("900").compareTo(after.getAccumulatedDepreciation()),
                "除不尽的尾差必须在最后一期补完，累计应恰好 900.0000");
        assertEquals(0, new BigDecimal("100").compareTo(after.getNetBookValue()));
        assertEquals(7, depreciation(P01).size() + depreciation(P02).size()
                + depreciation("2026-03").size() + depreciation("2026-04").size()
                + depreciation("2026-05").size() + depreciation("2026-06").size()
                + depreciation("2026-07").size());
    }

    // ------------------------------------------------------------ 7 重复计提

    @Test
    @DisplayName("7 重复计提同期：返回 0 台，折旧行仍 1 条、凭证仍 1 张")
    void rerunSamePeriodIsIdempotent() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.runDepreciation(P01);

        DepreciationRunResult again = assetService.runDepreciation(P01);
        assertEquals(0, again.getAssetCount());
        assertEquals(0, BigDecimal.ZERO.compareTo(again.getTotalAmount()));
        assertEquals(1, again.getSkippedAlreadyDone());
        assertEquals(1, depreciation(P01).size());
        assertEquals(1, countVoucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202601L));
        assertEquals(0, new BigDecimal("475").compareTo(assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()));
    }

    // ------------------------------------------------------------ 8 已提满

    @Test
    @DisplayName("8 提满后再计提：该资产不进清单，不生成新凭证")
    void fullyDepreciatedSkipped() {
        FinAsset asset = assetService.activate(create("1000", "0", 2).getId(), activateReq());
        assetService.runDepreciation(P01);
        assetService.runDepreciation(P02);
        assertEquals(0, new BigDecimal("1000").compareTo(assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()));

        DepreciationRunResult result = assetService.runDepreciation(P03);
        assertEquals(0, result.getAssetCount());
        assertEquals(1, result.getSkippedFullyDepreciated());
        assertEquals(0, countVoucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202603L));
        assertEquals(0, depreciation(P03).size());
    }

    // ------------------------------------------------------------ 9 反计提

    @Test
    @DisplayName("9 反计提最近一期：折旧行与凭证都逻辑删除，累计折旧回退")
    void rollbackLatestRestoresCard() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.runDepreciation(P01);
        assetService.runDepreciation(P02);
        assertEquals(0, new BigDecimal("950").compareTo(assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()));

        DepreciationRollbackResult result = assetService.rollbackDepreciation(P02);
        assertEquals(1, result.getAssetCount());
        assertEquals(0, new BigDecimal("475").compareTo(result.getTotalAmount()));
        assertNotNull(result.getVoucherNo());

        assertEquals(0, depreciation(P02).size(), "折旧行应被逻辑删除");
        assertEquals(1, depreciationAllIncludingDeleted(P02).size(),
                "是逻辑删除不是物理删除——行要留库可追溯");
        assertNull(voucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202602L), "折旧凭证应被逻辑删除");

        FinAsset after = assetMapper.selectById(asset.getId());
        assertEquals(0, new BigDecimal("475").compareTo(after.getAccumulatedDepreciation()));
        assertEquals(0, new BigDecimal("11525").compareTo(after.getNetBookValue()));
        assertEquals(1, depreciation(P01).size(), "更早期间不受影响");
    }

    @Test
    @DisplayName("9b 反计提非最近一期：抛 30002")
    void rollbackNonLatestRejected() {
        assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.runDepreciation(P01);
        assetService.runDepreciation(P02);

        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.rollbackDepreciation(P01));
        assertEquals(30002, e.getCode());
    }

    @Test
    @DisplayName("16 该期折旧含已报废资产：反计提抛 30002 并点名资产，卡片与折旧行都不动")
    void rollbackBlockedWhenPeriodHasDisposedAsset() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.runDepreciation(P01);
        assetService.dispose(asset.getId(), LocalDate.of(2026, 1, 20));

        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.rollbackDepreciation(P01));
        assertEquals(30002, e.getCode());
        assertTrue(e.getMessage().contains(asset.getDocNo()), "报错应点名已报废资产，实际：" + e.getMessage());
        assertEquals(1, depreciation(P01).size(), "守卫必须先于删除，折旧行不能被删");
        assertEquals(0, new BigDecimal("475").compareTo(
                assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()));
        assertNotNull(voucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202601L), "折旧凭证不能被逻辑删除");
    }

    // ------------------------------------------------------------ 10 反计提后重提

    @Test
    @DisplayName("10 反计提后重提：不撞 uk_fin_voucher_biz，凭证号正常生成")
    void rerunAfterRollback() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.runDepreciation(P01);
        String firstNo = voucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202601L).getDocNo();
        assetService.rollbackDepreciation(P01);

        DepreciationRunResult rerun = assetService.runDepreciation(P01);
        assertEquals(1, rerun.getAssetCount());
        FinVoucher v = voucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202601L);
        assertNotNull(v, "重提必须能重新生成凭证（不是撞部分唯一索引）");
        assertNotEquals(firstNo, v.getDocNo(), "重提应生成新凭证号");
        assertEquals(0, new BigDecimal("475").compareTo(assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()));
    }

    // ------------------------------------------------------------ 11 处置

    @Test
    @DisplayName("11 报废：借1602 475 + 借6711 11525 贷1601 12000，状态 DISPOSED")
    void disposeScrap() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.runDepreciation(P01);

        FinAsset disposed = assetService.dispose(asset.getId(), LocalDate.of(2026, 2, 20));
        assertEquals("DISPOSED", disposed.getStatus());
        assertEquals("SCRAP", disposed.getDisposalType());
        assertEquals(LocalDate.of(2026, 2, 20), disposed.getDisposalDate());
        assertNotNull(disposed.getDisposalVoucherNo());

        FinVoucher v = voucher(FinanceService.BIZ_TYPE_ASSET_DISPOSAL, asset.getId());
        assertNotNull(v, "报废必须落处置凭证");
        assertEquals(0, new BigDecimal("475").compareTo(line(v, "1602").getDebitAmount()));
        assertEquals(0, new BigDecimal("11525").compareTo(line(v, "6711").getDebitAmount()));
        assertEquals(0, new BigDecimal("12000").compareTo(line(v, "1601").getCreditAmount()));
        BigDecimal debit = new BigDecimal("475").add(new BigDecimal("11525"));
        assertEquals(0, debit.compareTo(new BigDecimal("12000")), "借贷必须平衡");
        assertEquals(1, disposed.getPendingDepreciationMonths(), "2 月未计提应回传 1 个月提示");
    }

    // ------------------------------------------------------------ 12 处置后

    @Test
    @DisplayName("12 处置后不进计提清单、修改报 10001")
    void disposedAssetIsFrozen() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.dispose(asset.getId(), LocalDate.of(2026, 1, 20));

        DepreciationRunResult result = assetService.runDepreciation(P02);
        assertEquals(0, result.getAssetCount());
        assertEquals(0, result.getSkippedNotStarted());
        assertEquals(0, depreciation(P02).size());

        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.update(asset.getId(), request("12000", "0.05", 24)));
        assertEquals(10001, e.getCode());

        BusinessException again = assertThrows(BusinessException.class,
                () -> assetService.dispose(asset.getId(), LocalDate.of(2026, 3, 1)));
        assertEquals(30002, again.getCode());
    }

    // ------------------------------------------------------------ 13 已关账

    @Test
    @DisplayName("13 期间已关账计提：抛 30004，折旧行 0 条、卡片累计折旧未变（整批回滚）")
    void closedPeriodBlocksRun() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        periodService.close(P01, "测试关账");

        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.runDepreciation(P01));
        assertEquals(30004, e.getCode());

        assertEquals(0, depreciation(P01).size(), "整批回滚后不应留下折旧行");
        assertEquals(0, BigDecimal.ZERO.compareTo(
                assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()), "卡片累计折旧不应变化");
        assertNull(voucher(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION, 202601L), "不应留下折旧凭证");
    }

    // ------------------------------------------------------------ 14 欠期

    @Test
    @DisplayName("14 欠期拦截：1 月启用直接提 3 月，抛 10001 且提示缺 2026-01、2026-02")
    void missingPeriodsBlocked() {
        FinAsset asset = assetService.activate(create("12000", "0.05", 24).getId(), activateReq());

        BusinessException e = assertThrows(BusinessException.class,
                () -> assetService.runDepreciation(P03));
        assertEquals(10001, e.getCode());
        assertTrue(e.getMessage().contains(P01) && e.getMessage().contains(P02),
                "报错应列出缺失期间，实际：" + e.getMessage());
        assertEquals(0, depreciation(P03).size());
        assertEquals(0, BigDecimal.ZERO.compareTo(
                assetMapper.selectById(asset.getId()).getAccumulatedDepreciation()));
    }

    // ------------------------------------------------------------ 15 汇总

    @Test
    @DisplayName("15 台账汇总：只算在用资产，原值/累计/净值合计与分类分组一致")
    void summaryOnlyCountsInUse() {
        assetService.activate(create("12000", "0.05", 24).getId(), activateReq());
        assetService.activate(create("6000", "0", 12).getId(), activateReq());
        FinAsset draft = create("3000", "0", 12);
        assetService.runDepreciation(P01);

        AssetSummaryView view = assetService.summary();
        assertEquals(2, view.getAssetCount(), "草稿卡片不进汇总，实际 " + view.getAssetCount());
        assertEquals(0, new BigDecimal("18000").compareTo(view.getTotalOriginalValue()));
        assertEquals(0, new BigDecimal("975").compareTo(view.getTotalAccumulated()),
                "12000 提 475 + 6000 提 500");
        assertEquals(0, new BigDecimal("17025").compareTo(view.getTotalNetBookValue()));
        assertEquals(1, view.getByCategory().size());
        assertEquals(2, view.getByCategory().get(0).getCount());
        assertEquals("DRAFT", assetMapper.selectById(draft.getId()).getStatus(), "草稿不该被汇总动作改动");
    }

    // ------------------------------------------------------------ helpers

    private FinAsset create(String originalValue, String residualRate, int months) {
        return assetService.create(request(originalValue, residualRate, months));
    }

    private AssetRequest request(String originalValue, String residualRate, int months) {
        AssetRequest req = new AssetRequest();
        req.setAssetName("数控车床");
        req.setAssetCategory("MACHINE");
        req.setSpec("CK6136");
        req.setAcquireType("PURCHASE");
        req.setAcquireDate(ACQUIRE_DATE);
        req.setOriginalValue(new BigDecimal(originalValue));
        req.setResidualRate(new BigDecimal(residualRate));
        req.setUsefulLifeMonths(months);
        return req;
    }

    private AssetRequest activateReq() {
        AssetRequest req = new AssetRequest();
        req.setInServiceDate(IN_SERVICE_DATE);
        return req;
    }

    private List<FinAssetDepreciation> depreciation(String period) {
        return depreciationMapper.selectList(new LambdaQueryWrapper<FinAssetDepreciation>()
                .eq(FinAssetDepreciation::getPeriod, period)
                .orderByAsc(FinAssetDepreciation::getAssetDocNo));
    }

    /** 直接查库（绕过 @TableLogic）看有没有残留行——用于断言「逻辑删除」而不是物理删除 */
    private List<FinAssetDepreciation> depreciationAllIncludingDeleted(String period) {
        return jdbc.query("SELECT id FROM fin_asset_depreciation WHERE period = ?",
                (rs, i) -> {
                    FinAssetDepreciation row = new FinAssetDepreciation();
                    row.setId(rs.getLong("id"));
                    return row;
                }, period);
    }

    private FinVoucher voucher(String bizType, Long bizId) {
        return voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, bizType)
                .eq(FinVoucher::getBizId, bizId)
                .last("LIMIT 1"));
    }

    private int countVoucher(String bizType, Long bizId) {
        return voucherMapper.selectList(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, bizType)
                .eq(FinVoucher::getBizId, bizId)).size();
    }

    private FinVoucherLine line(FinVoucher voucher, String subjectCode) {
        FinVoucherLine line = voucherLineMapper.selectOne(new LambdaQueryWrapper<FinVoucherLine>()
                .eq(FinVoucherLine::getVoucherId, voucher.getId())
                .eq(FinVoucherLine::getSubjectCode, subjectCode)
                .last("LIMIT 1"));
        assertNotNull(line, "凭证 " + voucher.getDocNo() + " 缺少科目 " + subjectCode + " 的分录");
        return line;
    }
}
