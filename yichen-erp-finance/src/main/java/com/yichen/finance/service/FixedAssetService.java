package com.yichen.finance.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.finance.dto.AssetDetailView;
import com.yichen.finance.dto.AssetRequest;
import com.yichen.finance.dto.AssetSummaryView;
import com.yichen.finance.dto.DepreciationRollbackResult;
import com.yichen.finance.dto.DepreciationRunResult;
import com.yichen.finance.dto.VoucherPostRequest;
import com.yichen.finance.entity.FinAsset;
import com.yichen.finance.entity.FinAssetDepreciation;
import com.yichen.finance.entity.FinVoucher;
import com.yichen.finance.entity.FinVoucherLine;
import com.yichen.finance.mapper.FinAssetDepreciationMapper;
import com.yichen.finance.mapper.FinAssetMapper;
import com.yichen.finance.mapper.FinVoucherLineMapper;
import com.yichen.finance.mapper.FinVoucherMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 固定资产服务（M39）：卡片登记 → 启用入账 → 月度折旧 → 报废处置。
 * <p>设计见 docs/fixed-asset-design.md。四条口径最容易被改坏：
 * <ol>
 *   <li><b>折旧金额在启用时定格</b>（C3）：不动「每期现算」，否则改年限会改写已出报表的历史月份。</li>
 *   <li><b>最后一期取「剩余应提」补差</b>（C4 / 自审 Q4）：先 min 再取是不够的——
 *       原值 1000 / 残值 100 / 7 期会差 0.0002 永远挂在账上。到期那一期必须直接取 remaining。</li>
 *   <li><b>反计提是逻辑删除，不是置 VOID</b>（C5）：uk_fin_voucher_biz 是 WHERE deleted=FALSE 的部分索引。</li>
 *   <li><b>折旧凭证 biz_id 是 yyyyMM 整数</b>（C4）：不是 fin_period.id——计提时期间通常还没关账，没有行。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FixedAssetService {

    private static final DateTimeFormatter DOC_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter PERIOD_FMT = DateTimeFormatter.ofPattern("yyyy-MM");

    private static final String STATUS_DRAFT = "DRAFT";
    private static final String STATUS_IN_USE = "IN_USE";
    private static final String STATUS_DISPOSED = "DISPOSED";
    private static final String METHOD_STRAIGHT_LINE = "STRAIGHT_LINE";
    private static final String DISPOSAL_SCRAP = "SCRAP";

    private static final String SUBJECT_FA = "1601";
    private static final String SUBJECT_DEP_ACC = "1602";
    private static final String SUBJECT_EXPENSE = "6602";
    private static final String SUBJECT_NON_OPERATING = "6711";
    private static final String SUBJECT_BANK = "1002";

    private static final Set<String> CATEGORIES =
            Set.of("HOUSE", "MACHINE", "VEHICLE", "ELECTRONIC", "FURNITURE", "OTHER");
    private static final Set<String> ACQUIRE_TYPES =
            Set.of("PURCHASE", "SELF_BUILT", "INVEST", "DONATE");

    private static final BigDecimal MAX_RESIDUAL_RATE = BigDecimal.ONE;

    private final FinAssetMapper assetMapper;
    private final FinAssetDepreciationMapper depreciationMapper;
    private final FinVoucherMapper voucherMapper;
    private final FinVoucherLineMapper lineMapper;
    private final FinanceService financeService;
    private final FinPeriodService periodService;

    // ---------------------------------------------------------------- 查询

    public IPage<FinAsset> page(long pageNum, long pageSize, String keyword,
                                String assetCategory, String status, Long deptId) {
        LambdaQueryWrapper<FinAsset> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(FinAsset::getDocNo, keyword)
                    .or().like(FinAsset::getAssetName, keyword)
                    .or().like(FinAsset::getSpec, keyword));
        }
        if (StringUtils.hasText(assetCategory)) wrapper.eq(FinAsset::getAssetCategory, assetCategory);
        if (StringUtils.hasText(status)) wrapper.eq(FinAsset::getStatus, status);
        if (deptId != null) wrapper.eq(FinAsset::getDeptId, deptId);
        wrapper.orderByDesc(FinAsset::getCreatedTime);
        IPage<FinAsset> page = assetMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
        fillMonthCounts(page.getRecords());
        return page;
    }

    public AssetDetailView detail(Long id) {
        FinAsset asset = requireAsset(id);
        List<FinAssetDepreciation> rows = depreciationMapper.selectList(
                new LambdaQueryWrapper<FinAssetDepreciation>()
                        .eq(FinAssetDepreciation::getAssetId, id)
                        .orderByDesc(FinAssetDepreciation::getPeriod));
        AssetDetailView view = new AssetDetailView();
        view.setAsset(asset);
        view.setDepreciations(rows);
        asset.setDepreciatedMonths(rows.size());
        asset.setRemainingMonths(remainingMonths(asset, rows.size()));
        return view;
    }

    /** 某期的折旧清单（按资产编号升序） */
    public List<FinAssetDepreciation> listDepreciation(String period) {
        requirePeriodFormat(period);
        return depreciationMapper.selectList(new LambdaQueryWrapper<FinAssetDepreciation>()
                .eq(FinAssetDepreciation::getPeriod, period)
                .orderByAsc(FinAssetDepreciation::getAssetDocNo));
    }

    // ---------------------------------------------------------------- 卡片增删改

    @Transactional
    public FinAsset create(AssetRequest req) {
        validate(req);
        FinAsset asset = new FinAsset();
        applyRequest(asset, req);
        asset.setDocNo(generateDocNo());
        asset.setStatus(STATUS_DRAFT);
        asset.setDepreciationMethod(METHOD_STRAIGHT_LINE);
        asset.setAccumulatedDepreciation(BigDecimal.ZERO);
        assetMapper.insert(asset);
        return asset;
    }

    /**
     * 修改卡片：仅 DRAFT。
     * <p>用 LambdaUpdateWrapper 全字段 set 而不是 updateById——可空字段（spec / deptId / location / 供应商…）
     * 传 null 时必须真的清空，updateById 会跳 null（AGENTS.md 坑 16）。
     * <p>update(null, wrapper) 不触发 MetaObjectHandler 的 UPDATE 填充，所以 updated_time 要显式 set。
     */
    @Transactional
    public FinAsset update(Long id, AssetRequest req) {
        FinAsset asset = requireAsset(id);
        if (!STATUS_DRAFT.equals(asset.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "只有草稿状态的资产卡片可以修改（当前 " + asset.getStatus() + "），已启用资产如需修正请报废后重新登记");
        }
        validate(req);
        assetMapper.update(null, new LambdaUpdateWrapper<FinAsset>()
                .eq(FinAsset::getId, id)
                .set(FinAsset::getAssetName, req.getAssetName())
                .set(FinAsset::getAssetCategory, req.getAssetCategory())
                .set(FinAsset::getSpec, req.getSpec())
                .set(FinAsset::getDeptId, req.getDeptId())
                .set(FinAsset::getDeptName, req.getDeptName())
                .set(FinAsset::getLocation, req.getLocation())
                .set(FinAsset::getAcquireType, StringUtils.hasText(req.getAcquireType()) ? req.getAcquireType() : "PURCHASE")
                .set(FinAsset::getAcquireDate, req.getAcquireDate())
                .set(FinAsset::getOriginalValue, req.getOriginalValue())
                .set(FinAsset::getResidualRate, req.getResidualRate() == null ? new BigDecimal("0.05") : req.getResidualRate())
                .set(FinAsset::getUsefulLifeMonths, req.getUsefulLifeMonths())
                .set(FinAsset::getSupplierId, req.getSupplierId())
                .set(FinAsset::getSupplierName, req.getSupplierName())
                .set(FinAsset::getExternalNo, req.getExternalNo())
                .set(FinAsset::getRemark, req.getRemark())
                .set(FinAsset::getUpdatedTime, LocalDateTime.now()));
        return requireAsset(id);
    }

    @Transactional
    public void delete(Long id) {
        FinAsset asset = requireAsset(id);
        if (!STATUS_DRAFT.equals(asset.getStatus())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "只有草稿状态的资产卡片可以删除，已启用资产请走报废处置");
        }
        assetMapper.deleteById(id);
    }

    // ---------------------------------------------------------------- 启用

    /**
     * 启用资产：定格残值 / 月折旧额 / 净值，落购入凭证（借 1601 贷 1002）。
     * <p>为什么不在新建时就记账：卡片常「先建档、后验收」，未验收就入账会虚增资产（设计 C8）。
     */
    @Transactional
    public FinAsset activate(Long id, AssetRequest req) {
        FinAsset asset = requireAsset(id);
        if (!STATUS_DRAFT.equals(asset.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有草稿状态的资产可以启用（当前 " + asset.getStatus() + "）");
        }
        LocalDate inServiceDate = (req != null && req.getInServiceDate() != null)
                ? req.getInServiceDate() : LocalDate.now();
        if (asset.getOriginalValue() == null || asset.getOriginalValue().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "原值必须大于 0");
        }
        if (asset.getUsefulLifeMonths() == null || asset.getUsefulLifeMonths() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "使用月数必须大于 0");
        }

        BigDecimal residualRate = asset.getResidualRate() == null ? new BigDecimal("0.05") : asset.getResidualRate();
        BigDecimal residualValue = scale(asset.getOriginalValue().multiply(residualRate));
        BigDecimal depreciableBase = asset.getOriginalValue().subtract(residualValue);
        if (depreciableBase.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "残值不能大于原值");
        }
        BigDecimal monthly = scale(depreciableBase.divide(
                BigDecimal.valueOf(asset.getUsefulLifeMonths()), 4, RoundingMode.HALF_UP));

        asset.setInServiceDate(inServiceDate);
        asset.setResidualValue(residualValue);
        asset.setMonthlyDepreciation(monthly);
        asset.setAccumulatedDepreciation(BigDecimal.ZERO);
        asset.setNetBookValue(scale(asset.getOriginalValue()));
        asset.setStatus(STATUS_IN_USE);

        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(FinanceService.BIZ_TYPE_ASSET_ACQUISITION);
        post.setBizId(asset.getId());
        post.setBizNo(asset.getDocNo());
        post.setVoucherDate(inServiceDate);
        post.setRemark("固定资产购入：" + asset.getAssetName());
        post.setLines(List.of(
                line("固定资产购入 " + asset.getAssetName(), SUBJECT_FA, asset.getOriginalValue(), null),
                line("固定资产购入 " + asset.getAssetName(), SUBJECT_BANK, null, asset.getOriginalValue())));
        FinVoucher voucher = financeService.post(post);
        asset.setVoucherNo(voucher.getDocNo());
        assetMapper.updateById(asset);
        return asset;
    }

    // ---------------------------------------------------------------- 折旧

    /**
     * 按期间计提折旧（一次一张汇总凭证）。
     * <p>先校验期间未关账再插行——虽然 financeService.post 也会拦，但那时折旧行已插、要靠事务回滚，
     * 提前拦能给出更直接的报错。
     */
    @Transactional
    public DepreciationRunResult runDepreciation(String period) {
        YearMonth yearMonth = requirePeriodFormat(period);
        LocalDate periodEnd = yearMonth.atEndOfMonth();
        periodService.requireOpen(periodEnd);

        List<FinAsset> assets = assetMapper.selectList(new LambdaQueryWrapper<FinAsset>()
                .eq(FinAsset::getStatus, STATUS_IN_USE)
                .orderByAsc(FinAsset::getDocNo));

        DepreciationRunResult result = new DepreciationRunResult();
        result.setPeriod(period);
        result.setTotalAmount(BigDecimal.ZERO);
        if (assets.isEmpty()) {
            return result;
        }

        Set<Long> assetIds = assets.stream().map(FinAsset::getId).collect(Collectors.toSet());
        Map<Long, List<FinAssetDepreciation>> existingByAsset = depreciationMapper.selectList(
                        new LambdaQueryWrapper<FinAssetDepreciation>()
                                .in(FinAssetDepreciation::getAssetId, assetIds))
                .stream()
                .collect(Collectors.groupingBy(FinAssetDepreciation::getAssetId));

        // 第一阶段：先把所有「欠期」查清，一个都不许提前插行（否则补提顺序会乱）
        List<String> missingMessages = new ArrayList<>();
        for (FinAsset asset : assets) {
            if (asset.getInServiceDate() == null) {
                continue;
            }
            String startPeriod = asset.getInServiceDate().format(PERIOD_FMT);
            if (period.compareTo(startPeriod) < 0) {
                continue;
            }
            Set<String> done = existingByAsset.getOrDefault(asset.getId(), List.of()).stream()
                    .map(FinAssetDepreciation::getPeriod).collect(Collectors.toCollection(HashSet::new));
            List<String> missing = new ArrayList<>();
            String cursor = startPeriod;
            while (cursor.compareTo(period) < 0) {
                if (!done.contains(cursor)) {
                    missing.add(cursor);
                }
                cursor = YearMonth.parse(cursor).plusMonths(1).format(PERIOD_FMT);
            }
            if (!missing.isEmpty()) {
                missingMessages.add(asset.getDocNo() + " 缺 " + String.join("、", missing));
            }
        }
        if (!missingMessages.isEmpty()) {
            String joined = missingMessages.stream().limit(3).collect(Collectors.joining("；"));
            String more = missingMessages.size() > 3 ? "（共 " + missingMessages.size() + " 台）" : "";
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "存在未计提的前期，请按期间顺序先补提：" + joined + more);
        }

        // 第二阶段：逐台计提
        BigDecimal total = BigDecimal.ZERO;
        List<FinAssetDepreciation> inserted = new ArrayList<>();
        for (FinAsset asset : assets) {
            if (asset.getInServiceDate() == null) {
                result.setSkippedNotStarted(result.getSkippedNotStarted() + 1);
                continue;
            }
            String startPeriod = asset.getInServiceDate().format(PERIOD_FMT);
            if (period.compareTo(startPeriod) < 0) {
                result.setSkippedNotStarted(result.getSkippedNotStarted() + 1);
                continue;
            }
            List<FinAssetDepreciation> doneRows = existingByAsset.getOrDefault(asset.getId(), List.of());
            if (doneRows.stream().anyMatch(r -> period.equals(r.getPeriod()))) {
                result.setSkippedAlreadyDone(result.getSkippedAlreadyDone() + 1);
                continue;
            }
            int doneMonths = doneRows.size();
            BigDecimal residual = nullToZero(asset.getResidualValue());
            BigDecimal accumulated = nullToZero(asset.getAccumulatedDepreciation());
            BigDecimal remaining = scale(nullToZero(asset.getOriginalValue()).subtract(residual).subtract(accumulated));
            if (remaining.signum() <= 0) {
                result.setSkippedFullyDepreciated(result.getSkippedFullyDepreciated() + 1);
                continue;
            }
            BigDecimal monthly = nullToZero(asset.getMonthlyDepreciation());
            int lifeMonths = asset.getUsefulLifeMonths() == null ? 0 : asset.getUsefulLifeMonths();
            // 自审 Q4：到期那一期直接取剩余应提，不能只靠 min——否则除不尽的尾差永远挂在账上
            boolean lastPeriod = lifeMonths > 0 && doneMonths + 1 >= lifeMonths;
            BigDecimal amount = lastPeriod ? remaining : monthly.min(remaining);
            if (amount.signum() <= 0) {
                result.setSkippedFullyDepreciated(result.getSkippedFullyDepreciated() + 1);
                continue;
            }
            amount = scale(amount);
            BigDecimal accumulatedAfter = scale(accumulated.add(amount));
            BigDecimal netAfter = scale(nullToZero(asset.getOriginalValue()).subtract(accumulatedAfter));

            FinAssetDepreciation row = new FinAssetDepreciation();
            row.setDocNo(asset.getDocNo() + "-" + period);
            row.setStatus("POSTED");
            row.setAssetId(asset.getId());
            row.setAssetDocNo(asset.getDocNo());
            row.setAssetName(asset.getAssetName());
            row.setPeriod(period);
            row.setDepreciationAmount(amount);
            row.setAccumulatedAfter(accumulatedAfter);
            row.setNetBookValueAfter(netAfter);
            depreciationMapper.insert(row);
            inserted.add(row);

            asset.setAccumulatedDepreciation(accumulatedAfter);
            asset.setNetBookValue(netAfter);
            assetMapper.updateById(asset);

            total = total.add(amount);
        }

        result.setAssetCount(inserted.size());
        result.setTotalAmount(scale(total));
        if (inserted.isEmpty()) {
            return result;
        }

        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(FinanceService.BIZ_TYPE_ASSET_DEPRECIATION);
        post.setBizId(periodToBizId(period));
        post.setBizNo("折旧-" + period);
        post.setVoucherDate(periodEnd);
        post.setRemark("固定资产折旧 " + period + "：本期 " + inserted.size() + " 台，合计 " + total.toPlainString());
        post.setLines(List.of(
                line("计提固定资产折旧 " + period, SUBJECT_EXPENSE, total, null),
                line("计提固定资产折旧 " + period, SUBJECT_DEP_ACC, null, total)));
        FinVoucher voucher = financeService.post(post);

        for (FinAssetDepreciation row : inserted) {
            FinAssetDepreciation patch = new FinAssetDepreciation();
            patch.setId(row.getId());
            patch.setVoucherNo(voucher.getDocNo());
            depreciationMapper.updateById(patch);
        }
        result.setVoucherNo(voucher.getDocNo());
        result.setVoucherId(voucher.getId());
        return result;
    }

    /**
     * 反计提：逻辑删除该期折旧行与凭证，累计折旧回滚。
     * <p>三条守卫（设计 C5）：只能是最近一期、期间必须仍 OPEN、凭证与行一起逻辑删除（不置 VOID）。
     */
    @Transactional
    public DepreciationRollbackResult rollbackDepreciation(String period) {
        YearMonth yearMonth = requirePeriodFormat(period);
        List<FinAssetDepreciation> rows = depreciationMapper.selectList(
                new LambdaQueryWrapper<FinAssetDepreciation>().eq(FinAssetDepreciation::getPeriod, period));
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "期间 " + period + " 没有折旧记录");
        }
        String latest = latestPeriod();
        if (!period.equals(latest)) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只能反计提最近一个已计提期间（当前为 " + latest + "），更早期间请依次反计提");
        }
        periodService.requireOpen(yearMonth.atEndOfMonth());

        // 逆序守卫：该期折旧里有已报废资产时不能反计提。
        // 报废凭证已经把「当时的累计折旧」定格进了 1602，反计提会把卡片累计折旧改小、账面与已出的
        // 处置凭证对不上；而反做报废本版没做（C6 只做报废）。宁可拦住也不留无声的账实不符。
        List<Long> assetIds = rows.stream().map(FinAssetDepreciation::getAssetId).distinct().toList();
        List<String> disposedDocNos = assetMapper.selectBatchIds(assetIds).stream()
                .filter(a -> STATUS_DISPOSED.equals(a.getStatus()))
                .map(FinAsset::getDocNo).toList();
        if (!disposedDocNos.isEmpty()) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "该期折旧含已报废资产（" + String.join("、", disposedDocNos)
                            + "），报废凭证已按当时累计折旧记账，反计提会让账面与凭证不符；"
                            + "如需重做请先在库里核对处置凭证（本版未开放反做报废）");
        }

        BigDecimal total = BigDecimal.ZERO;
        for (FinAssetDepreciation row : rows) {
            FinAsset asset = assetMapper.selectById(row.getAssetId());
            if (asset != null) {
                BigDecimal accumulated = nullToZero(asset.getAccumulatedDepreciation())
                        .subtract(nullToZero(row.getDepreciationAmount()));
                if (accumulated.signum() < 0) {
                    accumulated = BigDecimal.ZERO;
                }
                asset.setAccumulatedDepreciation(scale(accumulated));
                asset.setNetBookValue(scale(nullToZero(asset.getOriginalValue()).subtract(accumulated)));
                assetMapper.updateById(asset);
            }
            total = total.add(nullToZero(row.getDepreciationAmount()));
            depreciationMapper.deleteById(row.getId());
        }

        String voucherNo = null;
        FinVoucher voucher = voucherMapper.selectOne(new LambdaQueryWrapper<FinVoucher>()
                .eq(FinVoucher::getBizType, FinanceService.BIZ_TYPE_ASSET_DEPRECIATION)
                .eq(FinVoucher::getBizId, periodToBizId(period))
                .last("LIMIT 1"));
        if (voucher != null) {
            voucherNo = voucher.getDocNo();
            // 逻辑删除而非置 VOID：uk_fin_voucher_biz 是 WHERE deleted=FALSE 的部分索引（同 M33 的坑）
            lineMapper.delete(new LambdaQueryWrapper<FinVoucherLine>()
                    .eq(FinVoucherLine::getVoucherId, voucher.getId()));
            voucherMapper.deleteById(voucher.getId());
        }

        DepreciationRollbackResult result = new DepreciationRollbackResult();
        result.setPeriod(period);
        result.setAssetCount(rows.size());
        result.setTotalAmount(scale(total));
        result.setVoucherNo(voucherNo);
        log.info("反计提固定资产折旧：{} 共 {} 台 {} 元，凭证 {}", period, rows.size(), total.toPlainString(), voucherNo);
        return result;
    }

    // ---------------------------------------------------------------- 处置

    /**
     * 报废处置：借 1602（已提全额）+ 借 6711（净值）贷 1601（原值）。
     * <p>不强制补提未提月份，但把未提月数回传（pendingDepreciationMonths）让前端明确提示——
     * 静默按当前净值处置会让人以为折旧照提过（设计 C6 / 自审 Q7）。
     */
    @Transactional
    public FinAsset dispose(Long id, LocalDate disposalDate) {
        FinAsset asset = requireAsset(id);
        if (!STATUS_IN_USE.equals(asset.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "只有在用状态的资产可以处置（当前 " + asset.getStatus() + "）");
        }
        LocalDate date = disposalDate == null ? LocalDate.now() : disposalDate;
        if (asset.getInServiceDate() != null && date.isBefore(asset.getInServiceDate())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "处置日期不能早于启用日期");
        }

        BigDecimal original = scale(nullToZero(asset.getOriginalValue()));
        BigDecimal accumulated = scale(nullToZero(asset.getAccumulatedDepreciation()));
        BigDecimal net = scale(original.subtract(accumulated));
        if (net.signum() < 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "账面净值异常（累计折旧 " + accumulated.toPlainString() + " 大于原值 " + original.toPlainString() + "），请先核对折旧记录");
        }

        List<VoucherPostRequest.Line> lines = new ArrayList<>();
        // 从未计提就报废的资产累计折旧为 0：不能拼一条「借 1602 0」的分录，
        // FinanceService.post 要求每条分录借方或贷方有且仅有一个正数金额（0 会被拒）。
        if (accumulated.signum() > 0) {
            lines.add(line("固定资产报废 " + asset.getAssetName(), SUBJECT_DEP_ACC, accumulated, null));
        }
        if (net.signum() > 0) {
            lines.add(line("固定资产报废 " + asset.getAssetName() + " 净值转营业外支出", SUBJECT_NON_OPERATING, net, null));
        }
        lines.add(line("固定资产报废 " + asset.getAssetName(), SUBJECT_FA, null, original));

        VoucherPostRequest post = new VoucherPostRequest();
        post.setBizType(FinanceService.BIZ_TYPE_ASSET_DISPOSAL);
        post.setBizId(asset.getId());
        post.setBizNo(asset.getDocNo());
        post.setVoucherDate(date);
        post.setRemark("固定资产报废：" + asset.getAssetName());
        post.setLines(lines);
        FinVoucher voucher = financeService.post(post);

        asset.setStatus(STATUS_DISPOSED);
        asset.setDisposalDate(date);
        asset.setDisposalType(DISPOSAL_SCRAP);
        asset.setDisposalVoucherNo(voucher.getDocNo());
        assetMapper.updateById(asset);

        int pending = pendingDepreciationMonths(asset);
        asset.setPendingDepreciationMonths(pending);
        if (pending > 0) {
            log.info("资产 {} 报废时尚有 {} 个期间未计提折旧", asset.getDocNo(), pending);
        }
        return asset;
    }

    // ---------------------------------------------------------------- 汇总

    public AssetSummaryView summary() {
        List<FinAsset> assets = assetMapper.selectList(new LambdaQueryWrapper<FinAsset>()
                .eq(FinAsset::getStatus, STATUS_IN_USE));
        AssetSummaryView view = new AssetSummaryView();
        view.setAssetCount(assets.size());
        BigDecimal original = BigDecimal.ZERO;
        BigDecimal accumulated = BigDecimal.ZERO;
        BigDecimal net = BigDecimal.ZERO;
        Map<String, AssetSummaryView.SummaryRow> byCategory = new TreeMap<>();
        Map<String, AssetSummaryView.SummaryRow> byDept = new LinkedHashMap<>();
        for (FinAsset asset : assets) {
            BigDecimal o = nullToZero(asset.getOriginalValue());
            BigDecimal a = nullToZero(asset.getAccumulatedDepreciation());
            BigDecimal n = nullToZero(asset.getNetBookValue());
            original = original.add(o);
            accumulated = accumulated.add(a);
            net = net.add(n);
            accumulate(byCategory, asset.getAssetCategory(), asset.getAssetCategory(), o, a, n);
            String deptKey = StringUtils.hasText(asset.getDeptName()) ? asset.getDeptName() : "未分配部门";
            accumulate(byDept, deptKey, deptKey, o, a, n);
        }
        view.setTotalOriginalValue(scale(original));
        view.setTotalAccumulated(scale(accumulated));
        view.setTotalNetBookValue(scale(net));
        view.setByCategory(new ArrayList<>(byCategory.values()));
        view.setByDept(new ArrayList<>(byDept.values()));
        return view;
    }

    // ---------------------------------------------------------------- 内部

    private void accumulate(Map<String, AssetSummaryView.SummaryRow> target, String key, String name,
                            BigDecimal original, BigDecimal accumulated, BigDecimal net) {
        AssetSummaryView.SummaryRow row = target.computeIfAbsent(key, k -> {
            AssetSummaryView.SummaryRow r = new AssetSummaryView.SummaryRow();
            r.setKey(k);
            r.setName(name);
            r.setCount(0);
            r.setOriginalValue(BigDecimal.ZERO);
            r.setAccumulated(BigDecimal.ZERO);
            r.setNetBookValue(BigDecimal.ZERO);
            return r;
        });
        row.setCount(row.getCount() + 1);
        row.setOriginalValue(scale(row.getOriginalValue().add(original)));
        row.setAccumulated(scale(row.getAccumulated().add(accumulated)));
        row.setNetBookValue(scale(row.getNetBookValue().add(net)));
    }

    private FinAsset requireAsset(Long id) {
        FinAsset asset = assetMapper.selectById(id);
        if (asset == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "资产卡片不存在");
        }
        return asset;
    }

    private void validate(AssetRequest req) {
        if (req == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "请求参数不能为空");
        }
        if (!StringUtils.hasText(req.getAssetName())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "资产名称不能为空");
        }
        if (!StringUtils.hasText(req.getAssetCategory()) || !CATEGORIES.contains(req.getAssetCategory())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "资产类别非法，可选：" + String.join(" / ", CATEGORIES));
        }
        if (StringUtils.hasText(req.getAcquireType()) && !ACQUIRE_TYPES.contains(req.getAcquireType())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "取得方式非法，可选：" + String.join(" / ", ACQUIRE_TYPES));
        }
        if (req.getAcquireDate() == null) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "取得日期不能为空");
        }
        if (req.getOriginalValue() == null || req.getOriginalValue().signum() <= 0) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "原值必须大于 0");
        }
        if (req.getUsefulLifeMonths() == null || req.getUsefulLifeMonths() <= 0 || req.getUsefulLifeMonths() > 600) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "使用月数必须在 1~600 之间（最长 50 年）");
        }
        if (req.getResidualRate() != null
                && (req.getResidualRate().signum() < 0 || req.getResidualRate().compareTo(MAX_RESIDUAL_RATE) > 0)) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "残值率必须在 0~1 之间（如 0.05 表示 5%）");
        }
    }

    private void applyRequest(FinAsset asset, AssetRequest req) {
        asset.setAssetName(req.getAssetName());
        asset.setAssetCategory(req.getAssetCategory());
        asset.setSpec(req.getSpec());
        asset.setDeptId(req.getDeptId());
        asset.setDeptName(req.getDeptName());
        asset.setLocation(req.getLocation());
        asset.setAcquireType(StringUtils.hasText(req.getAcquireType()) ? req.getAcquireType() : "PURCHASE");
        asset.setAcquireDate(req.getAcquireDate());
        asset.setOriginalValue(scale(req.getOriginalValue()));
        asset.setResidualRate(req.getResidualRate() == null ? new BigDecimal("0.05") : req.getResidualRate());
        asset.setUsefulLifeMonths(req.getUsefulLifeMonths());
        asset.setSupplierId(req.getSupplierId());
        asset.setSupplierName(req.getSupplierName());
        asset.setExternalNo(req.getExternalNo());
        asset.setRemark(req.getRemark());
    }

    /** 列表批量回填已提月数 / 剩余月数，一次查询不做 N+1 */
    private void fillMonthCounts(List<FinAsset> assets) {
        if (assets.isEmpty()) {
            return;
        }
        Set<Long> ids = assets.stream().map(FinAsset::getId).collect(Collectors.toSet());
        Map<Long, Long> counts = depreciationMapper.selectList(
                        new LambdaQueryWrapper<FinAssetDepreciation>()
                                .select(FinAssetDepreciation::getAssetId)
                                .in(FinAssetDepreciation::getAssetId, ids))
                .stream()
                .collect(Collectors.groupingBy(FinAssetDepreciation::getAssetId, Collectors.counting()));
        for (FinAsset asset : assets) {
            int done = counts.getOrDefault(asset.getId(), 0L).intValue();
            asset.setDepreciatedMonths(done);
            asset.setRemainingMonths(remainingMonths(asset, done));
        }
    }

    private Integer remainingMonths(FinAsset asset, int doneMonths) {
        int life = asset.getUsefulLifeMonths() == null ? 0 : asset.getUsefulLifeMonths();
        return Math.max(life - doneMonths, 0);
    }

    /**
     * 报废时还有多少个月没提。
     * <p>含处置当月（"当月减少的固定资产当月仍计提折旧"）：2 月报废而 2 月没提，就该提示 1 个月。
     * 这里只提示不拦截——不追补是设计 C6 的决定，强制补提会让「急着报废」的人卡住。
     */
    private int pendingDepreciationMonths(FinAsset asset) {
        if (asset.getInServiceDate() == null) {
            return 0;
        }
        String startPeriod = asset.getInServiceDate().format(PERIOD_FMT);
        String endPeriod = (asset.getDisposalDate() == null ? LocalDate.now() : asset.getDisposalDate())
                .format(PERIOD_FMT);
        Set<String> done = depreciationMapper.selectList(new LambdaQueryWrapper<FinAssetDepreciation>()
                        .eq(FinAssetDepreciation::getAssetId, asset.getId()))
                .stream().map(FinAssetDepreciation::getPeriod).collect(Collectors.toSet());
        int missing = 0;
        String cursor = startPeriod;
        while (cursor.compareTo(endPeriod) <= 0) {
            if (!done.contains(cursor)) {
                missing++;
            }
            cursor = YearMonth.parse(cursor).plusMonths(1).format(PERIOD_FMT);
        }
        return missing;
    }

    /** 最近一个已计提期间（用于「只能反最近一期」守卫） */
    private String latestPeriod() {
        List<FinAssetDepreciation> rows = depreciationMapper.selectList(
                new LambdaQueryWrapper<FinAssetDepreciation>()
                        .select(FinAssetDepreciation::getPeriod)
                        .orderByDesc(FinAssetDepreciation::getPeriod)
                        .last("LIMIT 1"));
        return rows.isEmpty() ? null : rows.get(0).getPeriod();
    }

    /** 期间 → biz_id（yyyyMM 整数，如 202612）。为什么不用 fin_period.id 见 C4 */
    private long periodToBizId(String period) {
        return Long.parseLong(period.replace("-", ""));
    }

    private YearMonth requirePeriodFormat(String period) {
        if (!StringUtils.hasText(period) || !period.matches("\\d{4}-\\d{2}")) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间格式必须是 yyyy-MM，如 2026-11");
        }
        try {
            return YearMonth.parse(period);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "期间非法：" + period);
        }
    }

    /** 单据号 FA+yyyyMMdd+3 位；max 查询包含已逻辑删除的行（AGENTS.md 坑 17） */
    private String generateDocNo() {
        String prefix = "FA" + LocalDate.now().format(DOC_DATE_FMT) + "-";
        String maxDocNo = assetMapper.selectMaxDocNoIncludeDeleted(prefix);
        int seq = 1;
        if (maxDocNo != null) {
            try {
                seq = Integer.parseInt(maxDocNo.substring(prefix.length())) + 1;
            } catch (NumberFormatException ignored) {
                // 编号异常时从 1 重新开始，唯一索引会兜住真正的冲突
            }
        }
        return prefix + String.format("%03d", seq);
    }

    private VoucherPostRequest.Line line(String summary, String subjectCode, BigDecimal debit, BigDecimal credit) {
        VoucherPostRequest.Line l = new VoucherPostRequest.Line();
        l.setSummary(summary);
        l.setSubjectCode(subjectCode);
        l.setDebitAmount(debit);
        l.setCreditAmount(credit);
        return l;
    }

    private BigDecimal scale(BigDecimal value) {
        return (value == null ? BigDecimal.ZERO : value).setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal nullToZero(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
