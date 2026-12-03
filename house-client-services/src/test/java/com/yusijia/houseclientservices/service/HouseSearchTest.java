package com.yusijia.houseclientservices.service;

import com.yusijia.houseclientservices.domain.view.HouseView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 房屋检索的回归测试（依赖 V3 种子：示例花园 4001~4006）。
 * <p>
 * 覆盖改造前的三个硬伤：
 * <ol>
 *   <li>只按 full_address LIKE，而坐落里没有项目名 → "示例花园"查不到任何房；</li>
 *   <li>没有总价概念，客户说预算 300 万也只能干看着 372 万那套；</li>
 *   <li>没有户型，客户要 3 室时只能编。</li>
 * </ol>
 */
@SpringBootTest
@Transactional
class HouseSearchTest {

    @Autowired
    private MasterDataService masterDataService;

    @Test
    void findsRoomsByProjectNameEvenThoughAddressDoesNotContainIt() {
        MasterDataService.HouseSearchResult result =
                masterDataService.searchHouses("示例花园", null, null, null, null);

        assertThat(result.all()).isNotEmpty();
        assertThat(result.all()).allSatisfy(view -> {
            assertThat(view.projectName()).isEqualTo("示例花园");
            // 关键：house_room.full_address 里只有坐落，不含项目名。
            // 修复前只 LIKE 坐落，所以这个最自然的问法一条都查不到。
            assertThat(view.fullAddress()).doesNotContain("示例花园");
            assertThat(view.totalPriceWan()).isNotNull();
        });
    }

    @Test
    void filtersByTotalBudgetAndOffersSimilarWhenNothingFits() {
        MasterDataService.HouseSearchResult result =
                masterDataService.searchHouses("示例花园", new BigDecimal("300"), null, null, null);

        assertThat(result.matched()).isNotEmpty();
        assertThat(result.matched()).allSatisfy(view ->
                assertThat(view.totalPriceWan()).isLessThanOrEqualTo(new BigDecimal("300")));
        // 4002：118.2㎡ × 31500 ≈ 372.3 万，必须被预算筛掉
        assertThat(result.matched()).extracting(HouseView::id).doesNotContain("4002");

        MasterDataService.HouseSearchResult tooCheap =
                masterDataService.searchHouses("示例花园", new BigDecimal("100"), null, null, null);
        assertThat(tooCheap.matched()).isEmpty();
        // 一套都买不起时，要给出最接近的可售房源，模型才有话可说
        assertThat(tooCheap.similar()).isNotEmpty();
        assertThat(tooCheap.similar()).extracting(HouseView::id).contains("4005");
    }

    @Test
    void filtersByRoomTypeAndFallsBackToSameRoomCount() {
        MasterDataService.HouseSearchResult exact =
                masterDataService.searchHouses("示例花园", null, null, null, "2室1厅1卫");
        assertThat(exact.matched()).isNotEmpty();
        assertThat(exact.matched()).allSatisfy(view ->
                assertThat(view.roomType()).isEqualTo("2室1厅1卫"));

        // 种子里没有 3 室 1 厅 2 卫：不能硬凑一套说"满足条件"，只能给同居室数的备选
        MasterDataService.HouseSearchResult missing =
                masterDataService.searchHouses("示例花园", null, null, null, "3室1厅2卫");
        assertThat(missing.matched()).isEmpty();
        assertThat(missing.similar()).extracting(HouseView::id).containsExactly("4006", "4002");
    }

    @Test
    void filtersByAreaRange() {
        MasterDataService.HouseSearchResult result =
                masterDataService.searchHouses("示例花园", null, new BigDecimal("100"), new BigDecimal("120"), null);
        assertThat(result.matched()).extracting(HouseView::id).containsExactly("4002", "4006");
    }

    @Test
    void unknownKeywordReturnsNothingButKeepsKeyword() {
        MasterDataService.HouseSearchResult result =
                masterDataService.searchHouses("不存在的楼盘XYZ", null, null, null, null);
        assertThat(result.all()).isEmpty();
        assertThat(result.resolvedKeyword()).isEqualTo("不存在的楼盘XYZ");
    }
}
