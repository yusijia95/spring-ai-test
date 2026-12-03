package com.yusijia.houseclientservices.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yusijia.houseclientservices.domain.entity.HouseBuilding;
import com.yusijia.houseclientservices.domain.entity.HouseProject;
import com.yusijia.houseclientservices.domain.entity.HouseRoom;
import com.yusijia.houseclientservices.domain.entity.OrgUnit;
import com.yusijia.houseclientservices.domain.entity.Person;
import com.yusijia.houseclientservices.domain.entity.PersonContact;
import com.yusijia.houseclientservices.domain.view.HouseView;
import com.yusijia.houseclientservices.domain.view.OrgView;
import com.yusijia.houseclientservices.domain.view.PersonView;
import com.yusijia.houseclientservices.domain.view.ProjectView;
import com.yusijia.houseclientservices.mapper.HouseBuildingMapper;
import com.yusijia.houseclientservices.mapper.HouseProjectMapper;
import com.yusijia.houseclientservices.mapper.HouseRoomMapper;
import com.yusijia.houseclientservices.mapper.OrgUnitMapper;
import com.yusijia.houseclientservices.mapper.PersonContactMapper;
import com.yusijia.houseclientservices.mapper.PersonMapper;
import com.yusijia.houseclientservices.security.PiiMasker;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 主数据查询：房屋、个人、单位。
 * 只读，供 AI 工具在生成认购前获取真实 ID。
 */
@Service
public class MasterDataService {

    private static final int LIMIT = 20;
    private static final long NOT_DELETED = 0L;

    private final HouseRoomMapper houseRoomMapper;
    private final HouseBuildingMapper houseBuildingMapper;
    private final HouseProjectMapper houseProjectMapper;
    private final OrgUnitMapper orgUnitMapper;
    private final PersonMapper personMapper;
    private final PersonContactMapper personContactMapper;

    public MasterDataService(HouseRoomMapper houseRoomMapper,
                             HouseBuildingMapper houseBuildingMapper,
                             HouseProjectMapper houseProjectMapper,
                             OrgUnitMapper orgUnitMapper,
                             PersonMapper personMapper,
                             PersonContactMapper personContactMapper) {
        this.houseRoomMapper = houseRoomMapper;
        this.houseBuildingMapper = houseBuildingMapper;
        this.houseProjectMapper = houseProjectMapper;
        this.orgUnitMapper = orgUnitMapper;
        this.personMapper = personMapper;
        this.personContactMapper = personContactMapper;
    }

    /**
     * 房屋检索结果。
     * <p>
     * 分三档返回，是为了让模型能<b>如实</b>回答"有没有"：
     * <ul>
     *   <li>{@code all}：关键字命中的全部房屋（未过滤），用来交代"这个楼盘到底有什么"；</li>
     *   <li>{@code matched}：满足预算/面积/户型的房屋；</li>
     *   <li>{@code similar}：一条都没命中时最接近的几套，给客户一个可谈的备选。</li>
     * </ul>
     * 只返回一个空列表的话，模型会自己编"我们找到了"或反复要客户给精确坐落——这正是改造前的表现。
     */
    public record HouseSearchResult(List<HouseView> all,
                                    List<HouseView> matched,
                                    List<HouseView> similar,
                                    String resolvedKeyword) {

        public static HouseSearchResult empty(String keyword) {
            return new HouseSearchResult(List.of(), List.of(), List.of(), keyword);
        }
    }

    /** 关键字命中的候选房屋上限；过滤在内存里做，所以候选集要留出余量。 */
    private static final int CANDIDATE_LIMIT = 200;

    public List<HouseView> searchHouses(String keyword) {
        return searchHouses(keyword, null, null, null, null).matched();
    }

    /**
     * 按楼盘名/区域/坐落检索房屋，并可按总价、面积、户型过滤。
     * <p>
     * 关键字匹配三层兜底：整体 → 末段（"南京市栖霞区…文苑路120号" → "文苑路120号"）→ 分词。
     * 楼盘名走 {@code house_project.project_name}：{@code house_room.full_address} 里只有<b>坐落</b>，
     * 不含项目名，只按坐落 LIKE 会让"南京金地国际花园"这种最自然的问法一条都查不到。
     */
    public HouseSearchResult searchHouses(String keyword,
                                          BigDecimal maxTotalPriceWan,
                                          BigDecimal minArea,
                                          BigDecimal maxArea,
                                          String roomType) {
        RoomMatch match = resolveRooms(trim(keyword));
        if (match.rooms().isEmpty()) {
            return HouseSearchResult.empty(match.keyword());
        }
        List<HouseView> all = toHouseViews(match.rooms());
        List<HouseView> matched = all.stream()
                .filter(view -> matches(view, maxTotalPriceWan, minArea, maxArea, roomType))
                // 可售的排前面：客户问"有哪些房子"时，先看到能买的
                .sorted(Comparator.comparing(HouseView::available).reversed())
                .limit(LIMIT)
                .toList();
        List<HouseView> similar = matched.isEmpty() ? pickSimilar(all, roomType) : List.of();
        return new HouseSearchResult(all, matched, similar, match.keyword());
    }

    private record RoomMatch(List<HouseRoom> rooms, String keyword) {
    }

    private RoomMatch resolveRooms(String kw) {
        if (!StringUtils.hasText(kw)) {
            return new RoomMatch(queryRooms(null), null);
        }
        List<HouseRoom> rooms = queryRooms(kw);
        if (!rooms.isEmpty()) {
            return new RoomMatch(rooms, kw);
        }
        String tail = tailSegment(kw);
        if (!tail.equals(kw)) {
            rooms = queryRooms(tail);
            if (!rooms.isEmpty()) {
                return new RoomMatch(rooms, tail);
            }
        }
        // 模型有时会把"3室1厅""110平"一起塞进关键字，逐词再试一次，别让它空手而归
        for (String token : kw.split("[\\s,，、;；/]+")) {
            String part = token.trim();
            if (part.length() < 2 || part.equals(kw) || part.equals(tail)) {
                continue;
            }
            rooms = queryRooms(part);
            if (!rooms.isEmpty()) {
                return new RoomMatch(rooms, part);
            }
        }
        return new RoomMatch(List.of(), kw);
    }

    private List<HouseRoom> queryRooms(String kw) {
        Set<Long> buildingIds = StringUtils.hasText(kw) ? buildingIdsOfProjects(kw) : Set.of();
        return houseRoomMapper.selectList(new LambdaQueryWrapper<HouseRoom>()
                .eq(HouseRoom::getDeletedFlag, NOT_DELETED)
                .and(StringUtils.hasText(kw), wrapper -> {
                    wrapper.like(HouseRoom::getFullAddress, kw);
                    if (!buildingIds.isEmpty()) {
                        wrapper.or().in(HouseRoom::getBuildingId, buildingIds);
                    }
                })
                .orderByAsc(HouseRoom::getId)
                .last("LIMIT " + CANDIDATE_LIMIT));
    }

    /** 项目名/坐落命中的楼盘 → 幢 ID，用于把"楼盘名"这种问法翻译成房屋查询条件。 */
    private Set<Long> buildingIdsOfProjects(String kw) {
        List<HouseProject> projects = queryProjects(kw);
        if (projects.isEmpty()) {
            return Set.of();
        }
        Set<Long> projectIds = projects.stream().map(HouseProject::getId).collect(Collectors.toSet());
        return houseBuildingMapper.selectList(new LambdaQueryWrapper<HouseBuilding>()
                        .eq(HouseBuilding::getDeletedFlag, NOT_DELETED)
                        .in(HouseBuilding::getProjectId, projectIds))
                .stream()
                .map(HouseBuilding::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    private List<HouseView> toHouseViews(List<HouseRoom> rooms) {
        if (rooms.isEmpty()) {
            return List.of();
        }
        Set<Long> buildingIds = rooms.stream()
                .map(HouseRoom::getBuildingId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, HouseBuilding> buildings = loadByIds(buildingIds,
                ids -> houseBuildingMapper.selectBatchIds(ids), HouseBuilding::getId);

        Set<Long> projectIds = buildings.values().stream()
                .map(HouseBuilding::getProjectId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, HouseProject> projects = loadByIds(projectIds,
                ids -> houseProjectMapper.selectBatchIds(ids), HouseProject::getId);

        List<HouseView> views = new ArrayList<>(rooms.size());
        for (HouseRoom room : rooms) {
            HouseBuilding building = buildings.get(room.getBuildingId());
            HouseProject project = building == null ? null : projects.get(building.getProjectId());
            views.add(new HouseView(
                    String.valueOf(room.getId()),
                    project == null ? null : project.getProjectName(),
                    building == null ? null : building.getBuildingNo(),
                    room.getRoomNo(),
                    room.getFullAddress(),
                    room.getBuildingArea(),
                    room.getReferenceUnitPrice(),
                    room.getPlannedUsage(),
                    room.getActiveSubscriptionId() == null,
                    room.getRoomType(),
                    totalPriceWan(room.getBuildingArea(), room.getReferenceUnitPrice())));
        }
        return views;
    }

    private boolean matches(HouseView view, BigDecimal maxTotalPriceWan,
                            BigDecimal minArea, BigDecimal maxArea, String roomType) {
        if (maxTotalPriceWan != null
                && (view.totalPriceWan() == null || view.totalPriceWan().compareTo(maxTotalPriceWan) > 0)) {
            return false;
        }
        if (minArea != null && (view.buildingArea() == null || view.buildingArea().compareTo(minArea) < 0)) {
            return false;
        }
        if (maxArea != null && (view.buildingArea() == null || view.buildingArea().compareTo(maxArea) > 0)) {
            return false;
        }
        return !StringUtils.hasText(roomType) || sameLayout(view.roomType(), roomType);
    }

    /** 条件没命中时挑几套最接近的：优先同居室数，其次总价从低到高，且必须可售。 */
    private List<HouseView> pickSimilar(List<HouseView> all, String roomType) {
        Comparator<HouseView> byPrice = Comparator.comparing(
                HouseView::totalPriceWan, Comparator.nullsLast(Comparator.naturalOrder()));
        List<HouseView> available = all.stream().filter(HouseView::available).toList();
        if (StringUtils.hasText(roomType)) {
            List<HouseView> sameRoomCount = available.stream()
                    .filter(view -> sameRoomCount(view.roomType(), roomType))
                    .sorted(byPrice)
                    .limit(3)
                    .toList();
            if (!sameRoomCount.isEmpty()) {
                return sameRoomCount;
            }
        }
        return available.stream().sorted(byPrice).limit(3).toList();
    }

    /** 户型比较：去空白后互相包含即视为同一户型；"3室1厅2卫"与"3室2厅2卫"不算。 */
    private static boolean sameLayout(String actual, String wanted) {
        if (!StringUtils.hasText(actual) || !StringUtils.hasText(wanted)) {
            return false;
        }
        String a = normalizeLayout(actual);
        String w = normalizeLayout(wanted);
        return a.contains(w) || w.contains(a);
    }

    private static boolean sameRoomCount(String actual, String wanted) {
        String a = roomCount(actual);
        String w = roomCount(wanted);
        return a != null && a.equals(w);
    }

    private static String roomCount(String layout) {
        if (!StringUtils.hasText(layout)) {
            return null;
        }
        Matcher matcher = Pattern.compile("(\\d+)\\s*室").matcher(layout);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String normalizeLayout(String layout) {
        return layout.replaceAll("\\s+", "");
    }

    /** 总价（万元）= 建筑面积 × 参考单价 / 10000，保留 1 位小数；缺价返回 null，不猜。 */
    private static BigDecimal totalPriceWan(BigDecimal area, BigDecimal unitPrice) {
        if (area == null || unitPrice == null) {
            return null;
        }
        return area.multiply(unitPrice).divide(BigDecimal.valueOf(10000), 1, RoundingMode.HALF_UP);
    }


    /**
     * 按区域/板块/楼盘名查询在售楼盘及其价格、面积区间。
     * 关键字先整体匹配；匹配不到时退化为"末段"匹配（"南京市江宁区科技东路联发云启" -> "联发云启"），
     * 让模型不必猜客户到底想搜哪一段。
     */
    public List<ProjectView> searchProjects(String keyword) {
        String kw = trim(keyword);
        List<HouseProject> projects = queryProjects(kw);
        if (projects.isEmpty() && StringUtils.hasText(kw)) {
            String tail = tailSegment(kw);
            if (!tail.equals(kw)) {
                projects = queryProjects(tail);
            }
        }
        if (projects.isEmpty()) {
            return List.of();
        }

        Set<Long> projectIds = projects.stream().map(HouseProject::getId).collect(Collectors.toSet());

        Set<Long> developerIds = projects.stream()
                .map(HouseProject::getDeveloperId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, OrgUnit> developers = loadByIds(developerIds,
                ids -> orgUnitMapper.selectBatchIds(ids), OrgUnit::getId);

        List<HouseBuilding> buildings = houseBuildingMapper.selectList(new LambdaQueryWrapper<HouseBuilding>()
                .eq(HouseBuilding::getDeletedFlag, NOT_DELETED)
                .in(HouseBuilding::getProjectId, projectIds));
        Map<Long, Long> projectByBuilding = buildings.stream()
                .filter(building -> building.getId() != null && building.getProjectId() != null)
                .collect(Collectors.toMap(HouseBuilding::getId, HouseBuilding::getProjectId, (a, b) -> a));

        List<HouseRoom> rooms = projectByBuilding.isEmpty() ? List.of()
                : houseRoomMapper.selectList(new LambdaQueryWrapper<HouseRoom>()
                .eq(HouseRoom::getDeletedFlag, NOT_DELETED)
                .in(HouseRoom::getBuildingId, projectByBuilding.keySet()));

        Map<Long, List<HouseRoom>> roomsByProject = new HashMap<>();
        for (HouseRoom room : rooms) {
            Long projectId = projectByBuilding.get(room.getBuildingId());
            if (projectId != null) {
                roomsByProject.computeIfAbsent(projectId, key -> new ArrayList<>()).add(room);
            }
        }

        List<ProjectView> views = new ArrayList<>(projects.size());
        for (HouseProject project : projects) {
            List<HouseRoom> projectRooms = roomsByProject.getOrDefault(project.getId(), List.of());
            OrgUnit developer = project.getDeveloperId() == null ? null : developers.get(project.getDeveloperId());
            views.add(new ProjectView(
                    project.getProjectName(),
                    project.getLocation(),
                    developer == null ? null : developer.getFullName(),
                    projectRooms.size(),
                    (int) projectRooms.stream().filter(room -> room.getActiveSubscriptionId() == null).count(),
                    minOf(projectRooms, HouseRoom::getReferenceUnitPrice),
                    maxOf(projectRooms, HouseRoom::getReferenceUnitPrice),
                    minOf(projectRooms, HouseRoom::getBuildingArea),
                    maxOf(projectRooms, HouseRoom::getBuildingArea),
                    minOf(projectRooms, room -> totalPriceWan(room.getBuildingArea(), room.getReferenceUnitPrice())),
                    maxOf(projectRooms, room -> totalPriceWan(room.getBuildingArea(), room.getReferenceUnitPrice()))));
        }
        return views;
    }

    private List<HouseProject> queryProjects(String kw) {
        return houseProjectMapper.selectList(new LambdaQueryWrapper<HouseProject>()
                .eq(HouseProject::getDeletedFlag, NOT_DELETED)
                .and(StringUtils.hasText(kw), wrapper -> wrapper
                        .like(HouseProject::getProjectName, kw)
                        .or()
                        .like(HouseProject::getLocation, kw))
                .orderByAsc(HouseProject::getId)
                .last("LIMIT " + LIMIT));
    }

    private static final Pattern ADDRESS_SEPARATOR =
            Pattern.compile("[省市区县镇乡街道号弄幢栋单元\\s]+");

    private String tailSegment(String keyword) {
        String[] parts = ADDRESS_SEPARATOR.split(keyword);
        for (int i = parts.length - 1; i >= 0; i--) {
            String part = parts[i].trim();
            if (part.length() >= 2) {
                return part;
            }
        }
        return keyword;
    }

    private BigDecimal minOf(List<HouseRoom> rooms, Function<HouseRoom, BigDecimal> getter) {
        return rooms.stream().map(getter).filter(Objects::nonNull).min(BigDecimal::compareTo).orElse(null);
    }

    private BigDecimal maxOf(List<HouseRoom> rooms, Function<HouseRoom, BigDecimal> getter) {
        return rooms.stream().map(getter).filter(Objects::nonNull).max(BigDecimal::compareTo).orElse(null);
    }

    /**
     * 按关键字查询个人客户。
     *
     * @param phoneVisible 是否返回手机号明文；由调用方按 {@code data:person:phone:read}
     *                     权限点显式传入，默认应传 {@code false}
     */
    public List<PersonView> searchPersons(String keyword, boolean phoneVisible) {
        String kw = trim(keyword);
        List<Person> persons = personMapper.selectList(new LambdaQueryWrapper<Person>()
                .eq(Person::getDeletedFlag, NOT_DELETED)
                .and(StringUtils.hasText(kw), wrapper -> wrapper
                        .like(Person::getFullName, kw)
                        .or()
                        .eq(Person::getIdNo, kw))
                .orderByAsc(Person::getId)
                .last("LIMIT " + LIMIT));
        if (persons.isEmpty()) {
            return List.of();
        }

        Set<Long> personIds = persons.stream().map(Person::getId).collect(Collectors.toSet());
        List<PersonContact> contacts = personContactMapper.selectList(new LambdaQueryWrapper<PersonContact>()
                .eq(PersonContact::getDeletedFlag, NOT_DELETED)
                .in(PersonContact::getPersonId, personIds)
                .orderByAsc(PersonContact::getId));
        Map<Long, String> phoneByPerson = new HashMap<>();
        for (PersonContact contact : contacts) {
            phoneByPerson.putIfAbsent(contact.getPersonId(), contact.getContactValue());
        }

        List<PersonView> views = new ArrayList<>(persons.size());
        for (Person person : persons) {
            views.add(new PersonView(
                    String.valueOf(person.getId()),
                    person.getFullName(),
                    maskIdNo(person.getIdNo()),
                    phoneOf(phoneByPerson.get(person.getId()), phoneVisible)));
        }
        return views;
    }

    public List<OrgView> searchOrgs(String keyword) {
        String kw = trim(keyword);
        List<OrgUnit> units = orgUnitMapper.selectList(new LambdaQueryWrapper<OrgUnit>()
                .eq(OrgUnit::getDeletedFlag, NOT_DELETED)
                .like(StringUtils.hasText(kw), OrgUnit::getFullName, kw)
                .orderByAsc(OrgUnit::getId)
                .last("LIMIT " + LIMIT));
        return units.stream()
                .map(unit -> new OrgView(
                        String.valueOf(unit.getId()),
                        unit.getUnitType(),
                        unitTypeText(unit.getUnitType()),
                        unit.getFullName(),
                        unit.getIdNo(),
                        unit.getContact()))
                .toList();
    }

    /**
     * 按 ID 列表批量查询房屋（供认购预览用）。
     */
    public List<HouseView> searchHousesByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<HouseRoom> rooms = houseRoomMapper.selectBatchIds(ids);
        if (rooms.isEmpty()) {
            return List.of();
        }
        return toHouseViews(rooms);
    }

    /**
     * 按 ID 列表批量查询个人客户（供认购预览用）。
     *
     * @param phoneVisible 是否返回手机号明文；由调用方按 {@code data:person:phone:read} 权限点决定
     */
    public List<PersonView> searchPersonsByIds(List<Long> ids, boolean phoneVisible) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Person> persons = personMapper.selectBatchIds(ids);
        if (persons.isEmpty()) {
            return List.of();
        }
        Set<Long> personIds = persons.stream().map(Person::getId).collect(Collectors.toSet());
        List<PersonContact> contacts = personContactMapper.selectList(new LambdaQueryWrapper<PersonContact>()
                .eq(PersonContact::getDeletedFlag, NOT_DELETED)
                .in(PersonContact::getPersonId, personIds)
                .orderByAsc(PersonContact::getId));
        Map<Long, String> phoneByPerson = new HashMap<>();
        for (PersonContact contact : contacts) {
            phoneByPerson.putIfAbsent(contact.getPersonId(), contact.getContactValue());
        }
        List<PersonView> views = new ArrayList<>(persons.size());
        for (Person person : persons) {
            views.add(new PersonView(
                    String.valueOf(person.getId()),
                    person.getFullName(),
                    maskIdNo(person.getIdNo()),
                    phoneOf(phoneByPerson.get(person.getId()), phoneVisible)));
        }
        return views;
    }

    /**
     * 按 ID 列表批量查询单位（供认购预览用）。
     */
    public List<OrgView> searchOrgsByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<OrgUnit> units = orgUnitMapper.selectBatchIds(ids);
        return units.stream()
                .map(unit -> new OrgView(
                        String.valueOf(unit.getId()),
                        unit.getUnitType(),
                        unitTypeText(unit.getUnitType()),
                        unit.getFullName(),
                        unit.getIdNo(),
                        unit.getContact()))
                .toList();
    }

    private String unitTypeText(Integer unitType) {
        if (unitType == null) {
            return "未知";
        }
        return switch (unitType) {
            case 1 -> "开发企业";
            case 2 -> "物业";
            case 3 -> "中介";
            default -> "其他";
        };
    }

    /**
     * 证件号掩码：统一走 {@link PiiMasker}（前 6 后 4，与日志脱敏同一口径）。
     * 旧实现固定 10 个星号，18 位身份证会露出 8 位生日段，属于脱敏不彻底。
     */
    private String maskIdNo(String idNo) {
        return PiiMasker.mask(idNo);
    }

    /** 手机号按权限决定明文或掩码；掩码规则与日志脱敏共用 {@link PiiMasker}，避免两套口径。 */
    private String phoneOf(String phone, boolean phoneVisible) {
        return phoneVisible ? phone : PiiMasker.maskPhone(phone);
    }

    private String trim(String value) {
        return value == null ? null : value.trim();
    }

    private <T> Map<Long, T> loadByIds(Collection<Long> ids,
                                       java.util.function.Function<Collection<Long>, List<T>> loader,
                                       java.util.function.Function<T, Long> idGetter) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        return loader.apply(ids).stream().collect(Collectors.toMap(idGetter, item -> item, (a, b) -> a));
    }
}
