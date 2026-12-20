package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DashScopeAsrUtilsTest {

  private static final String NATIVE_URL =
      "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation";

  @TempDir Path directory;

  @Test
  void selectsProtocolFromTheConfiguredUrl() {
    // 原生协议：路径以 /api/v1/services/ 开头
    assertTrue(DashScopeAsrUtils.isNativeEndpoint(NATIVE_URL));
    assertTrue(
        DashScopeAsrUtils.isNativeEndpoint(
            "https://dashscope.aliyuncs.com/api/v1/services/audio/asr/transcription"));
    // OpenAI 兼容的 multipart 端点（SiliconFlow、CI stub）必须继续走原实现
    assertFalse(
        DashScopeAsrUtils.isNativeEndpoint("https://api.siliconflow.cn/v1/audio/transcriptions"));
    assertFalse(DashScopeAsrUtils.isNativeEndpoint("http://127.0.0.1:18997/transcribe"));
    assertFalse(DashScopeAsrUtils.isNativeEndpoint(null));
    assertFalse(DashScopeAsrUtils.isNativeEndpoint("  "));
    assertFalse(DashScopeAsrUtils.isNativeEndpoint("not a url at all"));
  }

  @Test
  void flagsTheDashScopeCompatibleAudioUrlThatAlwaysReturns404() {
    assertTrue(
        DashScopeAsrUtils.isUnsupportedCompatibleAudioUrl(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/audio/transcriptions"));
    // 正常路径不该被误报
    assertFalse(DashScopeAsrUtils.isUnsupportedCompatibleAudioUrl(NATIVE_URL));
    assertFalse(
        DashScopeAsrUtils.isUnsupportedCompatibleAudioUrl(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings"));
    assertFalse(
        DashScopeAsrUtils.isUnsupportedCompatibleAudioUrl(
            "https://api.siliconflow.cn/v1/audio/transcriptions"));
    assertFalse(DashScopeAsrUtils.isUnsupportedCompatibleAudioUrl(null));
  }

  @Test
  void parsesEveryResponseShapeTheNativeApiIsKnownToReturn() {
    // content 是数组：[{"text": "..."}]
    assertEquals(
        "第一段。第二段。",
        DashScopeAsrUtils.parseTranscript(
            """
            {"output":{"choices":[{"finish_reason":"stop","message":{"role":"assistant",
             "content":[{"text":"第一段。"},{"text":"第二段。"}]}}]},
             "usage":{"input_tokens":10},"request_id":"r"}
            """));
    // content 是纯字符串
    assertEquals(
        "纯文本转写",
        DashScopeAsrUtils.parseTranscript(
            """
            {"output":{"choices":[{"message":{"role":"assistant","content":"纯文本转写"}}]}}
            """));
    // 旧结构：output.text
    assertEquals(
        "旧结构转写",
        DashScopeAsrUtils.parseTranscript(
            """
            {"output":{"text":"旧结构转写"},"request_id":"r"}
            """));
    // 取不到文本时返回 null，由上层判为「返回空文本」而不是抛异常
    assertNull(DashScopeAsrUtils.parseTranscript("{\"output\":{\"choices\":[]}}"));
    assertNull(DashScopeAsrUtils.parseTranscript("{\"code\":\"InvalidApiKey\"}"));
    assertNull(DashScopeAsrUtils.parseTranscript(""));
    assertNull(DashScopeAsrUtils.parseTranscript(null));
    assertNull(DashScopeAsrUtils.parseTranscript("<html>not json</html>"));
  }

  @Test
  void postsBase64AudioAndMapsHttpStatusToTheSharedRetrySemantics() throws Exception {
    Path audio = directory.resolve("audio_000.mp3");
    byte[] payload = new byte[] {1, 2, 3, 4, 5};
    Files.write(audio, payload);

    AtomicReference<String> seenAuth = new AtomicReference<>();
    AtomicReference<String> seenBody = new AtomicReference<>();
    AtomicInteger status = new AtomicInteger(200);
    AtomicReference<String> response = new AtomicReference<>("");

    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/services/aigc/multimodal-generation/generation",
        exchange -> {
          seenAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
          seenBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] out = response.get().getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status.get(), out.length);
          try (OutputStream body = exchange.getResponseBody()) {
            body.write(out);
          }
        });
    server.start();
    try {
      String url =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/api/v1/services/aigc/multimodal-generation/generation";
      var asr =
          new DashScopeAsrUtils(
              new OkHttpClient(), url, "fixture-key", "qwen-audio-3.1-asr-flash-message");
      long deadline = System.nanoTime() + 30_000_000_000L;

      // 200：请求体形状 + 文本解析
      response.set(
          "{\"output\":{\"choices\":[{\"message\":{\"content\":[{\"text\":\" 转写结果 \"}]}}]}}");
      assertEquals("转写结果", asr.transcribe(audio.toFile(), deadline).trim());
      assertEquals("Bearer fixture-key", seenAuth.get());
      JSONObject sent = JSON.parseObject(seenBody.get());
      assertEquals("qwen-audio-3.1-asr-flash-message", sent.getString("model"));
      JSONObject message = sent.getJSONObject("input").getJSONArray("messages").getJSONObject(0);
      assertEquals("user", message.getString("role"));
      String dataUri = message.getJSONArray("content").getJSONObject(0).getString("audio");
      assertTrue(dataUri.startsWith("data:"), dataUri);
      assertArrayEquals(
          payload, Base64.getDecoder().decode(dataUri.substring(dataUri.indexOf(',') + 1)));

      // 401：请求本身不合法 → IllegalArgumentException（上层按永久失败收敛，不重试）
      status.set(401);
      response.set("{\"code\":\"InvalidApiKey\",\"message\":\"No API-key provided.\"}");
      var rejected =
          assertThrows(
              IllegalArgumentException.class, () -> asr.transcribe(audio.toFile(), deadline));
      assertTrue(rejected.getMessage().contains("401"), rejected.getMessage());
      assertTrue(rejected.getMessage().contains("InvalidApiKey"), rejected.getMessage());

      // 500 / 429：瞬态 → IOException（上层重投）
      status.set(500);
      response.set("{\"code\":\"InternalError\"}");
      assertThrows(IOException.class, () -> asr.transcribe(audio.toFile(), deadline));
      status.set(429);
      response.set("{\"code\":\"Throttling\"}");
      assertThrows(IOException.class, () -> asr.transcribe(audio.toFile(), deadline));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rejectsAnEmptyLocalSegmentAsAnUnexpectedState() throws Exception {
    Path empty = directory.resolve("audio_001.mp3");
    Files.write(empty, new byte[0]);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/services/x";
      var asr =
          new DashScopeAsrUtils(
              new OkHttpClient(), url, "fixture-key", "qwen-audio-3.1-asr-flash-message");
      assertThrows(
          IllegalStateException.class,
          () -> asr.transcribe(empty.toFile(), System.nanoTime() + 5_000_000_000L));
    } finally {
      server.stop(0);
    }
  }
}
