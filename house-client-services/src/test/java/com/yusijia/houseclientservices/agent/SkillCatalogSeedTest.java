package com.yusijia.houseclientservices.agent;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 增量种子与版本互斥的纯逻辑测试（不连库）。
 * <p>
 * 背景：{@code seedFromClasspath} 原来只在"DB 完全没有任何技能"时触发，
 * 导致新增的 classpath 技能（如 knowledge）在有存量数据的环境里永远不入库。
 */
class SkillCatalogSeedTest {

    private static Skill skill(String name) {
        return new Skill(name, "desc-" + name, List.of("tool"), "body", List.of(), 1, "active");
    }

    @Test
    void 只补DB完全没有的技能() {
        List<Skill> classpath = List.of(
                skill("cancel"), skill("knowledge"), skill("projects"));
        // DB 已有 cancel / projects，缺 knowledge
        List<Skill> missing = SkillCatalog.missingNames(List.of("cancel", "projects"), classpath);

        assertEquals(1, missing.size());
        assertEquals("knowledge", missing.get(0).name());
    }

    @Test
    void DB全都有时不需要补() {
        List<Skill> classpath = List.of(skill("cancel"), skill("knowledge"));
        assertTrue(SkillCatalog.missingNames(List.of("cancel", "knowledge"), classpath).isEmpty());
    }

    @Test
    void DB为空时全部都是缺失() {
        List<Skill> classpath = List.of(skill("cancel"), skill("knowledge"));
        assertEquals(2, SkillCatalog.missingNames(List.of(), classpath).size());
    }

    @Test
    void 停用状态的旧技能也算已存在_不会被重复种子() {
        // existingNames 来自 SELECT DISTINCT name（不区分 status），
        // 所以被人工 deactivate 的技能不会因为"不 active"而被当成缺失再种一遍
        List<Skill> classpath = List.of(skill("legacy"));
        assertTrue(SkillCatalog.missingNames(List.of("legacy"), classpath).isEmpty());
    }
}
