package com.yichen.inventory.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.entity.BaseWarehouse;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.base.mapper.BaseWarehouseMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import com.yichen.common.spi.CostAdjustVoucherPort;
import com.yichen.framework.config.TenantContext;
import com.yichen.inventory.dto.LedgerReconcileLineView;
import com.yichen.inventory.dto.LedgerReconcileView;
import com.yichen.inventory.entity.InvLedgerReconcile;
import com.yichen.inventory.entity.InvLedgerReconcileLine;
import com.yichen.inventory.entity.InvStock;
import com.yichen.inventory.mapper.InvLedgerReconcileLineMapper;
import com.yichen.inventory.mapper.InvLedgerReconcileMapper;
import com.yichen.inventory.mapper.InvStockMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 库存台账核对与修复（M88，设计见 {@code docs/stock-ledger-reconcile-design.md}）。
 *
 * <p><b>它要解决什么</b>：真机三本账（台账 {@code inv_stock} / 流水回放 {@code inv_transaction} /
 * 总账 1405）互不相等，且差异没有单一原因，系统里没有一处能说清「哪一行、差多少、为什么」。
 * 本服务给出逐行差异清单，并按清单纠正台账。
 *
 * <p><b>它刻意不做什么</b>（设计 §0 / D7 / D16）：
 * <ul>
 *   <li><b>不出凭证、不动 1405、不改流水</b>：凭证的唯一来源是流水（记账类流水每一笔都已记账），
 *       {@code inv_stock} 只是它的物化缓存。给「从未记账的台账差额」补一笔凭证，
 *       会让同一笔业务在总账里记两遍（v1 方案就栽在这里）。</li>
 *   <li><b>不修「回放 vs 总账」的差</b>：那是「有流水没记账」，属 M56 记账范围自检与 M41/M42 补账的领域，
 *       只并列展示。</li>
 *   <li><b>三类只报告不修</b>：{@code STATUS_MISMATCH}（状态错位）、{@code ORPHAN_STOCK}（台账有行零流水）、
 *       {@code MISSING_STOCK}（流水有台账无行）——「该不该动」是业务判断，系统只负责准确报告。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LedgerReconcileService {

    /** 判定「相等」的容差：按界面显示精度取 1 分钱（AGENTS 坑 42） */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    /** 单次核对的明细上限（D14）：超了要求按仓库/物料缩小范围，别指望全库一键 */
    private static final int MAX_LINES = 500;

    private static final String T_QTY = "QTY_ONLY";
    private static final String T_AMOUNT = "AMOUNT_ONLY";
    private static final String T_STATUS = "STATUS_MISMATCH";
    private static final String T_ORPHAN = "ORPHAN_STOCK";
    private static final String T_MISSING = "MISSING_STOCK";

    private static final String S_PREVIEW = "PREVIEW";
    private static final String S_APPLIED = "APPLIED";
    private static final String S_REVERSED = "REVERSED";
    private static final String L_PENDING = "PENDING";
    private static final String L_FIXED = "FIXED";
    private static final String L_SKIPPED = "SKIPPED";

    /** 存货科目组：M53 起存货是一组科目，只认 1405 会让 1403 静默漏掉（坑 66） */
    private static final List<String> STOCK_SUBJECTS = List.of("1405", "1403");

    private static final DateTimeFormatter DOC_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    private final InvLedgerReconcileMapper reconcileMapper;
    private final InvLedgerReconcileLineMapper lineMapper;
    private final InvStockMapper stockMapper;
    private final BaseMaterialMapper materialMapper;
    private final BaseWarehouseMapper warehouseMapper;
    private final ObjectProvider<CostAdjustVoucherPort> voucherPortProvider;

    // ------------------------------------------------------------------ 对外入口

    /** 生成核对单：落一份 {@code PREVIEW} 头 + 明细行，返回三个合计与差异清单（D12 预演落盘）。 */
    @Transactional(rollbackFor = Exception.class)
    public LedgerReconcileView preview() {
        LocalDateTime asOf = LocalDateTime.now().withNano(0);
        Scan scan = scan();
        if (scan.lines().size() > MAX_LINES) {
            throw new BusinessException(ErrorCode.PARAM_ERROR,
                    "差异行 " + scan.lines().size() + " 行超过单次上限 " + MAX_LINES
                            + " 行，请按仓库或物料缩小范围后再核对");
        }

        Gl gl = glAmount();
        InvLedgerReconcile head = new InvLedgerReconcile();
        head.setStatus(S_PREVIEW);
        head.setAsOf(asOf);
        head.setDocNo(generateDocNo(asOf));
        head.setTotalStockAmount(scale(scan.totalStock()));
        head.setTotalReplayAmount(scale(scan.totalReplay()));
        head.setTotalGlAmount(scale(gl.amount()));
        head.setDiffStockReplay(scale(scan.totalStock().subtract(scan.totalReplay())));
        head.setDiffReplayGl(scale(scan.totalReplay().subtract(gl.amount())));
        head.setDiffStockGl(scale(scan.totalStock().subtract(gl.amount())));
        head.setLineCount(scan.lines().size());
        head.setFixableCount((int) scan.lines().stream().filter(l -> Boolean.TRUE.equals(l.getFixable())).count());
        head.setUnfixableCount(head.getLineCount() - head.getFixableCount());
        if (!gl.available()) {
            head.setRemark("财务模块未启用：总账金额按 0 展示，「回放 vs 总账」的差异本单不参与判断");
        }
        reconcileMapper.insert(head);

        int no = 1;
        for (InvLedgerReconcileLine line : scan.lines()) {
            line.setReconcileId(head.getId());
            line.setDocNo(head.getDocNo());
            line.setLineNo(no++);
            lineMapper.insert(line);
        }
        log.info("台账核对 {} 生成：台账 {} / 回放 {} / 总账 {}，差异行 {}（可修 {}）", head.getDocNo(),
                head.getTotalStockAmount(), head.getTotalReplayAmount(), head.getTotalGlAmount(),
                head.getLineCount(), head.getFixableCount());
        return toView(head, scan.lines(), gl.available(), scan);
    }

    /** 查核对单（刷新页面仍能看到同一份清单）。 */
    public LedgerReconcileView view(Long reconcileId) {
        InvLedgerReconcile head = requireHead(reconcileId);
        List<InvLedgerReconcileLine> lines = linesOf(reconcileId);
        boolean glAvailable = glAmount().available();
        Scan now = scan();
        return toView(head, lines, glAvailable, now);
    }

    /** 最近一次已纠正的单（首屏显示「上次纠正于 X 时」）；没有则返回空壳。 */
    public LedgerReconcileView latest() {
        InvLedgerReconcile head = reconcileMapper.selectOne(new LambdaQueryWrapper<InvLedgerReconcile>()
                .eq(InvLedgerReconcile::getStatus, S_APPLIED)
                .orderByDesc(InvLedgerReconcile::getCreatedTime)
                .last("LIMIT 1"));
        if (head == null) {
            LedgerReconcileView empty = new LedgerReconcileView();
            empty.setStatus(S_PREVIEW);
            Scan now = scan();
            empty.setTotalStockAmount(scale(now.totalStock()));
            empty.setTotalReplayAmount(scale(now.totalReplay()));
            empty.setDiffStockReplay(scale(now.totalStock().subtract(now.totalReplay())));
            empty.setAfterDiffStockReplay(empty.getDiffStockReplay());
            empty.setAfterLineCount(now.lines().size());
            empty.setLines(new ArrayList<>());
            return empty;
        }
        return view(head.getId());
    }

    /**
     * 执行纠正：只改 {@code inv_stock}，不出凭证（D7）。
     *
     * @param lineIds 为空 = 该单所有可修行
     */
    @Transactional(rollbackFor = Exception.class)
    public LedgerReconcileView apply(Long reconcileId, List<Long> lineIds) {
        InvLedgerReconcile head = requireHead(reconcileId);
        if (!S_PREVIEW.equals(head.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "核对单 " + head.getDocNo() + " 状态为 " + head.getStatus() + "，只有 PREVIEW 可以纠正");
        }
        List<InvLedgerReconcileLine> all = linesOf(reconcileId);
        Set<Long> picked = lineIds == null || lineIds.isEmpty() ? null : new HashSet<>(lineIds);

        List<InvLedgerReconcileLine> selected = all.stream()
                .filter(l -> Boolean.TRUE.equals(l.getFixable()))
                .filter(l -> picked == null || picked.contains(l.getId()))
                .collect(Collectors.toList());
        if (selected.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "没有可纠正的行（不可修行不会被处理）");
        }
        requireGroupComplete(all, selected);

        // 同一批次内先改量、再改价：AMOUNT_ONLY 的单价要按修完后的总量算（D6）
        selected.sort(Comparator.comparing((InvLedgerReconcileLine l) -> T_QTY.equals(l.getDiffType()) ? 0 : 1)
                .thenComparing(InvLedgerReconcileLine::getLineNo));

        // 同一批次可能有两行（量差 + 金额差）：乐观校验只对「本批次第一次出现」做一次，
        // 否则第二行会看到第一行刚写过的 updated_time，永远报「核对之后已被改动」。
        Set<Key> checked = new HashSet<>();
        for (InvLedgerReconcileLine line : selected) {
            fixOne(line, checked);
        }
        verifyAfter(selected);

        head.setStatus(S_APPLIED);
        head.setRemark(trimRemark(head.getRemark(), "已纠正 " + selected.size() + " 行"));
        requireUpdated(reconcileMapper.updateById(head), "核对单");
        log.info("台账核对 {} 已纠正 {} 行", head.getDocNo(), selected.size());
        return view(reconcileId);
    }

    /** 反做：按行把纠正前的值写回（D14）。 */
    @Transactional(rollbackFor = Exception.class)
    public LedgerReconcileView rollback(Long reconcileId) {
        InvLedgerReconcile head = requireHead(reconcileId);
        if (!S_APPLIED.equals(head.getStatus())) {
            throw new BusinessException(ErrorCode.INVALID_DOC_STATUS,
                    "核对单 " + head.getDocNo() + " 状态为 " + head.getStatus() + "，只有 APPLIED 可以反做");
        }
        List<InvLedgerReconcileLine> fixed = linesOf(reconcileId).stream()
                .filter(l -> L_FIXED.equals(l.getStatus()))
                .sorted(Comparator.comparing(InvLedgerReconcileLine::getLineNo))
                .collect(Collectors.toList());
        // 必须按「批次组」恢复，不能逐行：量差与金额差是同一台账行的两行，逐行恢复第二行时
        // 台账已经不是它记录的 from 值（第一行已把它改回原值），校验必然失败（真机 BOTH 组会整单反做不了）。
        Map<Key, List<InvLedgerReconcileLine>> groups = fixed.stream()
                .collect(Collectors.groupingBy(
                        l -> new Key(l.getMaterialId(), l.getWarehouseId(), l.getBatchNo()),
                        LinkedHashMap::new, Collectors.toList()));
        for (Map.Entry<Key, List<InvLedgerReconcileLine>> e : groups.entrySet()) {
            restoreGroup(e.getKey(), e.getValue());
        }
        head.setStatus(S_REVERSED);
        head.setRemark(trimRemark(head.getRemark(), "已反做 " + fixed.size() + " 行"));
        requireUpdated(reconcileMapper.updateById(head), "核对单");
        log.info("台账核对 {} 已反做 {} 行（{} 个批次）", head.getDocNo(), fixed.size(), groups.size());
        return view(reconcileId);
    }

    // ------------------------------------------------------------------ 比对与分类

    /** 一次全库比对（不落库）。 */
    private Scan scan() {
        Map<Key, InvLedgerReconcileMapper.StockRow> stocks = indexStock();
        Map<Key, InvLedgerReconcileMapper.ReplayRow> replays = new HashMap<>();
        for (InvLedgerReconcileMapper.ReplayRow row : reconcileMapper.selectReplayRows()) {
            replays.put(new Key(row.getMaterialId(), row.getWarehouseId(), nzBatch(row.getBatchNo())), row);
        }

        Set<Key> keys = new LinkedHashSet<>(stocks.keySet());
        keys.addAll(replays.keySet());

        BigDecimal totalStock = BigDecimal.ZERO;
        BigDecimal totalReplay = BigDecimal.ZERO;
        List<InvLedgerReconcileLine> lines = new ArrayList<>();
        for (Key key : keys) {
            InvLedgerReconcileMapper.StockRow s = stocks.get(key);
            InvLedgerReconcileMapper.ReplayRow r = replays.get(key);
            totalStock = totalStock.add(stockAmountOf(s));
            totalReplay = totalReplay.add(r == null ? BigDecimal.ZERO : nz(r.getAmount()));
            classify(key, s, r, lines);
        }
        fillNames(lines);
        return new Scan(totalStock, totalReplay, lines);
    }

    private Map<Key, InvLedgerReconcileMapper.StockRow> indexStock() {
        Map<Key, InvLedgerReconcileMapper.StockRow> map = new LinkedHashMap<>();
        for (InvLedgerReconcileMapper.StockRow row : reconcileMapper.selectStockRows()) {
            Key key = new Key(row.getMaterialId(), row.getWarehouseId(), nzBatch(row.getBatchNo()));
            InvLedgerReconcileMapper.StockRow exists = map.putIfAbsent(key, row);
            if (exists != null) {
                // 台账行键本应唯一（uk_inv_stock）。真出现重复是数据完整性故障，
                // 不能靠核对把它糊过去——合并会掩盖「到底哪一行才是真的」。
                throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                        "物料 " + key.materialId() + " 在仓库 " + key.warehouseId() + " 批次 " + key.batchNo()
                                + " 存在多条台账行，请先人工合并后再核对");
            }
        }
        return map;
    }

    /**
     * 分类（D5 / D5b 优先级：MISSING → ORPHAN → STATUS_MISMATCH → BOTH → QTY_ONLY / AMOUNT_ONLY）。
     *
     * <p>{@code STATUS_MISMATCH} 必须优先于 {@code BOTH}：状态错位时「改 quantity」本身就没意义
     * （该改的是 blocked_qty 或补状态转移流水），归到可修行会被误改。
     */
    private void classify(Key key, InvLedgerReconcileMapper.StockRow s,
                          InvLedgerReconcileMapper.ReplayRow r, List<InvLedgerReconcileLine> out) {
        BigDecimal sQty = s == null ? BigDecimal.ZERO : nz(s.getQuantity());
        BigDecimal sQc = s == null ? BigDecimal.ZERO : nz(s.getQcQty());
        BigDecimal sBl = s == null ? BigDecimal.ZERO : nz(s.getBlockedQty());
        BigDecimal sTotal = sQty.add(sQc).add(sBl);
        BigDecimal sPrice = s == null ? BigDecimal.ZERO : nz(s.getCostPrice());
        BigDecimal sAmount = scale(sTotal.multiply(sPrice));

        BigDecimal rUn = r == null ? BigDecimal.ZERO : nz(r.getUnQty());
        BigDecimal rQc = r == null ? BigDecimal.ZERO : nz(r.getQcQty());
        BigDecimal rBl = r == null ? BigDecimal.ZERO : nz(r.getBlockedQty());
        BigDecimal rTotal = r == null ? BigDecimal.ZERO : nz(r.getTotalQty());
        BigDecimal rAmount = r == null ? BigDecimal.ZERO : nz(r.getAmount());
        int txCount = r == null || r.getTxCount() == null ? 0 : r.getTxCount();

        BigDecimal qtyDiff = sTotal.subtract(rTotal);
        BigDecimal amountDiff = rAmount.subtract(sAmount);

        Nums nums = new Nums(sQty, sQc, sBl, rUn, rQc, rBl, sPrice, sAmount, rAmount,
                qtyDiff, amountDiff, s == null ? BigDecimal.ZERO : nz(s.getLockedQty()),
                s == null ? null : s.getUpdatedTime());

        if (s == null) {
            InvLedgerReconcileLine line = draft(key, nums);
            line.setDiffType(T_MISSING);
            line.setFixable(false);
            line.setRemark("流水有 " + txCount + " 笔、净额 " + scale(rTotal) + "、金额 " + scale(rAmount)
                    + "，台账无行——补行要凭空定数量与单价，须人工核查业务事实");
            out.add(line);
            return;
        }
        if (txCount == 0) {
            InvLedgerReconcileLine line = draft(key, nums);
            line.setDiffType(T_ORPHAN);
            line.setFixable(false);
            line.setRemark("台账有 " + scale(sTotal) + " 件、金额 " + sAmount
                    + "，同键流水一条都没有——清掉它要走 M42 手工库存修正（有单据有凭证）");
            out.add(line);
            return;
        }
        // STATUS_MISMATCH 的定义是「总量对得上、分状态对不上」：总量都不等时那是数量差（走 QTY_ONLY），
        // 若拿「任一状态不等」当条件，任何数量差都会被误判成状态错位而变成不可修（第一版就是这么错的）。
        if (!differs(sTotal, rTotal) && (differs(sQty, rUn) || differs(sQc, rQc) || differs(sBl, rBl))) {
            InvLedgerReconcileLine line = draft(key, nums);
            line.setDiffType(T_STATUS);
            line.setFixable(false);
            line.setRemark("分状态不一致（台账/回放）：可发 " + scale(sQty) + "/" + scale(rUn)
                    + "、质检 " + scale(sQc) + "/" + scale(rQc) + "、冻结 " + scale(sBl) + "/" + scale(rBl)
                    + "——要补状态转移流水，直接改 quantity 会掩盖问题");
            out.add(line);
            return;
        }

        boolean qtyBad = differs(qtyDiff, BigDecimal.ZERO);
        boolean amountBad = differs(amountDiff, BigDecimal.ZERO);
        if (!qtyBad && !amountBad) {
            return;
        }
        if (qtyBad) {
            InvLedgerReconcileLine line = draft(key, nums);
            line.setDiffType(T_QTY);
            line.setNewQty(rUn);
            line.setNewPrice(sPrice);
            boolean ok = rUn.signum() >= 0 && rUn.compareTo(nums.locked()) >= 0;
            line.setFixable(ok);
            if (!ok) {
                line.setRemark(rUn.signum() < 0
                        ? "回放非限制数量为负，需人工核查流水"
                        : "改后数量 " + scale(rUn) + " 小于已锁定 " + scale(nums.locked())
                                + "，会让可发量变负，请先释放锁定");
            } else if (amountBad) {
                line.setRemark("该批次数量与金额都不符：先改数量，下一行按回放金额重算单价");
            }
            out.add(line);
        }
        if (amountBad) {
            InvLedgerReconcileLine line = draft(key, nums);
            line.setDiffType(T_AMOUNT);
            line.setNewQty(sQty);
            BigDecimal newPrice = rTotal.signum() > 0
                    ? rAmount.divide(rTotal, 4, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            line.setNewPrice(newPrice);
            boolean ok = rTotal.signum() > 0 && newPrice.signum() >= 0;
            line.setFixable(ok);
            if (!ok) {
                line.setRemark(rTotal.signum() == 0
                        ? "回放金额 " + scale(rAmount) + " 但数量为 0，先查该批次流水是否只有出库"
                        : "按回放金额重算的单价为负，先查该批次是否出库多于入库");
            }
            out.add(line);
        }
    }

    /**
     * 造一行「数字已填好」的明细：五个分类共用同一套数量/金额字段，
     * 这样页面无论哪类差异都能看到「台账多少、回放多少、差多少」。
     */
    private InvLedgerReconcileLine draft(Key key, Nums n) {
        InvLedgerReconcileLine line = new InvLedgerReconcileLine();
        line.setMaterialId(key.materialId());
        line.setWarehouseId(key.warehouseId());
        line.setBatchNo(key.batchNo());
        line.setStockQty(n.sQty());
        line.setStockQcQty(n.sQc());
        line.setStockBlockedQty(n.sBl());
        line.setReplayQty(n.rUn());
        line.setReplayQcQty(n.rQc());
        line.setReplayBlockedQty(n.rBl());
        line.setQtyDiff(n.qtyDiff());
        line.setStockPrice(n.sPrice());
        line.setStockAmount(n.sAmount());
        line.setReplayAmount(n.rAmount());
        line.setAmountDiff(n.amountDiff());
        line.setOldQty(n.sQty());
        line.setOldPrice(n.sPrice());
        line.setStockUpdatedTime(n.updatedTime());
        line.setStatus(L_PENDING);
        return line;
    }

    // ------------------------------------------------------------------ 执行与复算

    private void fixOne(InvLedgerReconcileLine line, Set<Key> checked) {
        // 先按核对单里记录的 stock_updated_time 定位那一行（D13 乐观校验）
        InvLedgerReconcileLine fresh = lineMapper.selectById(line.getId());
        if (fresh == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "核对行已不存在，请重新核对");
        }
        InvStock stock = stockOf(fresh.getMaterialId(), fresh.getWarehouseId(), fresh.getBatchNo());
        if (stock == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "台账行已不存在（物料 " + fresh.getMaterialId() + " 批次 " + fresh.getBatchNo() + "），请重新核对");
        }
        boolean firstOfGroup = checked.add(new Key(fresh.getMaterialId(), fresh.getWarehouseId(), fresh.getBatchNo()));
        if (firstOfGroup && fresh.getStockUpdatedTime() != null && stock.getUpdatedTime() != null
                && !fresh.getStockUpdatedTime().equals(stock.getUpdatedTime())) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "台账行（物料 " + fresh.getMaterialId() + " 批次 " + fresh.getBatchNo()
                            + "）在核对之后已被改动，请重新核对再纠正");
        }

        BigDecimal oldQty = nz(stock.getQuantity());
        BigDecimal oldPrice = nz(stock.getCostPrice());
        // 台账 UPDATE 总是写两列：「不改的那列」传当前值（correction 方法注释说明原因）
        boolean amountLine = T_AMOUNT.equals(fresh.getDiffType());
        BigDecimal newQty = amountLine ? oldQty : nz(fresh.getNewQty());
        BigDecimal newPrice = amountLine ? nz(fresh.getNewPrice()) : oldPrice;

        int rows = stockMapper.correctStock(stock.getId(), newQty, newPrice, stock.getUpdatedTime());
        requireUpdated(rows, "台账行（物料 " + fresh.getMaterialId() + " 批次 " + fresh.getBatchNo() + "）");

        fresh.setOldQty(oldQty);
        fresh.setOldPrice(oldPrice);
        fresh.setNewQty(newQty);
        fresh.setNewPrice(newPrice);
        fresh.setStatus(L_FIXED);
        requireUpdated(lineMapper.updateById(fresh), "核对行");
    }

    /**
     * 反做一个批次组：把台账写回纠正前的值，组内所有行置 {@code SKIPPED}（D14）。
     *
     * <p>组内各行记录的原值相同（都是核对那一刻的台账值），所以只恢复一次；
     * 校验用的「纠正后终值」取 lineNo 最大的那一行——{@code apply} 里先改量再改价，
     * 终值永远停在最后执行的那一行（金额行）。
     */
    private void restoreGroup(Key key, List<InvLedgerReconcileLine> group) {
        InvLedgerReconcileLine first = group.get(0);
        InvLedgerReconcileLine last = group.get(group.size() - 1);
        InvStock stock = stockOf(key.materialId(), key.warehouseId(), key.batchNo());
        if (stock == null) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "台账行已不存在（物料 " + key.materialId() + " 批次 " + key.batchNo() + "），无法反做");
        }
        BigDecimal toQty = nz(first.getOldQty());
        BigDecimal toPrice = nz(first.getOldPrice());
        int rows = stockMapper.restoreStock(stock.getId(), toQty, toPrice,
                nz(last.getNewQty()), nz(last.getNewPrice()));
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                    "台账行（物料 " + key.materialId() + " 批次 " + key.batchNo()
                            + "）在纠正之后又被改动过，无法反做");
        }
        for (InvLedgerReconcileLine line : group) {
            line.setStatus(L_SKIPPED);
            requireUpdated(lineMapper.updateById(line), "核对行");
        }
    }

    /**
     * 纠正后逐行复算（D15）：任一行没归零就整单回滚——修复动作必须能自证。
     *
     * <p>{@code QTY_ONLY} 比「quantity == 回放非限制量」；{@code AMOUNT_ONLY} 比
     * 「台账总量 × 单价 == 回放金额」。两者都不涉及流水与凭证，所以复算纯看台账。
     */
    private void verifyAfter(List<InvLedgerReconcileLine> fixed) {
        Map<Key, InvLedgerReconcileMapper.StockRow> stocks = indexStock();
        for (InvLedgerReconcileLine line : fixed) {
            Key key = new Key(line.getMaterialId(), line.getWarehouseId(), line.getBatchNo());
            InvLedgerReconcileMapper.StockRow s = stocks.get(key);
            if (s == null) {
                throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                        "纠正后台账行消失（物料 " + key.materialId() + " 批次 " + key.batchNo() + "）");
            }
            if (T_QTY.equals(line.getDiffType())) {
                if (differs(nz(s.getQuantity()), nz(line.getNewQty()))) {
                    throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                            "纠正后数量未归位：批次 " + key.batchNo() + " 台账 " + s.getQuantity()
                                    + "、应为 " + line.getNewQty() + "，请重新核对");
                }
            } else {
                BigDecimal total = nz(s.getQuantity()).add(nz(s.getQcQty())).add(nz(s.getBlockedQty()));
                BigDecimal amount = scale(total.multiply(nz(s.getCostPrice())));
                if (differs(amount, nz(line.getReplayAmount()))) {
                    throw new BusinessException(ErrorCode.SYSTEM_ERROR,
                            "纠正后金额未归位：批次 " + key.batchNo() + " 台账 " + amount
                                    + "、应为 " + line.getReplayAmount() + "，请重新核对");
                }
            }
        }
    }

    /**
     * 组内一致性（D6）：同一 (物料, 仓库, 批次) 若既是「量差」又是「金额差」，
     * 两者必须一起纠正——只改价不改量，单价会算在错的数量上，复算必然不过。
     */
    private void requireGroupComplete(List<InvLedgerReconcileLine> all, List<InvLedgerReconcileLine> selected) {
        Map<Key, List<InvLedgerReconcileLine>> groups = all.stream()
                .filter(l -> T_QTY.equals(l.getDiffType()) || T_AMOUNT.equals(l.getDiffType()))
                .collect(Collectors.groupingBy(l -> new Key(l.getMaterialId(), l.getWarehouseId(), l.getBatchNo())));
        Set<Long> pickedIds = selected.stream().map(InvLedgerReconcileLine::getId).collect(Collectors.toSet());
        for (Map.Entry<Key, List<InvLedgerReconcileLine>> e : groups.entrySet()) {
            boolean hasQty = e.getValue().stream().anyMatch(l -> T_QTY.equals(l.getDiffType()));
            boolean hasAmount = e.getValue().stream().anyMatch(l -> T_AMOUNT.equals(l.getDiffType()));
            if (!hasQty || !hasAmount) {
                continue;
            }
            boolean pickedQty = e.getValue().stream()
                    .anyMatch(l -> T_QTY.equals(l.getDiffType()) && pickedIds.contains(l.getId()));
            boolean pickedAmount = e.getValue().stream()
                    .anyMatch(l -> T_AMOUNT.equals(l.getDiffType()) && pickedIds.contains(l.getId()));
            if (pickedQty != pickedAmount) {
                throw new BusinessException(ErrorCode.PARAM_ERROR,
                        "批次 " + e.getKey().batchNo() + "（物料 " + e.getKey().materialId()
                                + "）数量与金额都不符，必须一起纠正：只改价不改量会把单价算在错的数量上");
            }
        }
    }

    // ------------------------------------------------------------------ 汇总与工具

    /**
     * 总账存货余额（1405 + 1403 借方净额）。
     *
     * <p>走 {@link CostAdjustVoucherPort}：inventory 不能直接读 {@code fin_*}（业务模块不互相依赖）。
     * 取不到（财务未启用）时按 0 计并在核对单备注说明——总账金额本组件只展示、不参与修复。
     */
    private Gl glAmount() {
        CostAdjustVoucherPort port = voucherPortProvider.getIfAvailable();
        if (port == null) {
            return new Gl(BigDecimal.ZERO, false);
        }
        LocalDate today = LocalDate.now();
        BigDecimal sum = BigDecimal.ZERO;
        boolean any = false;
        for (String subject : STOCK_SUBJECTS) {
            BigDecimal v = port.debitBalanceUntil(subject, today);
            if (v != null) {
                sum = sum.add(v);
                any = true;
            }
        }
        return new Gl(any ? sum : BigDecimal.ZERO, any);
    }

    private void fillNames(List<InvLedgerReconcileLine> lines) {
        if (lines.isEmpty()) {
            return;
        }
        Set<Long> materialIds = lines.stream().map(InvLedgerReconcileLine::getMaterialId).collect(Collectors.toSet());
        Set<Long> warehouseIds = lines.stream().map(InvLedgerReconcileLine::getWarehouseId).collect(Collectors.toSet());
        Map<Long, BaseMaterial> materials = materialMapper.selectBatchIds(materialIds).stream()
                .collect(Collectors.toMap(BaseMaterial::getId, Function.identity()));
        Map<Long, BaseWarehouse> warehouses = warehouseMapper.selectBatchIds(warehouseIds).stream()
                .collect(Collectors.toMap(BaseWarehouse::getId, Function.identity()));
        for (InvLedgerReconcileLine line : lines) {
            BaseMaterial m = materials.get(line.getMaterialId());
            if (m != null) {
                line.setMaterialCode(m.getCode());
                line.setMaterialName(m.getName());
            }
            BaseWarehouse w = warehouses.get(line.getWarehouseId());
            if (w != null) {
                line.setWarehouseName(w.getName());
            }
        }
    }

    private InvStock stockOf(Long materialId, Long warehouseId, String batchNo) {
        return stockMapper.selectOne(new LambdaQueryWrapper<InvStock>()
                .eq(InvStock::getMaterialId, materialId)
                .eq(InvStock::getWarehouseId, warehouseId)
                .eq(InvStock::getBatchNo, nzBatch(batchNo))
                .last("LIMIT 1"));
    }

    private InvLedgerReconcile requireHead(Long reconcileId) {
        InvLedgerReconcile head = reconcileMapper.selectById(reconcileId);
        if (head == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "核对单不存在：" + reconcileId);
        }
        return head;
    }

    private List<InvLedgerReconcileLine> linesOf(Long reconcileId) {
        return lineMapper.selectList(new LambdaQueryWrapper<InvLedgerReconcileLine>()
                .eq(InvLedgerReconcileLine::getReconcileId, reconcileId)
                .orderByAsc(InvLedgerReconcileLine::getLineNo));
    }

    private LedgerReconcileView toView(InvLedgerReconcile head, List<InvLedgerReconcileLine> lines,
                                       boolean glAvailable, Scan now) {
        LedgerReconcileView view = new LedgerReconcileView();
        view.setId(head.getId());
        view.setDocNo(head.getDocNo());
        view.setStatus(head.getStatus());
        view.setAsOf(head.getAsOf());
        view.setTotalStockAmount(head.getTotalStockAmount());
        view.setTotalReplayAmount(head.getTotalReplayAmount());
        view.setTotalGlAmount(head.getTotalGlAmount());
        view.setDiffStockReplay(head.getDiffStockReplay());
        view.setDiffReplayGl(head.getDiffReplayGl());
        view.setDiffStockGl(head.getDiffStockGl());
        view.setLineCount(head.getLineCount());
        view.setFixableCount(head.getFixableCount());
        view.setUnfixableCount(head.getUnfixableCount());
        view.setGlAvailable(glAvailable);
        view.setRemark(head.getRemark());
        view.setAfterDiffStockReplay(scale(now.totalStock().subtract(now.totalReplay())));
        view.setAfterLineCount(now.lines().size());
        if (lines != null) {
            lines.forEach(l -> view.getLines().add(toLineView(l)));
        }
        return view;
    }

    private LedgerReconcileLineView toLineView(InvLedgerReconcileLine l) {
        LedgerReconcileLineView v = new LedgerReconcileLineView();
        v.setId(l.getId());
        v.setLineNo(l.getLineNo());
        v.setMaterialId(l.getMaterialId());
        v.setMaterialCode(l.getMaterialCode());
        v.setMaterialName(l.getMaterialName());
        v.setWarehouseId(l.getWarehouseId());
        v.setWarehouseName(l.getWarehouseName());
        v.setBatchNo(l.getBatchNo());
        v.setStockQty(l.getStockQty());
        v.setStockQcQty(l.getStockQcQty());
        v.setStockBlockedQty(l.getStockBlockedQty());
        v.setReplayQty(l.getReplayQty());
        v.setReplayQcQty(l.getReplayQcQty());
        v.setReplayBlockedQty(l.getReplayBlockedQty());
        v.setQtyDiff(l.getQtyDiff());
        v.setStockPrice(l.getStockPrice());
        v.setStockAmount(l.getStockAmount());
        v.setReplayAmount(l.getReplayAmount());
        v.setAmountDiff(l.getAmountDiff());
        v.setDiffType(l.getDiffType());
        v.setFixable(l.getFixable());
        v.setStatus(l.getStatus());
        v.setOldQty(l.getOldQty());
        v.setNewQty(l.getNewQty());
        v.setOldPrice(l.getOldPrice());
        v.setNewPrice(l.getNewPrice());
        v.setRemark(l.getRemark());
        return v;
    }

    /** 核对单号 RC + yyyyMM + '-' + 3 位（含已删行取号，坑 17） */
    private String generateDocNo(LocalDateTime asOf) {
        String prefix = "RC" + asOf.format(DOC_FMT) + "-";
        Long tenantId = TenantContext.getTenantId() == null ? 1L : TenantContext.getTenantId();
        String max = reconcileMapper.selectMaxDocNoIncludeDeleted(tenantId, prefix + "%");
        if (max != null && max.length() > prefix.length()) {
            try {
                return prefix + String.format("%03d", Integer.parseInt(max.substring(prefix.length())) + 1);
            } catch (NumberFormatException ignored) {
                // 单号被人改过：退回 001，唯一索引兜住
            }
        }
        return prefix + "001";
    }

    /** 台账金额 = 台账总量 × 单价 */
    private static BigDecimal stockAmountOf(InvLedgerReconcileMapper.StockRow s) {
        if (s == null) {
            return BigDecimal.ZERO;
        }
        return scale(nz(s.getQuantity()).add(nz(s.getQcQty())).add(nz(s.getBlockedQty()))
                .multiply(nz(s.getCostPrice())));
    }

    private static boolean differs(BigDecimal a, BigDecimal b) {
        return nz(a).subtract(nz(b)).abs().compareTo(TOLERANCE) > 0;
    }

    private static String nzBatch(String batchNo) {
        return StringUtils.hasText(batchNo) ? batchNo.trim() : "DEFAULT";
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal scale(BigDecimal v) {
        return nz(v).setScale(4, RoundingMode.HALF_UP);
    }

    private static void requireUpdated(int rows, String what) {
        if (rows == 0) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, what + "已被他人修改，请刷新重试");
        }
    }

    private static String trimRemark(String origin, String add) {
        String merged = StringUtils.hasText(origin) ? origin + "；" + add : add;
        return merged.length() > 500 ? merged.substring(0, 500) : merged;
    }

    // ------------------------------------------------------------------ 内部结构

    /** (物料, 仓库, 归一化批次) —— 台账与流水两侧的 join 键（D1） */
    private record Key(Long materialId, Long warehouseId, String batchNo) {
    }

    /**
     * 一行差异的原始数字（五个分类共用）：台账三列、回放三列、单价金额、量与金额的差、锁定量、改前时间戳。
     * 打包成一个 record 是为了让 {@code classify} 只构造一次、{@code draft} 只读一次，
     * 避免「某类差异忘了填某个字段」——真机页面上一列空白就会被当成 bug。
     */
    private record Nums(BigDecimal sQty, BigDecimal sQc, BigDecimal sBl,
                        BigDecimal rUn, BigDecimal rQc, BigDecimal rBl,
                        BigDecimal sPrice, BigDecimal sAmount, BigDecimal rAmount,
                        BigDecimal qtyDiff, BigDecimal amountDiff, BigDecimal locked,
                        LocalDateTime updatedTime) {
    }

    /** 一次全库比对的内存结果：两侧合计 + 差异行 */
    private record Scan(BigDecimal totalStock, BigDecimal totalReplay, List<InvLedgerReconcileLine> lines) {
    }

    /** 总账存货余额 + 是否取到 */
    private record Gl(BigDecimal amount, boolean available) {
    }
}
