package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okio.ByteString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DashScopeWsAsrUtilsTest {

  private static final String WS_URL = "wss://dashscope.aliyuncs.com/api-ws/v1/inference";
  private static final String MODEL = "qwen-audio-3.1-asr-flash-message";

  @TempDir Path directory;

  @Test
  void selectsTheWebSocketProtocolFromTheConfiguredUrl() {
    assertTrue(DashScopeWsAsrUtils.isWebSocketEndpoint(WS_URL));
    assertTrue(
        DashScopeWsAsrUtils.isWebSocketEndpoint(
            "wss://cn-beijing.maas.qianwenaiapi.com/api-ws/v1/inference"));
    // 把 wss 写成 https 也要认出来：握手协议是一样的，toHttpUrl 会原样保留。
    assertTrue(
        DashScopeWsAsrUtils.isWebSocketEndpoint(
            "https://dashscope.aliyuncs.com/api-ws/v1/inference"));
    // 两种 HTTP 协议不能被误判成 WebSocket
    assertFalse(
        DashScopeWsAsrUtils.isWebSocketEndpoint(
            "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"));
    assertFalse(
        DashScopeWsAsrUtils.isWebSocketEndpoint(
            "https://api.siliconflow.cn/v1/audio/transcriptions"));
    assertFalse(DashScopeWsAsrUtils.isWebSocketEndpoint("http://127.0.0.1:18997/transcribe"));
    assertFalse(DashScopeWsAsrUtils.isWebSocketEndpoint(null));
    assertFalse(DashScopeWsAsrUtils.isWebSocketEndpoint("  "));
    assertFalse(DashScopeWsAsrUtils.isWebSocketEndpoint("not a url at all"));
  }

  @Test
  void rewritesTheWsSchemeBecauseOkHttpOnlyAcceptsHttp() {
    // okhttp 的 Request 只接受 http/https，升级由 newWebSocket 完成
    assertEquals(
        "https://dashscope.aliyuncs.com/api-ws/v1/inference",
        DashScopeWsAsrUtils.toHttpUrl(WS_URL));
    assertEquals(
        "http://127.0.0.1:8080/api-ws/v1/inference",
        DashScopeWsAsrUtils.toHttpUrl("ws://127.0.0.1:8080/api-ws/v1/inference"));
    assertEquals(
        "https://example.com/api-ws/v1/inference",
        DashScopeWsAsrUtils.toHttpUrl("WSS://example.com/api-ws/v1/inference"));
    // 已经是 http(s) 的原样返回
    assertEquals("https://example.com/x", DashScopeWsAsrUtils.toHttpUrl(" https://example.com/x "));
  }

  @Test
  void runTaskDeclaresTheAudioParametersTheSegmentsActuallyHave() {
    var asr =
        new DashScopeWsAsrUtils(new OkHttpClient(), WS_URL, "fixture-key", MODEL, "mp3", 16000);
    JSONObject frame = JSON.parseObject(asr.runTaskFrame("task-1"));
    JSONObject header = frame.getJSONObject("header");
    assertEquals("run-task", header.getString("action"));
    assertEquals("task-1", header.getString("task_id"));
    assertEquals("duplex", header.getString("streaming"));
    JSONObject payload = frame.getJSONObject("payload");
    assertEquals("audio", payload.getString("task_group"));
    assertEquals("asr", payload.getString("task"));
    assertEquals("recognition", payload.getString("function"));
    assertEquals(MODEL, payload.getString("model"));
    assertEquals("mp3", payload.getJSONObject("parameters").getString("format"));
    assertEquals(16000, payload.getJSONObject("parameters").getIntValue("sample_rate"));

    JSONObject finish = JSON.parseObject(DashScopeWsAsrUtils.finishTaskFrame("task-1"));
    assertEquals("finish-task", finish.getJSONObject("header").getString("action"));
    assertEquals("task-1", finish.getJSONObject("header").getString("task_id"));
  }

  @Test
  void keepsTheLastTextPerSentenceAndPreservesArrivalOrder() {
    var transcript = new DashScopeWsAsrUtils.Transcript();
    // 同一句先回中间结果、再回终稿：只保留终稿
    transcript.accept(sentence(0, "今天", false));
    transcript.accept(sentence(0, "今天天气不错。", true));
    transcript.accept(sentence(1, "第二句。", true));
    assertEquals("今天天气不错。\n第二句。", transcript.text());

    // 不带 sentence_id 的实现（只回终稿）按到达顺序各自成句，不能相互覆盖
    var anonymous = new DashScopeWsAsrUtils.Transcript();
    anonymous.accept(sentence(null, "第一句。", true));
    anonymous.accept(sentence(null, "第二句。", true));
    assertEquals("第一句。\n第二句。", anonymous.text());

    // 取不到内容时返回 null，由上层判为「返回空文本」
    assertNull(new DashScopeWsAsrUtils.Transcript().text());
    var blank = new DashScopeWsAsrUtils.Transcript();
    blank.accept(sentence(null, "   ", true));
    assertNull(blank.text());
    var malformed = new DashScopeWsAsrUtils.Transcript();
    malformed.accept(null);
    malformed.accept(JSON.parseObject("{}"));
    malformed.accept(JSON.parseObject("{\"output\":{}}"));
    assertNull(malformed.text());
  }

  @Test
  void mapsTaskFailedCodesToTheSharedRetrySemantics() {
    assertTrue(DashScopeWsAsrUtils.isRetryableCode("Throttling"));
    assertTrue(DashScopeWsAsrUtils.isRetryableCode("Throttling.RateQuota"));
    assertTrue(DashScopeWsAsrUtils.isRetryableCode("InternalError"));
    assertTrue(DashScopeWsAsrUtils.isRetryableCode("ModelServingError"));
    // 鉴权/参数/欠费重投多少次都一样；认不出来的码也按不可重试收敛，避免整条流水线空转
    assertFalse(DashScopeWsAsrUtils.isRetryableCode("InvalidApiKey"));
    assertFalse(DashScopeWsAsrUtils.isRetryableCode("InvalidParameter"));
    assertFalse(DashScopeWsAsrUtils.isRetryableCode("Arrearage"));
    assertFalse(DashScopeWsAsrUtils.isRetryableCode(null));

    // 错误码在 header 里（DashScope 文档的形状）
    var rejected =
        DashScopeWsAsrUtils.taskFailed(
            JSON.parseObject(
                "{\"event\":\"task-failed\",\"error_code\":\"InvalidApiKey\","
                    + "\"error_message\":\"No API-key provided.\"}"),
            JSON.parseObject("{\"payload\":{}}"));
    assertInstanceOf(IllegalArgumentException.class, rejected);
    assertTrue(rejected.getMessage().contains("InvalidApiKey"), rejected.getMessage());
    assertTrue(rejected.getMessage().contains("No API-key provided."), rejected.getMessage());

    // 错误码落在顶层的变体也要认出来
    var throttled =
        DashScopeWsAsrUtils.taskFailed(
            null, JSON.parseObject("{\"code\":\"Throttling.RateQuota\"}"));
    assertInstanceOf(IOException.class, throttled);
  }

  @Test
  void streamsEveryAudioFrameAndReturnsTheTranscript() throws Exception {
    byte[] payload = new byte[10_000];
    for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i % 251);
    Path audio = directory.resolve("audio_000.mp3");
    Files.write(audio, payload);

    FakeDashScope server = new FakeDashScope(List.of("今天天气不错。", "第二句。"), null);
    try (MockWebServer mock = start(server)) {
      var asr =
          new DashScopeWsAsrUtils(
              new OkHttpClient(), wsUrl(mock), "fixture-key", MODEL, "mp3", 16000);
      String text = asr.transcribe(audio.toFile(), System.nanoTime() + 30_000_000_000L);

      assertEquals("今天天气不错。\n第二句。", text);
      // 音频一字节不少地推完（10000 = 3×3200 + 400，最后一帧是余数）
      assertEquals(payload.length, server.audioBytes.get());
      // run-task 与 finish-task 必须是同一个 task_id，否则服务端会当成另一个任务拒掉
      assertEquals(server.runTaskId.get(), server.finishTaskId.get());
      assertNotNull(server.runTaskId.get());
      // 客户端只发这两个控制帧，音频走二进制帧
      assertEquals(2, server.textFrames.size());
      assertTrue(
          server.textFrames.get(0).contains("\"action\":\"run-task\""), server.textFrames.get(0));
      assertTrue(
          server.textFrames.get(1).contains("\"action\":\"finish-task\""),
          server.textFrames.get(1));

      var handshake = mock.takeRequest();
      assertEquals("/api-ws/v1/inference", handshake.getPath());
      assertEquals("Bearer fixture-key", handshake.getHeader("Authorization"));
    }
  }

  @Test
  void surfacesAHandshake401AsANonRetryableRejection() throws Exception {
    Path audio = writeSegment();
    try (MockWebServer mock = new MockWebServer()) {
      mock.start();
      mock.enqueue(
          new MockResponse()
              .setResponseCode(401)
              .setBody("{\"code\":\"InvalidApiKey\",\"message\":\"No API-key provided.\"}"));
      var asr =
          new DashScopeWsAsrUtils(
              new OkHttpClient(), wsUrl(mock), "fixture-key", MODEL, "mp3", 16000);
      var rejected =
          assertThrows(
              IllegalArgumentException.class,
              () -> asr.transcribe(audio.toFile(), System.nanoTime() + 10_000_000_000L));
      assertTrue(rejected.getMessage().contains("401"), rejected.getMessage());
      assertTrue(rejected.getMessage().contains("InvalidApiKey"), rejected.getMessage());
    }
  }

  @Test
  void mapsTaskFailedOntoTheSharedRetrySemantics() throws Exception {
    Path audio = writeSegment();

    // 鉴权失败：不可重试
    try (MockWebServer mock = start(new FakeDashScope(List.of(), "InvalidApiKey"))) {
      var asr =
          new DashScopeWsAsrUtils(
              new OkHttpClient(), wsUrl(mock), "fixture-key", MODEL, "mp3", 16000);
      var rejected =
          assertThrows(
              IllegalArgumentException.class,
              () -> asr.transcribe(audio.toFile(), System.nanoTime() + 10_000_000_000L));
      assertTrue(rejected.getMessage().contains("InvalidApiKey"), rejected.getMessage());
    }

    // 限流：可重试（上层 audioToText 会重投）
    try (MockWebServer mock = start(new FakeDashScope(List.of(), "Throttling.RateQuota"))) {
      var asr =
          new DashScopeWsAsrUtils(
              new OkHttpClient(), wsUrl(mock), "fixture-key", MODEL, "mp3", 16000);
      assertThrows(
          IOException.class,
          () -> asr.transcribe(audio.toFile(), System.nanoTime() + 10_000_000_000L));
    }
  }

  @Test
  void aliyunAsrUtilsRoutesAWssUrlThroughTheWebSocketTransport() throws Exception {
    Path audio = writeSegment();
    FakeDashScope server = new FakeDashScope(List.of("整条链路通了。"), null);
    try (MockWebServer mock = start(server)) {
      // 项目里没有 @SpringBootTest，协议选择这条链路只能在这里覆盖：
      // AliyunAsrUtils 构造时按 URL 选传输实现，audioToText 再套上重试与截止时间。
      var asr = new AliyunAsrUtils("fixture-key", wsUrl(mock), MODEL, "mp3", 16000);
      assertEquals("整条链路通了。", asr.audioToText(audio.toString()));
      assertEquals(audio.toFile().length(), server.audioBytes.get());
    }
  }

  @Test
  void doesNotRetryARejectedHandshake() throws Exception {
    Path audio = writeSegment();
    try (MockWebServer mock = new MockWebServer()) {
      mock.start();
      mock.enqueue(
          new MockResponse()
              .setResponseCode(401)
              .setBody("{\"code\":\"InvalidApiKey\",\"message\":\"No API-key provided.\"}"));
      var asr = new AliyunAsrUtils("fixture-key", wsUrl(mock), MODEL, "mp3", 16000);
      assertThrows(IllegalArgumentException.class, () -> asr.audioToText(audio.toString()));
      // 鉴权失败重投多少次都一样：只该打一次，否则整条流水线会被空转拖死
      assertEquals(1, mock.getRequestCount());
    }
  }

  @Test
  void givesUpWhenTheServerNeverStartsTheTask() throws Exception {
    Path audio = writeSegment();
    // 只接受升级、什么都不回：截止时间到了就该收手，而不是挂到外层超时
    try (MockWebServer mock = start(new WebSocketListener() {})) {
      var asr =
          new DashScopeWsAsrUtils(
              new OkHttpClient(), wsUrl(mock), "fixture-key", MODEL, "mp3", 16000);
      var timedOut =
          assertThrows(
              IllegalStateException.class,
              () -> asr.transcribe(audio.toFile(), System.nanoTime() + 200_000_000L));
      assertTrue(timedOut.getMessage().contains("task-started"), timedOut.getMessage());
    }
  }

  @Test
  void rejectsAnEmptyLocalSegmentAsAnUnexpectedState() throws Exception {
    Path empty = directory.resolve("audio_001.mp3");
    Files.write(empty, new byte[0]);
    try (MockWebServer mock = start(new FakeDashScope(List.of("不该被调用"), null))) {
      var asr =
          new DashScopeWsAsrUtils(
              new OkHttpClient(), wsUrl(mock), "fixture-key", MODEL, "mp3", 16000);
      assertThrows(
          IllegalStateException.class,
          () -> asr.transcribe(empty.toFile(), System.nanoTime() + 5_000_000_000L));
    }
  }

  private Path writeSegment() throws IOException {
    Path audio = directory.resolve("segment.mp3");
    Files.write(audio, new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
    return audio;
  }

  private static MockWebServer start(WebSocketListener listener) throws IOException {
    MockWebServer mock = new MockWebServer();
    mock.enqueue(new MockResponse().withWebSocketUpgrade(listener));
    mock.start();
    return mock;
  }

  private static String wsUrl(MockWebServer mock) {
    return "ws://127.0.0.1:" + mock.getPort() + "/api-ws/v1/inference";
  }

  private static JSONObject sentence(Integer id, String text, boolean end) {
    JSONObject sentence = new JSONObject();
    if (id != null) sentence.put("sentence_id", id);
    sentence.put("text", text);
    sentence.put("sentence_end", end);
    JSONObject output = new JSONObject();
    output.put("sentence", sentence);
    JSONObject payload = new JSONObject();
    payload.put("output", output);
    return payload;
  }

  /**
   * DashScope 服务端的最小替身：收到 run-task 回 task-started，收完音频在 finish-task 之后回终稿与 task-finished， 或者按配置回
   * task-failed。中间结果也发一次，验证客户端不会把同一句算两遍。
   */
  private static final class FakeDashScope extends WebSocketListener {

    final List<String> textFrames = Collections.synchronizedList(new ArrayList<>());
    final AtomicLong audioBytes = new AtomicLong();
    final AtomicReference<String> runTaskId = new AtomicReference<>();
    final AtomicReference<String> finishTaskId = new AtomicReference<>();

    private final List<String> sentences;
    private final String failureCode;

    FakeDashScope(List<String> sentences, String failureCode) {
      this.sentences = sentences;
      this.failureCode = failureCode;
    }

    @Override
    public void onMessage(WebSocket socket, String text) {
      textFrames.add(text);
      JSONObject header = JSON.parseObject(text).getJSONObject("header");
      String action = header.getString("action");
      String taskId = header.getString("task_id");
      if ("run-task".equals(action)) {
        runTaskId.set(taskId);
        socket.send(event(taskId, "task-started"));
      } else if ("finish-task".equals(action)) {
        finishTaskId.set(taskId);
        if (failureCode != null) {
          socket.send(
              "{\"header\":{\"task_id\":\""
                  + taskId
                  + "\",\"event\":\"task-failed\",\"error_code\":\""
                  + failureCode
                  + "\",\"error_message\":\"rejected by fixture\"},\"payload\":{}}");
          return;
        }
        for (int i = 0; i < sentences.size(); i++) {
          JSONObject partial = sentencePayload(i, sentences.get(i).substring(0, 1), false);
          socket.send(resultGenerated(taskId, partial));
          socket.send(resultGenerated(taskId, sentencePayload(i, sentences.get(i), true)));
        }
        socket.send(event(taskId, "task-finished"));
      }
    }

    @Override
    public void onMessage(WebSocket socket, ByteString bytes) {
      audioBytes.addAndGet(bytes.size());
    }

    @Override
    public void onClosing(WebSocket socket, int code, String reason) {
      // 真实的 DashScope 会在 task-finished 之后主动关流；这里由客户端先关，必须回一个 close
      // 把关流握手补完，否则连接一直挂着，MockWebServer 关闭时要等到超时。
      socket.close(code, reason);
    }

    @Override
    public void onFailure(WebSocket socket, Throwable error, Response response) {
      // 客户端在拿到 task-finished 后会主动关流，这里不需要处理。
    }

    private static String resultGenerated(String taskId, JSONObject payload) {
      return "{\"header\":{\"task_id\":\""
          + taskId
          + "\",\"event\":\"result-generated\"},\"payload\":"
          + payload.toJSONString()
          + "}";
    }

    private static String event(String taskId, String event) {
      return "{\"header\":{\"task_id\":\""
          + taskId
          + "\",\"event\":\""
          + event
          + "\"},\"payload\":{}}";
    }

    private static JSONObject sentencePayload(int id, String text, boolean end) {
      JSONObject sentence = new JSONObject();
      sentence.put("sentence_id", id);
      sentence.put("text", text);
      sentence.put("sentence_end", end);
      JSONObject output = new JSONObject();
      output.put("sentence", sentence);
      JSONObject payload = new JSONObject();
      payload.put("output", output);
      return payload;
    }
  }
}
