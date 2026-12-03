package com.yusijia.houseclientservices.tool;

import com.yusijia.houseclientservices.domain.view.ProjectView;
import com.yusijia.houseclientservices.service.MasterDataService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 楼盘与房价查询工具。
 * <p>
 * 存在的理由：{@link SubscriptionTools#searchHouse} 是"生成认购前按坐落查具体房号"的工具，
 * 模型不会拿它回答"这个区域还有哪些住宅、价格怎么样"。缺了这层能力，
 * 客户问到住宅和价格时模型只能沉默略过——这正是改造前的表现。
 */
@Component
public class ProjectTools {

    private static final Logger log = LoggerFactory.getLogger(ProjectTools.class);

    /** 回复里出现这些词，就认为模型已经交代了楼盘/价格这一问 */
    private static final Pattern HOUSING_MENTION =
            Pattern.compile("住宅|楼盘|房价|均价|单价|在售|价格");

    private final MasterDataService masterDataService;

    public ProjectTools(MasterDataService masterDataService) {
        this.masterDataService = masterDataService;
    }

    /**
     * 兜底：模型查了楼盘却把"住宅与价格"这一问吞掉时，补一段事实。
     * <p>
     * 实测 qwen-max 在"楼盘 + 周边环境"同时提问时，会把长篇周边设施写完就收尾，
     * 提示词里写了"必须先写住宅与价格小节"也不一定照做。这里做确定性补齐，
     * 保证客户问到的方面一定有交代。
     *
     * @param exec  本轮工具上下文（携带"是否查过楼盘"）；null 表示装配错误，不补齐
     * @param reply 模型回复全文
     * @return 需要补在回复前面的 Markdown 段落；无需补时返回 null
     */
    public String unansweredHousingNote(ToolExecutionContext exec, String reply) {
        if (exec == null || !exec.projectSearchCalled()) {
            return null;
        }
        String fact = exec.projectNotFoundFact();
        if (fact == null) {
            return null;
        }
        if (StringUtils.hasText(reply) && HOUSING_MENTION.matcher(reply).find()) {
            return null;
        }
        return "**住宅与价格**\n" + fact;
    }

    @Tool(description = "按区域、板块或楼盘名称查询在售楼盘，返回项目名、坐落、开发企业、在售套数、参考单价区间、建筑面积区间和总价区间。"
            + "客户询问某区域有哪些住宅/楼盘/小区，或房价、均价、单价、在售房源、户型、面积、总价预算时，必须先调用本工具。"
            + "客户说了总价预算就用 maxTotalPriceWan 过滤，不要自己判断“符合预算”。")
    public String searchProjects(
            @ToolParam(description = "区域、板块或楼盘名称关键字，如“江宁区”“联发云启”；留空则列出全部在售项目") String keyword,
            @ToolParam(description = "客户能接受的总价上限，单位万元；客户说“预算300万”就传300", required = false)
            BigDecimal maxTotalPriceWan,
            ToolContext toolContext) {
        ToolExecutionContext exec = ToolExecutionContext.of(toolContext);
        if (exec != null) {
            exec.markProjectSearchCalled();
        } else {
            log.warn("searchProjects 缺少工具上下文，漏答补齐将失效");
        }
        List<ProjectView> all = masterDataService.searchProjects(keyword);
        List<ProjectView> matched = filterByBudget(all, maxTotalPriceWan);
        log.info("searchProjects keyword={}, budget={}, hits={}, matched={}",
                keyword, maxTotalPriceWan, all.size(), matched.size());
        if (all.isEmpty()) {
            String fact = notFound(keyword);
            if (exec != null) {
                exec.rememberProjectNotFoundFact(fact);
            }
            return "住宅与价格：" + fact;
        }
        if (matched.isEmpty()) {
            String fact = overBudget(keyword, all, maxTotalPriceWan);
            if (exec != null) {
                exec.rememberProjectNotFoundFact(fact);
            }
            return "住宅与价格：" + fact;
        }
        return matched.stream().map(this::format).collect(Collectors.joining("\n"));
    }

    /** 有总价区间才参与预算过滤；价格未登记的项目保留，让模型如实说"价格待确认"而不是当作没房。 */
    private List<ProjectView> filterByBudget(List<ProjectView> projects, BigDecimal maxTotalPriceWan) {
        if (maxTotalPriceWan == null) {
            return projects;
        }
        return projects.stream()
                .filter(item -> item.minTotalPriceWan() == null
                        || item.minTotalPriceWan().compareTo(maxTotalPriceWan) <= 0)
                .toList();
    }

    /**
     * 区域有盘、但全部超出预算时的可转述事实。
     * <p>
     * 改造前没有总价概念，模型会直接说"根据您的预算，我们找到了…"，而实际上最便宜的一套也超预算——
     * 这是把客户往不可能成交的方向推。
     */
    private String overBudget(String keyword, List<ProjectView> all, BigDecimal maxTotalPriceWan) {
        String cheapest = all.stream()
                .filter(item -> item.minTotalPriceWan() != null)
                .min(Comparator.comparing(ProjectView::minTotalPriceWan))
                .map(item -> item.projectName() + "（最低总价约" + plain(item.minTotalPriceWan())
                        + "万元，" + areaRange(item.minArea(), item.maxArea()) + "㎡）")
                .orElse(null);
        String scope = StringUtils.hasText(keyword) ? "“" + keyword.trim() + "”" : "当前";
        return scope + "有 " + all.size() + " 个在售项目，但最低总价都超过预算 "
                + plain(maxTotalPriceWan) + " 万元"
                + (cheapest == null ? "。" : "，最低的是" + cheapest + "。")
                + "没有符合预算的在售楼盘。";
    }

    private String notFound(String keyword) {
        List<ProjectView> all = masterDataService.searchProjects(null);
        if (all.isEmpty()) {
            return "系统当前没有任何在售项目数据。";
        }
        String available = all.stream()
                .map(item -> item.projectName() + "（" + nullToDash(item.location()) + "）")
                .collect(Collectors.joining("、"));
        if (!StringUtils.hasText(keyword)) {
            return "未查到在售项目。当前系统收录：" + available + "。";
        }
        // 输出做成"可直接转述的一行事实"，而不是给模型的指令：
        // 模型会照抄工具返回的事实，但不会执行工具返回里的指令（这是正确的防注入行为）。
        return "未查到与“" + keyword.trim() + "”匹配的在售楼盘，该区域暂无在售项目数据。"
                + "当前系统仅收录：" + available + "。";
    }

    private String format(ProjectView item) {
        return "项目=" + item.projectName()
                + "，坐落=" + nullToDash(item.location())
                + "，开发企业=" + nullToDash(item.developerName())
                + "，在售=" + item.availableRooms() + "套/共" + item.totalRooms() + "套"
                + "，参考单价=" + priceRange(item.minUnitPrice(), item.maxUnitPrice()) + "元/㎡"
                + "，建筑面积=" + areaRange(item.minArea(), item.maxArea()) + "㎡"
                + "，总价约=" + totalPriceRange(item);
    }

    private String priceRange(BigDecimal min, BigDecimal max) {
        if (min == null && max == null) {
            return "未登记";
        }
        if (min == null || max == null || min.compareTo(max) == 0) {
            return plain(min == null ? max : min);
        }
        return plain(min) + "~" + plain(max);
    }

    private String areaRange(BigDecimal min, BigDecimal max) {
        if (min == null && max == null) {
            return "未登记";
        }
        if (min == null || max == null || min.compareTo(max) == 0) {
            return plain(min == null ? max : min);
        }
        return plain(min) + "~" + plain(max);
    }

    /** 总价区间（万元）；两端都没登记时返回"未登记"，避免渲染成"未登记万元"。 */
    private String totalPriceRange(ProjectView item) {
        if (item.minTotalPriceWan() == null && item.maxTotalPriceWan() == null) {
            return "未登记";
        }
        return priceRange(item.minTotalPriceWan(), item.maxTotalPriceWan()) + "万元";
    }

    private String plain(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    private String nullToDash(String value) {
        return StringUtils.hasText(value) ? value : "-";
    }
}
