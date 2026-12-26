package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvLedgerReconcileLine;
import org.apache.ibatis.annotations.Mapper;

/**
 * 台账核对明细（M88）。查询一律走 {@code BaseMapper} + wrapper（按 reconcileId、lineNo 排序即可），
 * 不需要自定义 SQL——核对取数在 {@link InvLedgerReconcileMapper} 里。
 */
@Mapper
public interface InvLedgerReconcileLineMapper extends BaseMapper<InvLedgerReconcileLine> {
}
