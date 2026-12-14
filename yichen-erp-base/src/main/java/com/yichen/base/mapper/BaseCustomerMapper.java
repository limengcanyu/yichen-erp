package com.yichen.base.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yichen.base.entity.BaseCustomer;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface BaseCustomerMapper extends BaseMapper<BaseCustomer> {
}
