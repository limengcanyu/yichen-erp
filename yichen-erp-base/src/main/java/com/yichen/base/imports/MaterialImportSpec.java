package com.yichen.base.imports;

import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.service.MaterialService;
import com.yichen.base.service.SupplierService;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 物料导入声明（M93 设计 §5.1，M117 起 17 列 / 2 列必填）。
 *
 * <p>列名与页面表头<b>同词</b>（坑 178 的推广）：用户从页面抄到表格里不会对不上。
 */
@Component
public class MaterialImportSpec implements ImportSpec<BaseMaterial> {

    /** 追踪方式：中文别名 → 代码值（用户从页面抄词，页面显示「按批次」而库里是 {@code LOT}） */
    private static final Map<String, String> TRACKING = new LinkedHashMap<>();

    static {
        TRACKING.put("不追踪", "NONE");
        TRACKING.put("按批次", "LOT");
        TRACKING.put("按序列号", "SERIAL");
    }

    private static final List<ImportColumn> COLUMNS = List.of(
            ImportColumn.text("物料编码", true, "租户内唯一，最长 64 字符", "M-001"),
            ImportColumn.text("物料名称", true, "最长 128 字符", "六角螺栓 M8x30"),
            ImportColumn.text("分类", false, "最长 64 字符", "标准件"),
            ImportColumn.text("规格型号", false, "最长 128 字符", "M8x30 不锈钢"),
            ImportColumn.text("单位", false, "最长 32 字符", "个"),
            ImportColumn.money("采购价", "≥0，最多 4 位小数；空 = 0", "1.2500"),
            ImportColumn.money("销售价", "≥0，最多 4 位小数；空 = 0", "2.0000"),
            ImportColumn.money("安全库存", "≥0；空 = 0", "100"),
            ImportColumn.integer("采购提前期", "0~3650 天；空 = 0", "7"),
            ImportColumn.money("最小起订量", "≥0；空 = 0（不设下限）", "500"),
            ImportColumn.money("整箱倍数", "≥0；空 = 0（不取整）", "100"),
            ImportColumn.integer("保质期", "0~36500 天；空 = 不按效期管控", "365"),
            ImportColumn.text("追踪方式", false, "不追踪 / 按批次 / 按序列号；空 = 不追踪", "按批次"),
            ImportColumn.money("最小生产量", "≥0；空 = 0（不设下限）", "20"),
            ImportColumn.money("生产舍入倍数", "≥0；空 = 0（不取整）", "10"),
            ImportColumn.text("默认供应商编码", false, "供应商编码，必须已存在于系统", "S-001"),
            ImportColumn.text("备注", false, "最长 500 字符", ""));

    private final MaterialService materialService;
    private final SupplierService supplierService;

    public MaterialImportSpec(MaterialService materialService, SupplierService supplierService) {
        this.materialService = materialService;
        this.supplierService = supplierService;
    }

    @Override
    public String name() {
        return "物料";
    }

    @Override
    public String codeHeader() {
        return "物料编码";
    }

    @Override
    public List<ImportColumn> columns() {
        return COLUMNS;
    }

    @Override
    public ImportContext prefetch(List<ImportRow> rows) {
        Set<String> codes = new LinkedHashSet<>();
        for (ImportRow row : rows) {
            String code = row.get("默认供应商编码");
            if (code != null) {
                codes.add(code);
            }
        }
        if (codes.isEmpty()) {
            return new MaterialContext(Map.of());
        }
        return new MaterialContext(supplierService.idsByCodes(codes));
    }

    @Override
    public BaseMaterial map(ImportRow row, ImportContext ctx) {
        BaseMaterial m = new BaseMaterial();
        m.setCode(row.get("物料编码"));
        m.setName(row.get("物料名称"));
        m.setCategory(row.get("分类"));
        m.setSpec(row.get("规格型号"));
        m.setUnit(row.get("单位"));
        m.setPurchasePrice(ImportChecks.orZero(row.decimal("采购价", 4)));
        m.setSalePrice(ImportChecks.orZero(row.decimal("销售价", 4)));
        m.setSafetyStock(ImportChecks.orZero(row.decimal("安全库存", 4)));
        m.setMinOrderQty(ImportChecks.orZero(row.decimal("最小起订量", 4)));
        m.setOrderMultiple(ImportChecks.orZero(row.decimal("整箱倍数", 4)));
        m.setMinProductionQty(ImportChecks.orZero(row.decimal("最小生产量", 4)));
        m.setProductionRounding(ImportChecks.orZero(row.decimal("生产舍入倍数", 4)));
        Integer lead = row.integer("采购提前期");
        m.setLeadTimeDays(lead == null ? 0 : lead);
        m.setShelfLifeDays(row.integer("保质期"));
        m.setTracking(row.enumValue("追踪方式", TRACKING, "NONE"));

        String supplierCode = row.get("默认供应商编码");
        if (supplierCode != null) {
            Long supplierId = ((MaterialContext) ctx).supplierIdByCode().get(supplierCode);
            if (supplierId == null) {
                throw RowError.of(row, "默认供应商编码", "供应商编码「" + supplierCode + "」不存在");
            }
            m.setDefaultSupplierId(supplierId);
        }
        m.setRemark(row.get("备注"));
        m.setStatus("ENABLED");
        return m;
    }

    @Override
    public List<String> checkFields(BaseMaterial m) {
        List<String> issues = new ArrayList<>(materialService.checkFields(m));
        ImportChecks.length(issues, "物料编码", m.getCode(), 64);
        ImportChecks.length(issues, "物料名称", m.getName(), 128);
        ImportChecks.length(issues, "分类", m.getCategory(), 64);
        ImportChecks.length(issues, "规格型号", m.getSpec(), 128);
        ImportChecks.length(issues, "单位", m.getUnit(), 32);
        ImportChecks.length(issues, "备注", m.getRemark(), 500);
        ImportChecks.nonNegative(issues, "采购价", m.getPurchasePrice());
        ImportChecks.nonNegative(issues, "销售价", m.getSalePrice());
        ImportChecks.nonNegative(issues, "安全库存", m.getSafetyStock());
        ImportChecks.nonNegative(issues, "最小起订量", m.getMinOrderQty());
        ImportChecks.nonNegative(issues, "整箱倍数", m.getOrderMultiple());
        ImportChecks.nonNegative(issues, "最小生产量", m.getMinProductionQty());
        ImportChecks.nonNegative(issues, "生产舍入倍数", m.getProductionRounding());
        ImportChecks.range(issues, "采购提前期", m.getLeadTimeDays(), 0, 3650);
        ImportChecks.range(issues, "保质期", m.getShelfLifeDays(), 0, 36500);
        return issues;
    }

    @Override
    public void insert(BaseMaterial entity) {
        materialService.insertAfterBatchCheck(entity);
    }

    @Override
    public Set<String> existingCodes(Collection<String> codes) {
        return materialService.existingCodes(codes);
    }

    /** 预取结果：默认供应商编码 → id */
    public record MaterialContext(Map<String, Long> supplierIdByCode) implements ImportContext {
    }
}
