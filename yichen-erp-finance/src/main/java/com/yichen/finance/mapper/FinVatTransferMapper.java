package com.yichen.finance.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.finance.entity.FinVatTransfer;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 增值税月末结转单（M149）。除 BaseMapper 的增删改查外只需要一个「当日最大单号（含已删）」。
 */
@Mapper
public interface FinVatTransferMapper extends BaseMapper<FinVatTransfer> {

    /**
     * 当日最大单号，<b>包含已逻辑删除的行</b>（AGENTS 坑 17：按 BaseMapper 取 max 会回退到被删那张，
     * 撞 uk_fin_vat_transfer_doc）。tenant_id 由租户拦截器自动补。
     */
    @Select("SELECT doc_no FROM fin_vat_transfer WHERE doc_no LIKE #{prefix} || '%' "
            + "ORDER BY doc_no DESC LIMIT 1")
    String selectMaxDocNoIncludeDeleted(@Param("prefix") String prefix);
}
