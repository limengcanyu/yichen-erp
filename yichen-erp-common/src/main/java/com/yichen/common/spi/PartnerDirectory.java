package com.yichen.common.spi;

/**
 * 往来单位（客户 / 供应商）编码与名称的只读查询。
 *
 * <p>为什么放 common：finance 模块不依赖 base（业务模块之间不互相依赖），
 * 而账龄表（M50）要按名称做关键字搜索、要批量回填编码与名称。
 * 与 {@link PurchaseOrderTrace} / {@link ReturnAmountTrace} 同一模式：
 * 接口在 common，base 模块提供实现，finance 侧用 {@code ObjectProvider} 取。
 *
 * <p><b>多实现时不能调 {@code getIfAvailable()}（会抛 NoUniqueBeanDefinitionException，见 AGENTS 坑 53）</b>，
 * 调用方应 {@code orderedStream()} 遍历取第一个可用实现。
 */
public interface PartnerDirectory {

    /** 客户（对应 base_customer） */
    String TYPE_CUSTOMER = "CUSTOMER";
    /** 供应商（对应 base_supplier） */
    String TYPE_SUPPLIER = "SUPPLIER";

    /**
     * 批量取编码与名称。
     *
     * @param type CUSTOMER / SUPPLIER
     * @param ids  往来单位 id 集合（调用方负责按 500 分片）
     * @return key = id；查不到的 id 不会出现在结果里（已软删的也一样）
     */
    java.util.Map<Long, PartnerRef> load(String type, java.util.Collection<Long> ids);

    /**
     * 按编码或名称模糊匹配往来单位 id。
     *
     * @param type    CUSTOMER / SUPPLIER
     * @param keyword 关键字（调用方保证非空；实现侧负责 escape 与 % 包裹）
     * @param limit   最多返回条数（防止几万客户全量拉进内存）
     * @return 匹配的 id 列表，可能为空
     */
    java.util.List<Long> search(String type, String keyword, int limit);
}
