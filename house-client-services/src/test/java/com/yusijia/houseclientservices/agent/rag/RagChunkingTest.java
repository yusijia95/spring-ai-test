package com.yusijia.houseclientservices.agent.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RagIngestionService.chunkMarkdown 纯函数测试：
 * 标题路径提取、超长节按句号切分、overlap 行为、边界情况。
 */
class RagChunkingTest {

    @Test
    void 空输入返回空列表() {
        assertTrue(RagIngestionService.chunkMarkdown(null, 100, 0).isEmpty());
        assertTrue(RagIngestionService.chunkMarkdown("", 100, 0).isEmpty());
        assertTrue(RagIngestionService.chunkMarkdown("   \n  ", 100, 0).isEmpty());
    }

    @Test
    void 前言内容标题路径为空() {
        String md = "这是前言。\n\n# 第一章\n内容A。\n";
        List<RagIngestionService.Chunk> chunks = RagIngestionService.chunkMarkdown(md, 1000, 0);
        assertEquals(2, chunks.size());
        assertEquals("", chunks.get(0).headingPath());
        assertTrue(chunks.get(0).content().contains("前言"));
        assertEquals("第一章", chunks.get(1).headingPath());
        assertTrue(chunks.get(1).content().contains("内容A"));
    }

    @Test
    void 多级标题路径用斜杠拼接() {
        String md = "# 税费\n增值税说明。\n\n## 普通住宅\n普通住宅税率。\n\n## 非普通住宅\n非普通住宅税率。\n";
        List<RagIngestionService.Chunk> chunks = RagIngestionService.chunkMarkdown(md, 1000, 0);
        assertEquals(3, chunks.size());
        assertEquals("税费", chunks.get(0).headingPath());
        assertEquals("税费/普通住宅", chunks.get(1).headingPath());
        assertEquals("税费/非普通住宅", chunks.get(2).headingPath());
    }

    @Test
    void 深层标题作废更深层级() {
        // # A > ## B > ### C 之后出现新的 # D：B、C 都应作废
        String md = "# A\n## B\n### C\nc内容。\n\n# D\nd内容。\n";
        List<RagIngestionService.Chunk> chunks = RagIngestionService.chunkMarkdown(md, 1000, 0);
        assertEquals(2, chunks.size());
        assertEquals("A/B/C", chunks.get(0).headingPath());
        assertEquals("D", chunks.get(1).headingPath());
    }

    @Test
    void 超长节按句号切分() {
        StringBuilder sb = new StringBuilder();
        sb.append("# 长文\n");
        for (int i = 0; i < 80; i++) {
            sb.append("第").append(i).append("句。");
        }
        String md = sb.toString();
        List<RagIngestionService.Chunk> chunks = RagIngestionService.chunkMarkdown(md, 200, 0);
        assertTrue(chunks.size() >= 2, "应切成多片，实际 " + chunks.size());
        for (RagIngestionService.Chunk chunk : chunks) {
            assertEquals("长文", chunk.headingPath());
            assertTrue(chunk.content().length() <= 200 + 50, "单片不应明显超过上限");
        }
        // 拼接后内容无丢失（overlap=0 时）
        String joined = String.join("", chunks.stream().map(RagIngestionService.Chunk::content).toList());
        assertTrue(joined.contains("第0句。"));
        assertTrue(joined.contains("第79句。"));
    }

    @Test
    void overlap让相邻片重叠() {
        StringBuilder sb = new StringBuilder();
        sb.append("# 长文\n");
        for (int i = 0; i < 80; i++) {
            sb.append("第").append(i).append("句。");
        }
        String md = sb.toString();
        List<RagIngestionService.Chunk> noOverlap = RagIngestionService.chunkMarkdown(md, 200, 0);
        List<RagIngestionService.Chunk> withOverlap = RagIngestionService.chunkMarkdown(md, 200, 50);
        // 有 overlap 时总字符数应该更多（相邻片重复覆盖）
        long totalNo = noOverlap.stream().mapToLong(c -> c.content().length()).sum();
        long totalWith = withOverlap.stream().mapToLong(c -> c.content().length()).sum();
        assertTrue(totalWith >= totalNo, "overlap 应使总覆盖字符数不少于无 overlap");
        // 相邻片确有重叠
        if (withOverlap.size() >= 2) {
            String prev = withOverlap.get(0).content();
            String next = withOverlap.get(1).content();
            assertTrue(next.length() > 0 && prev.length() > 0);
            // 第二片开头应是第一片尾部的子串
            String tail = prev.substring(Math.max(0, prev.length() - Math.min(50, prev.length())));
            assertTrue(next.startsWith(tail.trim()) || next.contains(tail.trim()) || tail.contains(next.substring(0, Math.min(30, next.length())).trim()),
                    "相邻片应重叠，prev尾部=" + tail + " next开头=" + next.substring(0, Math.min(60, next.length())));
        }
    }

    @Test
    void 代码井号不误判为标题() {
        // "#include <stdio.h>" 不是标题；"#### 四级" 超出支持范围也不当标题
        String md = "#### 四级标题\n正文。#include 不是标题。\n# 真标题\n内容。\n";
        List<RagIngestionService.Chunk> chunks = RagIngestionService.chunkMarkdown(md, 1000, 0);
        assertEquals(2, chunks.size());
        // 四级标题行是普通正文，与前言合并
        assertEquals("", chunks.get(0).headingPath());
        assertEquals("真标题", chunks.get(1).headingPath());
    }

    @Test
    void 向量字面量格式() {
        String literal = RagIngestionService.toVectorLiteral(new float[]{0.5f, -1.0f, 0.0f});
        assertEquals("[0.5,-1.0,0.0]", literal);
    }

    @Test
    void sha256稳定() {
        assertEquals(RagIngestionService.sha256("abc"), RagIngestionService.sha256("abc"));
        assertEquals(64, RagIngestionService.sha256("abc").length());
        org.junit.jupiter.api.Assertions.assertNotEquals(RagIngestionService.sha256("abc"), RagIngestionService.sha256("abd"));
    }
}
