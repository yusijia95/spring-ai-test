package com.yusijia.houseclientservices.domain.view;

import java.math.BigDecimal;

/**
 * 楼盘查询结果视图，供 AI 工具回答"某区域有哪些住宅、价格多少"。
 * <p>
 * 总价区间是派生值（面积 × 单价），客户按"总预算"筛房时看的是它，不是单价。
 */
public record ProjectView(
        String projectName,
        String location,
        String developerName,
        int totalRooms,
        int availableRooms,
        BigDecimal minUnitPrice,
        BigDecimal maxUnitPrice,
        BigDecimal minArea,
        BigDecimal maxArea,
        BigDecimal minTotalPriceWan,
        BigDecimal maxTotalPriceWan
) {
}
