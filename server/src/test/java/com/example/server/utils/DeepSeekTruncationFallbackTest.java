package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.AgentState;
import com.example.server.dto.VideoContext;
import com.example.server.service.AgentTelemetry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * deepseek-flash 把 reasoning 与正文算进同一个 max_tokens，reasoning 波动大时会返回 content 为空、 finish_reason=length
 * 的截断响应。这里用桩网关验证：截断后关闭 thinking 重投一次，而不是直接把任务判死。
 */
class DeepSeekTruncationFallbackTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  /** reasoning 吃光额度：正文空串 + finish_reason=length。 */
  private static final String TRUNCATED =
      """
      {"id":"t","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[
        {"index":0,"message":{"role":"assistant","content":"","reasoning_content":"还在推理"},
         "finish_reason":"length"}],
       "usage":{"prompt_tokens":10,"completion_tokens":4096,"total_tokens":4106}}
      """;

  private static final String PLAN_JSON = "{\"understoodGoal\":\"提炼核心结论\",\"tasks\":[\"核对时间戳证据\"]}";

  private static final String PLAN_REPLY = reply(PLAN_JSON, "stop");

  private static final String TOOL_CALL_REPLY =
      """
      {"id":"c","object":"chat.completion","created":1,"model":"deepseek-flash","choices":[
        {"index":0,"message":{"role":"assistant","content":"","tool_calls":[
          {"id":"call_1","type":"function",
           "function":{"name":"searchEvidence","arguments":"{\\"query\\":\\"营收\\"}"}}]},
         "finish_reason":"tool_calls"}],
       "usage":{"prompt_tokens":10,"completion_tokens":8,"total_tokens":18}}
      """;

  private static String reply(String content, String finishReason) {
    return "{\"id\":\"r\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"deepseek-flash\","
        + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":"
        + quote(content)
        + "},\"finish_reason\":\""
        + finishReason
        + "\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":20,\"total_tokens\":30}}";
  }

  private static String quote(String raw) {
    try {
      return JSON.writeValueAsString(raw);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static VideoContext context() {
    return new VideoContext(
        "fixture",
        "goal",
        List.of(new VideoContext.VideoSegment(0, 1000, "本季度营收同比增长百分之十八", null, null)));
  }

  private record Stub(HttpServer server, List<String> bodies) implements AutoCloseable {
    @Override
    public void close() {
      server.stop(0);
    }

    int port() {
      return server.getAddress().getPort();
    }
  }

  /** 按顺序回放响应；请求体全部记录下来供断言。 */
  private static Stub stub(String... replies) throws Exception {
    Deque<String> queue = new ArrayDeque<>(List.of(replies));
    List<String> bodies = Collections.synchronizedList(new java.util.ArrayList<String>());
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String body = queue.isEmpty() ? reply("{}", "stop") : queue.poll();
          byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
          }
        });
    server.setExecutor(null);
    server.start();
    return new Stub(server, bodies);
  }

  private static DeepSeekUtils model(
      Stub stub, boolean fallbackEnabled, ThreadPoolTaskExecutor pool) {
    return model(stub, fallbackEnabled, pool, new AgentTelemetry(null, JSON, null));
  }

  private static DeepSeekUtils model(
      Stub stub, boolean fallbackEnabled, ThreadPoolTaskExecutor pool, AgentTelemetry telemetry) {
    return new DeepSeekUtils(
        "fixture-key",
        "http://127.0.0.1:" + stub.port() + "/v1",
        "deepseek-flash",
        30,
        4096,
        fallbackEnabled,
        0,
        0,
        0,
        500000,
        telemetry,
        JSON,
        pool);
  }

  private static ThreadPoolTaskExecutor pool() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(2);
    executor.setMaxPoolSize(2);
    executor.setQueueCapacity(8);
    executor.initialize();
    return executor;
  }

  private static JsonNode body(List<String> bodies, int index) throws Exception {
    return JSON.readTree(bodies.get(index));
  }

  private static void assertThinkingDisabled(JsonNode request) {
    assertEquals("disabled", request.path("thinking").path("type").asText(), request.toString());
  }

  private static void assertThinkingAbsent(JsonNode request) {
    assertTrue(request.path("thinking").isMissingNode(), request.toString());
  }

  @Test
  void retriesWithThinkingDisabledWhenReasoningEatsTheWholeBudget() throws Exception {
    ThreadPoolTaskExecutor pool = pool();
    AgentTelemetry telemetry = new AgentTelemetry(null, JSON, null);
    telemetry.start(1L, "goal");
    try (Stub stub = stub(TRUNCATED, PLAN_REPLY)) {
      AgentState.AgentPlan plan = model(stub, true, pool, telemetry).plan(context());
      assertEquals("提炼核心结论", plan.understoodGoal());
      assertEquals(List.of("核对时间戳证据"), plan.tasks());

      assertEquals(2, stub.bodies().size(), "截断后只应补投一次");
      JsonNode first = body(stub.bodies(), 0);
      JsonNode second = body(stub.bodies(), 1);
      assertEquals(4096, first.path("max_tokens").asInt());
      assertThinkingAbsent(first);
      // 兜底沿用同一个额度：额度不是问题，reasoning 才是。
      assertEquals(4096, second.path("max_tokens").asInt());
      assertThinkingDisabled(second);
      // 被截断的那次同样计费（10+4096），不能因为兜底成功就绕过 Token 预算；再加上成功那次 10+20。
      assertEquals(4136, telemetry.currentUsage().estimatedTokens());
    } finally {
      telemetry.clear();
      pool.shutdown();
    }
  }

  @Test
  void convergesAsNonRetriableWhenTheFallbackIsTruncatedToo() throws Exception {
    ThreadPoolTaskExecutor pool = pool();
    try (Stub stub = stub(TRUNCATED, TRUNCATED)) {
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, () -> model(stub, true, pool).plan(context()));
      assertEquals(2, stub.bodies().size(), "不可重试的截断不该继续盲投第三次");
      Throwable cause = failure;
      while (cause != null && !(cause instanceof dev.langchain4j.exception.NonRetriableException)) {
        cause = cause.getCause();
      }
      assertNotNull(cause, "截断必须按不可重试收敛，避免 MQ 反复重投");
      // 报错要给出本次真正下发的 max_tokens，而不是只报配置值。
      assertTrue(cause.getMessage().contains("本次 max_tokens=4096"), cause.getMessage());
    } finally {
      pool.shutdown();
    }
  }

  @Test
  void keepsTruncationFatalWhenTheFallbackIsTurnedOff() throws Exception {
    ThreadPoolTaskExecutor pool = pool();
    try (Stub stub = stub(TRUNCATED, PLAN_REPLY)) {
      assertThrows(IllegalStateException.class, () -> model(stub, false, pool).plan(context()));
      assertEquals(1, stub.bodies().size(), "关闭兜底后不得补投");
    } finally {
      pool.shutdown();
    }
  }

  @Test
  void keepsToolSpecificationsOnTheFunctionCallingFallback() throws Exception {
    ThreadPoolTaskExecutor pool = pool();
    ToolSpecification tool =
        ToolSpecification.builder()
            .name("searchEvidence")
            .description("检索视频证据")
            .parameters(
                JsonObjectSchema.builder().addStringProperty("query").required("query").build())
            .build();
    try (Stub stub = stub(TRUNCATED, TOOL_CALL_REPLY, reply("证据显示营收增长。", "stop"))) {
      String answer =
          model(stub, true, pool)
              .chatWithTools(
                  "FOLLOW_UP_RETRIEVAL", "你是检索助手", "营收如何", List.of(tool), args -> "命中 1 条", 3);
      assertEquals("证据显示营收增长。", answer);

      assertEquals(3, stub.bodies().size());
      JsonNode fallback = body(stub.bodies(), 1);
      assertThinkingDisabled(fallback);
      assertEquals(
          "searchEvidence", fallback.path("tools").get(0).path("function").path("name").asText());
      assertThinkingAbsent(body(stub.bodies(), 2));
    } finally {
      pool.shutdown();
    }
  }

  @Test
  void keepsPartialContentInsteadOfReRollingAUsableAnswer() throws Exception {
    ThreadPoolTaskExecutor pool = pool();
    // finish_reason=length 但正文已完整：不该触发兜底重投，白烧一次调用。
    try (Stub stub = stub(reply(PLAN_JSON, "length"), PLAN_REPLY)) {
      AgentState.AgentPlan plan = model(stub, true, pool).plan(context());
      assertEquals("提炼核心结论", plan.understoodGoal());
      assertEquals(1, stub.bodies().size(), "正文可用时不得补投");
      assertThinkingAbsent(body(stub.bodies(), 0));
    } finally {
      pool.shutdown();
    }
  }
}
