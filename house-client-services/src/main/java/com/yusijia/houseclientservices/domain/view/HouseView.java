package com.yusijia.houseclientservices.domain.view;

import java.math.BigDecimal;

/**
 * 房屋查询结果视图，供 AI 工具与前端展示。
 * <p>
 * {@code totalPriceWan} 是<b>派生值</b>（建筑面积 × 参考单价 / 10000，单位万元），
 * 单独给出是因为客户谈需求用的是"预算多少万"，让模型自己拿面积和单价心算必然出错。
 */
public record HouseView(
        String id,
        String projectName,
        String buildingNo,
        String roomNo,
        String fullAddress,
        BigDecimal buildingArea,
        BigDecimal referenceUnitPrice,
        Integer plannedUsage,
        boolean available,
        String roomType,
        BigDecimal totalPriceWan
) {
}
