package com.ecommerce.marketing.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.marketing.model.entity.CouponTemplate;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CouponTemplateMapper extends BaseMapper<CouponTemplate> {

    /**
     * 原子扣减模板库存（issued_count + 1）
     * 通过「影响行数」判断是否扣减成功，避免并发「读-改-写」竞态导致的超发
     *
     * @param templateId 模板ID
     * @return 影响行数：1 表示扣减成功，0 表示库存已耗尽
     */
    @Update("UPDATE t_coupon_template SET issued_count = issued_count + 1 " +
            "WHERE id = #{templateId} AND issued_count < total_count")
    int decrementStock(@Param("templateId") Long templateId);
}
