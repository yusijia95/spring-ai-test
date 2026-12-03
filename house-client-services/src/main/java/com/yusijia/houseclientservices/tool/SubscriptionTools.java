package com.yusijia.houseclientservices.tool;

import com.yusijia.houseclientservices.domain.view.HouseView;
import com.yusijia.houseclientservices.domain.view.OrgView;
import com.yusijia.houseclientservices.domain.view.PersonView;
import com.yusijia.houseclientservices.domain.view.ProjectView;
import com.yusijia.houseclientservices.domain.view.SubscriptionView;
import com.yusijia.houseclientservices.exception.BizException;
import com.yusijia.houseclientservices.security.Authorization;
import com.yusijia.houseclientservices.security.DataScope;
import com.yusijia.houseclientservices.security.PermissionPoints;
import com.yusijia.houseclientservices.security.UserContext;
import com.yusijia.houseclientservices.service.MasterDataService;
import com.yusijia.houseclientservices.service.SubscriptionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 提供给大模型的工具集。
 *
 * 契约：创建认购只接受真实主数据 ID，模型必须先用查询工具拿到 ID，
 * 避免把自由文本（编造的坐落/姓名）直接落库。
 */
@Component
public class SubscriptionTools {

    private static final Logger log = LoggerFactory.getLogger(SubscriptionTools.class);

    private final MasterDataService masterDataService;
    private final SubscriptionService subscriptionService;

    public SubscriptionTools(MasterDataService masterDataService,
                             SubscriptionService subscriptionService) {
        this.masterDataService = masterDataService;
        this.subscriptionService = subscriptionService;
    }

    @Tool(description = "按楼盘名、区域或坐落查询在售房屋，可按总价/面积/户型过滤。生成认购前必须先调用本工具获取真实房屋ID。"
            + "keyword 只放楼盘名、区域或坐落片段（如“南京金地国际花园”“栖霞区”“文苑路120号”）；"
            + "客户说的预算、面积、户型分别用 maxTotalPriceWan、minArea/maxArea、roomType 传，不要拼进 keyword。"
            + "工具返回“没有符合条件”时，必须如实告诉客户没有，并按返回的区间说明差多少；禁止说“我们找到了”。")
    public String searchHouse(
            @ToolParam(description = "楼盘名、区域或坐落关键字，可为空；留空则列出前20套", required = false) String keyword,
            @ToolParam(description = "客户能接受的总价上限，单位万元；客户说“预算300万”就传300", required = false)
            BigDecimal maxTotalPriceWan,
            @ToolParam(description = "建筑面积下限，单位㎡", required = false) BigDecimal minArea,
            @ToolParam(description = "建筑面积上限，单位㎡", required = false) BigDecimal maxArea,
            @ToolParam(description = "户型，如“3室1厅2卫”；只传客户明确说出的户型", required = false) String roomType) {
        MasterDataService.HouseSearchResult result =
                masterDataService.searchHouses(keyword, maxTotalPriceWan, minArea, maxArea, roomType);
        if (result.all().isEmpty()) {
            return notFound(keyword);
        }
        if (!result.matched().isEmpty()) {
            return result.matched().stream().map(this::formatHouse).collect(Collectors.joining("\n"));
        }
        return noMatch(result, maxTotalPriceWan, minArea, maxArea, roomType);
    }

    /**
     * 一条都没查到时的返回文案。
     * <p>
     * 旧文案是"请让客户提供更精确的坐落"——楼盘名本来就在库里，模型却只能反复要坐落，
     * 客户体验极差。这里把系统收录的楼盘直接列出来，模型能立刻纠偏。
     */
    private String notFound(String keyword) {
        List<ProjectView> all = masterDataService.searchProjects(null);
        String available = all.stream()
                .map(ProjectView::projectName)
                .filter(StringUtils::hasText)
                .distinct()
                .collect(Collectors.joining("、"));
        String head = StringUtils.hasText(keyword)
                ? "未找到与“" + keyword.trim() + "”匹配的房屋。"
                : "系统当前没有可查询的房屋数据。";
        if (available.isEmpty()) {
            return head;
        }
        return head + "当前系统收录的楼盘：" + available + "。请确认楼盘名，或改用区域/坐落关键字。";
    }

    private String noMatch(MasterDataService.HouseSearchResult result,
                           BigDecimal maxTotalPriceWan, BigDecimal minArea,
                           BigDecimal maxArea, String roomType) {
        StringBuilder sb = new StringBuilder();
        sb.append("没有符合条件").append(conditionText(maxTotalPriceWan, minArea, maxArea, roomType))
                .append("的房屋。\n")
                .append(summary(result.all()));
        if (!result.similar().isEmpty()) {
            sb.append("\n最接近的可售房源（不满足上述条件，仅供参考）：\n");
            result.similar().forEach(view -> sb.append(formatHouse(view)).append('\n'));
        }
        return sb.toString().trim();
    }

    private String summary(List<HouseView> all) {
        String project = all.stream()
                .map(HouseView::projectName)
                .filter(StringUtils::hasText)
                .distinct()
                .collect(Collectors.joining("、"));
        long available = all.stream().filter(HouseView::available).count();
        String layouts = all.stream()
                .map(HouseView::roomType)
                .filter(StringUtils::hasText)
                .distinct()
                .collect(Collectors.joining("、"));
        return "“" + (project.isEmpty() ? "该关键字" : project) + "”共 " + all.size() + " 套（可售 " + available + " 套）："
                + "建筑面积 " + range(all.stream().map(HouseView::buildingArea).toList(), "㎡")
                + "，总价约 " + range(all.stream().map(HouseView::totalPriceWan).toList(), "万元")
                + (layouts.isEmpty() ? "，户型未登记" : "，户型 " + layouts) + "。";
    }

    private String conditionText(BigDecimal maxTotalPriceWan, BigDecimal minArea,
                                 BigDecimal maxArea, String roomType) {
        List<String> parts = new ArrayList<>();
        if (maxTotalPriceWan != null) {
            parts.add("预算≤" + plain(maxTotalPriceWan) + "万元");
        }
        if (minArea != null && maxArea != null) {
            parts.add("面积" + plain(minArea) + "~" + plain(maxArea) + "㎡");
        } else if (minArea != null) {
            parts.add("面积≥" + plain(minArea) + "㎡");
        } else if (maxArea != null) {
            parts.add("面积≤" + plain(maxArea) + "㎡");
        }
        if (StringUtils.hasText(roomType)) {
            parts.add("户型" + roomType.trim());
        }
        return parts.isEmpty() ? "" : "（" + String.join("、", parts) + "）";
    }

    private String range(List<BigDecimal> values, String unit) {
        List<BigDecimal> present = values.stream().filter(Objects::nonNull).toList();
        if (present.isEmpty()) {
            return "未登记";
        }
        BigDecimal min = present.stream().min(BigDecimal::compareTo).orElseThrow();
        BigDecimal max = present.stream().max(BigDecimal::compareTo).orElseThrow();
        return min.compareTo(max) == 0
                ? plain(min) + unit
                : plain(min) + "~" + plain(max) + unit;
    }

    private String formatHouse(HouseView item) {
        return "ID=" + item.id()
                + "，项目=" + nullToDash(item.projectName())
                + "，幢号=" + nullToDash(item.buildingNo())
                + "，房号=" + nullToDash(item.roomNo())
                + "，户型=" + (StringUtils.hasText(item.roomType()) ? item.roomType() : "未登记")
                + "，建筑面积=" + plain(item.buildingArea()) + "㎡"
                + "，参考单价=" + plain(item.referenceUnitPrice()) + "元/㎡"
                + "，总价约=" + plain(item.totalPriceWan()) + "万元"
                + "，状态=" + (item.available() ? "可售" : "已认购");
    }

    private String nullToDash(String value) {
        return StringUtils.hasText(value) ? value : "-";
    }

    @Tool(description = "按姓名或证件号码查询个人客户。生成认购前必须先调用本工具获取真实客户ID。")
    public String searchPerson(
            @ToolParam(description = "客户姓名，或完整证件号码；只传其中一项，不要拼接") String keyword,
            ToolContext toolContext) {
        if (!StringUtils.hasText(keyword)) {
            return "请提供客户姓名或证件号码。";
        }
        ToolExecutionContext exec = ToolExecutionContext.of(toolContext);
        UserContext user = exec == null ? null : exec.user();
        boolean phoneVisible = Authorization.hasPermission(user, PermissionPoints.DATA_PERSON_PHONE_READ);
        List<PersonView> persons = masterDataService.searchPersons(keyword, phoneVisible);
        if (persons.isEmpty()) {
            // 模型常把"姓名 + 证件号码"一起传进来，拆开逐个再试一次
            persons = searchByTokens(keyword, phoneVisible);
        }
        if (persons.isEmpty()) {
            return "未找到匹配的个人客户。该客户可能尚未建档，请让客户确认姓名和证件号码。";
        }
        return persons.stream()
                .map(item -> "ID=" + item.id()
                        + "，姓名=" + item.fullName()
                        + "，证件号码=" + item.idNoMasked()
                        + "，电话=" + (item.phone() == null ? "未登记" : item.phone()))
                .collect(Collectors.joining("\n"));
    }

    /** 把"张三 330106199001011234"这类拼接输入拆成单个关键字，逐个查询并按 ID 去重合并 */
    private List<PersonView> searchByTokens(String keyword, boolean phoneVisible) {
        Map<String, PersonView> merged = new LinkedHashMap<>();
        for (String token : keyword.split("[\\s,，;；/、]+")) {
            if (!StringUtils.hasText(token)) {
                continue;
            }
            for (PersonView person : masterDataService.searchPersons(token, phoneVisible)) {
                merged.putIfAbsent(person.id(), person);
            }
        }
        return new ArrayList<>(merged.values());
    }

    @Tool(description = "按名称查询单位客户（开发企业、物业等）。企业名义购房前必须先调用本工具获取真实单位ID。")
    public String searchOrg(
            @ToolParam(description = "单位全称或其关键字") String keyword) {
        if (!StringUtils.hasText(keyword)) {
            return "请提供单位全称。";
        }
        List<OrgView> units = masterDataService.searchOrgs(keyword);
        if (units.isEmpty()) {
            return "未找到匹配的单位。请让客户确认单位全称。";
        }
        return units.stream()
                .map(item -> "ID=" + item.id()
                        + "，单位全称=" + item.fullName()
                        + "，类型=" + item.unitTypeText()
                        + "，证件号码=" + item.idNo())
                .collect(Collectors.joining("\n"));
    }

    @Tool(description = "生成认购业务。必须使用 searchHouse 返回的房屋ID，以及 searchPerson 或 searchOrg 返回的购买主体ID；严禁使用任何未经查询得到的ID。信息不全时禁止调用。confirmed 为 false 时只预览不创建，客户确认后再以 confirmed=true 调用。")
    public String createSubscription(
            @ToolParam(description = "房屋ID，多个用英文逗号分隔，必须来自 searchHouse 结果") String houseIds,
            @ToolParam(description = "个人客户ID，多个用英文逗号分隔，必须来自 searchPerson 结果；企业购房时传空字符串", required = false) String personIds,
            @ToolParam(description = "单位客户ID，多个用英文逗号分隔，必须来自 searchOrg 结果；个人购房时传空字符串", required = false) String orgIds,
            @ToolParam(description = "客户是否已确认认购，必须为 true 才执行创建") boolean confirmed,
            ToolContext toolContext) {
        List<Long> rooms = parseIds(houseIds);
        List<Long> persons = parseIds(personIds);
        List<Long> orgs = parseIds(orgIds);
        ToolExecutionContext exec = ToolExecutionContext.of(toolContext);
        UserContext user = exec == null ? null : exec.user();
        // 数据范围：自助客户只能为本人办理（坐席不限），预览阶段同样拦截，避免预览泄漏他人信息
        String violation = DataScope.createViolation(user, persons, orgs);
        if (violation != null) {
            log.warn("subscription: 数据范围拒绝 create userId={} role={} personIds={} orgIds={} reason={}",
                    user == null ? null : user.userId(),
                    user == null ? null : user.role(), persons, orgs, violation);
            return "生成失败：" + violation;
        }
        if (!confirmed) {
            // 预览模式：只查询房屋和购买方信息，不创建
            try {
                if (rooms.isEmpty()) {
                    return "预览失败：请至少选择一套房屋。";
                }
                if (persons.isEmpty() && orgs.isEmpty()) {
                    return "预览失败：请至少选择一个购买主体。";
                }
                // 查询房屋坐落和购买方姓名用于预览
                boolean phoneVisible = Authorization.hasPermission(user, PermissionPoints.DATA_PERSON_PHONE_READ);
                List<HouseView> houses = masterDataService.searchHousesByIds(rooms);
                List<PersonView> people = persons.isEmpty() ? List.of() : masterDataService.searchPersonsByIds(persons, phoneVisible);
                List<OrgView> units = orgs.isEmpty() ? List.of() : masterDataService.searchOrgsByIds(orgs);
                StringBuilder preview = new StringBuilder("【认购预览】请确认以下信息：\n");
                for (HouseView h : houses) {
                    preview.append("房屋：").append(h.fullAddress())
                            .append("（").append(plain(h.buildingArea())).append("㎡，")
                            .append(plain(h.referenceUnitPrice())).append("元/㎡）\n");
                }
                for (PersonView p : people) {
                    preview.append("购买方：").append(p.fullName())
                            .append("（证件号 ").append(p.idNoMasked()).append("）\n");
                }
                for (OrgView u : units) {
                    preview.append("购买方：").append(u.fullName()).append("\n");
                }
                preview.append("请向客户确认以上信息无误后，以 confirmed=true 重新调用本工具完成创建。");
                return preview.toString();
            } catch (Exception e) {
                return "预览失败：" + e.getMessage();
            }
        }
        if (exec != null) {
            exec.markCreateSubscriptionCalled();
        }
        String token = computeIdempotencyKey(houseIds, personIds, orgIds);
        try {
            SubscriptionView view = subscriptionService.create(rooms, persons, orgs, token);
            // P0-4 → P0-5：真正创建成功（客户已确认）才标记，审计行据此写 confirmed=1
            if (exec != null) {
                exec.markWriteConfirmed();
            }
            return "认购业务已生成。编号=" + view.bizNo()
                    + "，房屋坐落=" + String.join("、", view.houseLocations())
                    + "，购买方=" + String.join("、", view.buyerNames())
                    + "，总价=" + plain(view.totalPrice()) + "元"
                    + "，单价=" + plain(view.unitPrice()) + "元/㎡";
        } catch (BizException e) {
            return "生成失败：" + e.getMessage();
        }
    }

    /**
     * 根据入参计算幂等键：SHA-256(houseIds|personIds|orgIds)。
     * 同一会话内相同参数的多次调用命中同一个 token，防止重复创建。
     */
    private String computeIdempotencyKey(String houseIds, String personIds, String orgIds) {
        try {
            String raw = normalizeIds(houseIds) + "|" + normalizeIds(personIds) + "|" + normalizeIds(orgIds);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 标准算法，不会缺失
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 排序并去重，保证同一组 ID 不同顺序得到相同哈希 */
    private String normalizeIds(String raw) {
        List<Long> ids = parseIds(raw);
        return ids.stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
    }

    @Tool(description = "查询认购业务，仅用于撤销前核对。必须提供房屋坐落或购买方姓名至少一项。只返回编号、房屋坐落、购房人和状态，不执行撤销。")
    public String findSubscription(
            @ToolParam(description = "房屋坐落关键字，可与姓名二选一或同时提供", required = false) String houseLocation,
            @ToolParam(description = "购买方姓名或单位名称，可与坐落二选一或同时提供", required = false) String buyerName,
            ToolContext toolContext) {
        if (!StringUtils.hasText(houseLocation) && !StringUtils.hasText(buyerName)) {
            return "查询失败：请提供房屋坐落或购买方姓名。";
        }
        ToolExecutionContext exec = ToolExecutionContext.of(toolContext);
        UserContext user = exec == null ? null : exec.user();
        String scopeViolation = DataScope.queryViolation(user);
        if (scopeViolation != null) {
            log.warn("subscription: 数据范围拒绝 find reason={}", scopeViolation);
            return "查询失败：" + scopeViolation;
        }
        List<SubscriptionView> matches = subscriptionService.find(houseLocation, buyerName,
                DataScope.queryOwnerFilter(user));
        if (matches.isEmpty()) {
            return "未找到匹配的认购业务。";
        }
        return matches.stream()
                .map(item -> "编号=" + item.bizNo()
                        + "，房屋坐落=" + String.join("、", item.houseLocations())
                        + "，购房人=" + String.join("、", item.buyerNames())
                        + "，状态=" + item.statusText())
                .collect(Collectors.joining("\n"));
    }

    @Tool(description = "撤销认购业务。必须使用 findSubscription 查询得到的编号，且仅当客户已明确确认撤销时将 confirmed 设为 true。未确认时禁止调用。")
    public String cancelSubscription(
            @ToolParam(description = "业务编号，必须来自 findSubscription 的查询结果") String bizNo,
            @ToolParam(description = "客户是否已确认撤销，必须为 true 才执行") boolean confirmed,
            ToolContext toolContext) {
        if (!confirmed) {
            return "撤销未执行：客户尚未确认。请先展示房屋坐落和购房人姓名，待客户确认后再调用，并将 confirmed 设为 true。";
        }
        // 数据范围：自助客户只能撤销本人名下的认购（坐席不限）
        ToolExecutionContext exec = ToolExecutionContext.of(toolContext);
        UserContext user = exec == null ? null : exec.user();
        String violation = DataScope.cancelViolation(user, subscriptionService.buyerPersonIds(bizNo));
        if (violation != null) {
            log.warn("subscription: 数据范围拒绝 cancel userId={} role={} bizNo={} reason={}",
                    user == null ? null : user.userId(),
                    user == null ? null : user.role(), bizNo, violation);
            return "撤销失败：" + violation;
        }
        try {
            SubscriptionView view = subscriptionService.cancel(bizNo, true);
            // P0-4 → P0-5：真正撤销成功才标记，审计行据此写 confirmed=1
            if (exec != null) {
                exec.markWriteConfirmed();
            }
            return "认购业务已撤销。编号=" + view.bizNo()
                    + "，房屋坐落=" + String.join("、", view.houseLocations())
                    + "，购房人=" + String.join("、", view.buyerNames());
        } catch (BizException e) {
            return "撤销失败：" + e.getMessage();
        }
    }

    private List<Long> parseIds(String raw) {
        if (!StringUtils.hasText(raw)) {
            return List.of();
        }
        return Arrays.stream(raw.split("[,，\\s]+"))
                .map(String::trim)
                .filter(StringUtils::hasText)
                .map(value -> {
                    try {
                        return Long.parseLong(value);
                    } catch (NumberFormatException e) {
                        throw new BizException("ID 格式不正确：" + value);
                    }
                })
                .toList();
    }

    private String plain(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }
}
