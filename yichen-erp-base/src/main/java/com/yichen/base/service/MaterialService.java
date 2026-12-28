package com.yichen.base.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yichen.base.entity.BaseMaterial;
import com.yichen.base.mapper.BaseMaterialMapper;
import com.yichen.common.BusinessException;
import com.yichen.common.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 物料主数据（M93 从 {@code BaseMaterialController} 下沉）。
 *
 * <p>为什么要下沉：M93 的 Excel 导入必须与手工新建走<b>同一套校验</b>。校验原先是 controller
 * 的私有方法，导入侧只能复制一份——那就会出现「页面拦得住、导入拦不住」的两套口径（坑 65 的教训）。
 *
 * <p>这里只放<b>业务校验</b>（编码/名称必填、租户内编码唯一）。长度、非负这类「文件合理性检查」
 * 留在导入侧（见 {@code MaterialImportSpec}）：页面靠控件兜着，改成后端硬拦会改动既有接口行为。
 */
@Service
@RequiredArgsConstructor
public class MaterialService {

    private final BaseMaterialMapper materialMapper;

    public IPage<BaseMaterial> page(long pageNum, long pageSize, String keyword, LocalDateTime updatedTimeAfter) {
        LambdaQueryWrapper<BaseMaterial> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(keyword)) {
            wrapper.and(w -> w.like(BaseMaterial::getCode, keyword)
                    .or().like(BaseMaterial::getName, keyword)
                    .or().like(BaseMaterial::getSpec, keyword));
        }
        // 增量同步：只取该时间之后有变更的数据，按更新时间升序返回
        if (updatedTimeAfter != null) {
            wrapper.ge(BaseMaterial::getUpdatedTime, updatedTimeAfter).orderByAsc(BaseMaterial::getUpdatedTime);
        } else {
            wrapper.orderByDesc(BaseMaterial::getCreatedTime);
        }
        return materialMapper.selectPage(new Page<>(pageNum, pageSize), wrapper);
    }

    public BaseMaterial create(BaseMaterial material) {
        throwIfInvalid(material);
        if (codeExists(material.getCode())) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, "物料编码已存在");
        }
        material.setId(null);
        material.setStatus("ENABLED");
        materialMapper.insert(material);
        return material;
    }

    /**
     * 导入用写入（M93）：内核已经批量查过重、也跑过 {@link #checkFields}，
     * 这里只补 create 里那两个「每条一次往返」的动作（{@code codeExists} 单查）之外的部分。
     *
     * <p>5000 行若走 {@link #create} 会多 5000 次 {@code SELECT}——因此单独留一个入口，
     * 但 {@code status=ENABLED} 的强制与手工新建保持一致（§5.5）。
     */
    public BaseMaterial insertAfterBatchCheck(BaseMaterial material) {
        material.setId(null);
        material.setStatus("ENABLED");
        materialMapper.insert(material);
        return material;
    }

    public void update(Long id, BaseMaterial material) {
        // M114：更新路径单独校验批量参数——不能整体走 checkFields，因为这里刚把 code 置空（第 80 行），
        // 会把「物料编码不能为空」误报出来。null 一律放过（老前端不带这两个字段，坑 61 家族）。
        List<String> errors = new ArrayList<>();
        checkLotParams(material, errors);
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, errors.get(0));
        }
        material.setId(id);
        material.setCode(null); // 编码不允许修改
        materialMapper.updateById(material);
    }

    public void delete(Long id) {
        materialMapper.deleteById(id);
    }

    /**
     * 字段级业务校验：返回全部问题，不抛异常。
     * <p>手工新建用 {@link #throwIfInvalid} 取第一条抛；导入侧收集全部一次给用户。
     */
    public List<String> checkFields(BaseMaterial material) {
        List<String> errors = new ArrayList<>();
        if (!StringUtils.hasText(material.getCode())) {
            errors.add("物料编码不能为空");
        }
        if (!StringUtils.hasText(material.getName())) {
            errors.add("物料名称不能为空");
        }
        // M114 / M117：批量参数只拦负数（M114 设计 §3 D2）。刻意不拦「倍数 < MOQ」
        // （500 起订、按 100 的倍数完全合法），也不拦「只设 MOQ 不设倍数」；
        // 生产侧同理（最小 60、舍入 10 合法）。
        checkLotParams(material, errors);
        return errors;
    }

    /** 手工新建用：第一条错误直接抛（保持 M93 之前的行为） */
    public void throwIfInvalid(BaseMaterial material) {
        List<String> errors = checkFields(material);
        if (!errors.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_ERROR, errors.get(0));
        }
    }

    /**
     * 批量参数校验（M114 采购批量 / M117 生产批量）：只拦负数。
     *
     * <p>刻意不拦「倍数 &lt; 起订量」（500 起订、按 100 的倍数完全合法），也不拦「只设最小值不设倍数」；
     * null 一律放过（导入空单元格、老前端不带字段）。新建走 {@link #checkFields} 收集全部，
     * 更新走 {@link #update} 取第一条。
     *
     * <p>两套参数互不校验：采购起订 500 与生产最小 20 同时存在是正常业务（备件既买也自制的过渡期）。
     */
    private void checkLotParams(BaseMaterial material, List<String> errors) {
        if (material.getMinOrderQty() != null && material.getMinOrderQty().signum() < 0) {
            errors.add("最小起订量不能为负");
        }
        if (material.getOrderMultiple() != null && material.getOrderMultiple().signum() < 0) {
            errors.add("整箱倍数不能为负");
        }
        if (material.getMinProductionQty() != null && material.getMinProductionQty().signum() < 0) {
            errors.add("最小生产量不能为负");
        }
        if (material.getProductionRounding() != null && material.getProductionRounding().signum() < 0) {
            errors.add("生产舍入倍数不能为负");
        }
    }

    public boolean codeExists(String code) {
        if (!StringUtils.hasText(code)) {
            return false;
        }
        return materialMapper.selectCount(new LambdaQueryWrapper<BaseMaterial>()
                .eq(BaseMaterial::getCode, code)) > 0;
    }

    /**
     * 批量查已有编码（导入用）：500 一批 {@code IN}，避免 5000 次往返。
     * <p>大小写敏感，与唯一索引 {@code (tenant_id, code)} 一致。
     */
    public Set<String> existingCodes(Collection<String> codes) {
        Set<String> found = new LinkedHashSet<>();
        if (codes == null || codes.isEmpty()) {
            return found;
        }
        List<String> distinct = new ArrayList<>(new HashSet<>(codes));
        distinct.removeIf(code -> !StringUtils.hasText(code));
        for (int from = 0; from < distinct.size(); from += 500) {
            List<String> chunk = distinct.subList(from, Math.min(from + 500, distinct.size()));
            materialMapper.selectList(new LambdaQueryWrapper<BaseMaterial>()
                            .select(BaseMaterial::getCode)
                            .in(BaseMaterial::getCode, chunk))
                    .forEach(m -> found.add(m.getCode()));
        }
        return found;
    }
}
