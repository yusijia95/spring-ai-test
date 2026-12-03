package com.yusijia.houseclientservices.agent;

import com.yusijia.houseclientservices.tool.ToolExecutionContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 回归：远端 MCP 工具不能收到本轮的 {@link ToolContext}。
 * <p>
 * Spring AI 1.1.2 的 {@code SyncMcpToolCallback#call(input, toolContext)} 会把 context 里的所有值
 * 转成 MCP 的 {@code _meta} 再序列化；我们的 context 里放的是 {@link ToolExecutionContext}，
 * Jackson 直接抛 {@code No serializer found for class ...ToolExecutionContext}，
 * 所有百度地图工具调用都会失败，客户只会收到"目前遇到了一些技术问题"。
 */
class ToolRegistryMcpContextTest {

    @Test
    void mcpToolMustNotReceiveInternalToolContext() {
        AtomicReference<ToolContext> seen = new AtomicReference<>();
        ToolCallback fakeMcp = new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return ToolDefinition.builder()
                        .name("map_geocode")
                        .description("test")
                        .inputSchema("{}")
                        .build();
            }

            @Override
            public String call(String toolInput) {
                return call(toolInput, null);
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                seen.set(toolContext);
                return "[{\"type\":\"text\",\"text\":\"{\\\"status\\\":0,\\\"result\\\":"
                        + "{\\\"location\\\":{\\\"lat\\\":32.11,\\\"lng\\\":118.88}}}\"}]";
            }
        };
        ToolContext context = new ToolContext(Map.of(
                ToolExecutionContext.KEY, new ToolExecutionContext(null, "c1")));

        String output = ToolRegistry.wrap(fakeMcp).call("{}", context);

        assertThat(seen.get()).as("MCP 工具不应收到内部 ToolContext").isNull();
        assertThat(output).contains("地理坐标：32.11,118.88");
    }
}
