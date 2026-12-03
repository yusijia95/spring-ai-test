package com.yusijia.houseclientservices.tool;

import com.yusijia.houseclientservices.domain.view.HouseView;
import com.yusijia.houseclientservices.domain.view.ProjectView;
import com.yusijia.houseclientservices.service.MasterDataService;
import com.yusijia.houseclientservices.service.SubscriptionService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * searchHouse 的"没有房源"文案。
 * <p>
 * 改造前只会回"请让客户提供更精确的坐落"——楼盘名明明在库里，模型却只能反复要坐落；
 * 现在必须说清楚"这个楼盘有什么、差多少、最接近的是哪几套"。
 */
class SubscriptionToolsSearchHouseTest {

    private final MasterDataService masterDataService = mock(MasterDataService.class);
    private final SubscriptionTools tools = new SubscriptionTools(
            masterDataService, mock(SubscriptionService.class));

    @Test
    void explainsGapWhenBudgetFiltersEverythingOut() {
        HouseView expensive = new HouseView("8052", "南京金地国际花园", "1幢", "5102", "南京市栖霞区文苑路120号1幢5102室",
                new BigDecimal("89.5"), new BigDecimal("37500"), 1, true, "2室1厅1卫", new BigDecimal("335.6"));
        MasterDataService.HouseSearchResult result = new MasterDataService.HouseSearchResult(
                List.of(expensive), List.of(), List.of(expensive), "南京金地国际花园");
        when(masterDataService.searchHouses(eq("南京金地国际花园"), any(), any(), any(), any()))
                .thenReturn(result);

        String output = tools.searchHouse("南京金地国际花园", new BigDecimal("300"), null, null, null);

        assertThat(output).contains("没有符合条件（预算≤300万元）");
        assertThat(output).contains("总价约 335.6万元");
        assertThat(output).contains("最接近的可售房源");
        assertThat(output).contains("ID=8052");
        // 不能出现"我们找到了"这种自相矛盾的表述
        assertThat(output).doesNotContain("找到符合");
    }

    @Test
    void listsKnownProjectsWhenKeywordMatchesNothing() {
        when(masterDataService.searchHouses(eq("金地国际花园X"), any(), any(), any(), any()))
                .thenReturn(MasterDataService.HouseSearchResult.empty("金地国际花园X"));
        when(masterDataService.searchProjects(null)).thenReturn(List.of(
                new ProjectView("南京金地国际花园", "南京市栖霞区文苑路120号", "南京金地集团",
                        22, 22, new BigDecimal("37500"), new BigDecimal("54560"),
                        new BigDecimal("89.5"), new BigDecimal("128.6"),
                        new BigDecimal("335.6"), new BigDecimal("701.6"))));

        String output = tools.searchHouse("金地国际花园X", null, null, null, null);

        assertThat(output).contains("未找到与“金地国际花园X”匹配的房屋");
        assertThat(output).contains("南京金地国际花园");
        // 旧文案的病根：只会让客户再给一次坐落
        assertThat(output).doesNotContain("更精确的坐落");
    }

    @Test
    void rendersRoomTypeAndTotalPriceForMatchedRows() {
        HouseView view = new HouseView("8051", "南京金地国际花园", "1幢", "5101", "南京市栖霞区文苑路120号1幢5101室",
                new BigDecimal("128.6"), new BigDecimal("37500"), 1, true, "3室2厅2卫", new BigDecimal("482.3"));
        when(masterDataService.searchHouses(eq("南京金地国际花园"), any(), any(), any(), any()))
                .thenReturn(new MasterDataService.HouseSearchResult(List.of(view), List.of(view), List.of(), "南京金地国际花园"));

        String output = tools.searchHouse("南京金地国际花园", null, null, null, null);

        assertThat(output).contains("户型=3室2厅2卫");
        assertThat(output).contains("总价约=482.3万元");
        assertThat(output).contains("状态=可售");
    }
}
