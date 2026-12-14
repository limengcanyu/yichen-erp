package com.yichen.inventory.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.inventory.entity.InvTransaction;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface InvTransactionMapper extends BaseMapper<InvTransaction> {
}
