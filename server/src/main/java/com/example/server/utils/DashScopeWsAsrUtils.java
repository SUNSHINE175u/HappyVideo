package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 阿里云百炼 DashScope WebSocket 实时识别客户端（{@code /api-ws/v1/inference}）。
 *
 * <p>协议是双向流式的：客户端先发 {@code run-task} 声明模型与音频参数，收到 {@code task-started} 后按二进制帧推送音频， 推完发 {@code
 * finish-task}；服务端在推送过程中持续回 {@code result-generated}（同一句话先给中间结果、最后给终稿）， 结束时回 {@code
 * task-finished}，出错回 {@code task-failed}。这与 {@link DashScopeAsrUtils} 的单次 HTTP POST 完全不同，
 * 但异常语义保持一致，所以同样实现 {@link AsrTransport}，由 {@link AliyunAsrUtils} 复用同一套重试与截止时间。
 *
 * <p>{@code format} 与 {@code sample_rate} 必须与真实音频一致：声明错了服务端不会报错，而是按错误的采样率解码， 得到静音或乱码。流水线的分片由
 * SegmentedTranscriptionService 统一压成 16kHz 单声道 MP3， 就是为了让这两个值可以写死在配置里。
 */
public final class DashScopeWsAsrUtils implements AsrTransport {

  private static final Logger log = LoggerFactory.getLogger(DashScopeWsAsrUtils.class);

  /** WebSocket 端点的路径前缀，用于和两种 HTTP 协议区分。 */
  private static final String WS_PATH_PREFIX = "/api-ws/";

  /** 每帧音频字节数，取 DashScope SDK 的取值，约等于 16kHz 单声道 16bit PCM 的 100ms。 */
  private static final int CHUNK_BYTES = 3200;

  /**
   * 超过该值的分片判定为请求本身不合法。okhttp 的 WebSocket 发送缓冲上限是 16MiB，撑爆只会得到 {@code send()} 返回 false，
   * 报错信息里没有真实原因，不如在本地先拦住。流水线的分片是 60 秒 16kHz 单声道 MP3（约 100KB），远低于该上限。
   */
  private static final long MAX_AUDIO_BYTES = 10L * 1024 * 1024;

  /** 正常关闭码，收到 task-finished 后用它关流。 */
  private static final int CLOSE_NORMAL = 1000;

  /** 心跳间隔，用来发现半开连接：服务端不再回帧时，靠它比等到截止时间更早失败。 */
  private static final Duration PING_INTERVAL = Duration.ofSeconds(20);

  /**
   * {@code task-failed} 里值得重投的错误码前缀。DashScope 的错误码是字符串且限流类带层级后缀（如 {@code Throttling.RateQuota}），
   * 因此按前缀匹配。其余（{@code InvalidApiKey}、{@code InvalidParameter}、{@code ModelNotFound}、 {@code
   * Arrearage}）重投多少次都一样，按不可重试处理，与 HTTP 侧「非 429/5xx 不重试」一致。
   */
  private static final Set<String> RETRYABLE_ERROR_PREFIXES =
      Set.of(
          "Throttling",
          "InternalError",
          "ModelServingError",
          "RequestTimeout",
          "SystemError",
          "ServiceUnavailable",
          "ResourceExhausted");

  private final OkHttpClient client;
  private final String url;
  private final String apiKey;
  private final String model;
  private final String format;
  private final int sampleRate;

  DashScopeWsAsrUtils(
      OkHttpClient client, String url, String apiKey, String model, String format, int sampleRate) {
    // 复用调用方的连接池与线程池，只叠加心跳。
    this.client = client.newBuilder().pingInterval(PING_INTERVAL).build();
    this.url = url;
    this.apiKey = apiKey;
    this.model = model;
    this.format = format;
    this.sampleRate = sampleRate;
  }

  /**
   * 该 URL 是否需要走 WebSocket 实时识别协议。scheme 是 {@code ws}/{@code wss}，或路径落在 {@code /api-ws/} 下 ——
   * 后者是为了容忍把 {@code wss://} 写成 {@code https://} 的配置，握手协议是一样的。
   */
  public static boolean isWebSocketEndpoint(String url) {
    URI uri = parse(url);
    if (uri == null) return false;
    String scheme = uri.getScheme();
    if (scheme != null && (scheme.equalsIgnoreCase("ws") || scheme.equalsIgnoreCase("wss"))) {
      return true;
    }
    String path = uri.getPath();
    return path != null && path.startsWith(WS_PATH_PREFIX);
  }

  /** okhttp 的 {@code Request} 只接受 http/https，升级由 {@code newWebSocket} 自己完成，所以先把 scheme 换掉。 */
  static String toHttpUrl(String url) {
    String trimmed = url.trim();
    if (trimmed.regionMatches(true, 0, "wss://", 0, "wss://".length())) {
      return "https://" + trimmed.substring("wss://".length());
    }
    if (trimmed.regionMatches(true, 0, "ws://", 0, "ws://".length())) {
      return "http://" + trimmed.substring("ws://".length());
    }
    return trimmed;
  }

  private static URI parse(String url) {
    if (url == null || url.isBlank()) return null;
    try {
      return new URI(url.trim());
    } catch (URISyntaxException e) {
      log.warn("asr_url_unparseable url={}", url);
      return null;
    }
  }

  @Override
  public String transcribe(File audio, long deadlineNanos) throws IOException {
    long length = audio.length();
    if (length <= 0) throw new IllegalStateException("ASR 音频为空文件: " + audio.getName());
    if (length > MAX_AUDIO_BYTES) {
      throw new IllegalArgumentException(
          "ASR 音频 " + length + " 字节超过 WebSocket 单次上限 " + MAX_AUDIO_BYTES + " 字节");
    }

    String taskId = UUID.randomUUID().toString().replace("-", "");
    Session session = new Session(taskId);
    Request request =
        new Request.Builder()
            .url(toHttpUrl(url))
            .addHeader("Authorization", "Bearer " + apiKey)
            .build();
    WebSocket socket = client.newWebSocket(request, session);
    boolean succeeded = false;
    try {
      session.awaitTaskStarted(deadlineNanos);
      pushAudio(socket, session, audio, deadlineNanos);
      socket.send(finishTaskFrame(taskId));
      String text = session.awaitTranscript(deadlineNanos);
      succeeded = true;
      return text;
    } finally {
      // 成功路径优雅关闭；任何异常都必须 cancel，否则半开的连接会一直占着 okhttp 的读线程。
      if (succeeded) socket.close(CLOSE_NORMAL, null);
      else socket.cancel();
    }
  }

  /**
   * 按帧推送音频。不做限速：实时识别接口按服务端自己的节奏消费发送缓冲，而这里推的是离线文件， 按实时速率推送会让 60 秒音频真的花 60 秒。{@code send()} 返回 false
   * 说明连接已断， 真实原因在服务端回的 {@code task-failed} 里，所以先把它抛出来。
   */
  private void pushAudio(WebSocket socket, Session session, File audio, long deadlineNanos)
      throws IOException {
    try (InputStream in = new BufferedInputStream(Files.newInputStream(audio.toPath()))) {
      byte[] buffer = new byte[CHUNK_BYTES];
      int read;
      while ((read = in.read(buffer)) != -1) {
        if (System.nanoTime() >= deadlineNanos) {
          throw new IllegalStateException("ASR WebSocket 推送音频超时");
        }
        if (!socket.send(ByteString.of(buffer, 0, read))) {
          session.rethrowIfFailed();
          throw new IOException("ASR WebSocket 音频帧发送失败，连接已关闭");
        }
      }
    }
  }

  String runTaskFrame(String taskId) {
    JSONObject header = new JSONObject();
    header.put("action", "run-task");
    header.put("task_id", taskId);
    header.put("streaming", "duplex");
    JSONObject parameters = new JSONObject();
    parameters.put("format", format);
    parameters.put("sample_rate", sampleRate);
    JSONObject payload = new JSONObject();
    payload.put("task_group", "audio");
    payload.put("task", "asr");
    payload.put("function", "recognition");
    payload.put("model", model);
    payload.put("parameters", parameters);
    payload.put("input", new JSONObject());
    payload.put("resources", new JSONArray());
    JSONObject frame = new JSONObject();
    frame.put("header", header);
    frame.put("payload", payload);
    return frame.toJSONString();
  }

  static String finishTaskFrame(String taskId) {
    JSONObject header = new JSONObject();
    header.put("action", "finish-task");
    header.put("task_id", taskId);
    header.put("streaming", "duplex");
    JSONObject payload = new JSONObject();
    payload.put("input", new JSONObject());
    JSONObject frame = new JSONObject();
    frame.put("header", header);
    frame.put("payload", payload);
    return frame.toJSONString();
  }

  /** {@code task-failed} 的错误码与描述在不同实现里可能落在 header、payload 或顶层，逐个兜底。 */
  static Exception taskFailed(JSONObject header, JSONObject root) {
    // root 为 null 时也要给出可读的失败原因：NPE 会把真正的 ASR 错误盖掉。
    JSONObject top = root == null ? new JSONObject() : root;
    JSONObject payload = objectOf(top, "payload");
    String code =
        firstNonBlank(
            header == null ? null : header.getString("error_code"),
            payload == null ? null : payload.getString("code"),
            top.getString("code"));
    String message =
        firstNonBlank(
            header == null ? null : header.getString("error_message"),
            payload == null ? null : payload.getString("message"),
            top.getString("message"));
    String detail =
        "ASR task-failed"
            + (code == null ? "" : " code=" + code)
            + (message == null ? "" : " message=" + truncate(message));
    return isRetryableCode(code) ? new IOException(detail) : new IllegalArgumentException(detail);
  }

  private static String firstNonBlank(String... values) {
    for (String value : values) {
      if (value != null && !value.isBlank()) return value;
    }
    return null;
  }

  static boolean isRetryableCode(String code) {
    // 认不出来的失败按「请求本身不合法」收敛：宁可让一个分片缺失并被上层报出来，也不要整条流水线空转重试。
    if (code == null) return false;
    return RETRYABLE_ERROR_PREFIXES.stream().anyMatch(code::startsWith);
  }

  /** 握手失败时 okhttp 会把 HTTP 响应交给 {@code onFailure}；没有响应则是纯传输层问题。 */
  static Exception transportFailure(Throwable error, Response response) {
    if (response == null) {
      if (error instanceof IOException io) return io;
      if (error instanceof RuntimeException runtime) return runtime;
      return new IllegalStateException("ASR WebSocket 连接失败: " + error, error);
    }
    int status = response.code();
    String body = "";
    try (response) {
      body = response.body() == null ? "" : truncate(response.body().string());
    } catch (Exception ignored) {
      // 拿不到响应体不影响状态码判定。
    }
    // 带上响应体：401 到底是 key 缺失、key 属于别的服务商，还是区域不匹配，只有 body 能区分。
    String detail = "ASR WebSocket 握手失败 HTTP " + status + (body.isBlank() ? "" : " " + body);
    return (status == 429 || status >= 500)
        ? new IOException(detail)
        : new IllegalArgumentException(detail);
  }

  private static JSONObject objectOf(JSONObject root, String key) {
    Object value = root == null ? null : root.get(key);
    return value instanceof JSONObject object ? object : null;
  }

  /** 响应体或错误描述可能很长，只保留开头一段用于定位问题。 */
  private static String truncate(String body) {
    if (body == null || body.isBlank()) return "";
    String trimmed = body.strip();
    return trimmed.length() <= 300 ? trimmed : trimmed.substring(0, 300) + "...";
  }

  /**
   * 累积识别结果。服务端会为同一句话先回若干次中间结果、最后回一次 {@code sentence_end=true} 的终稿， 因此按 {@code sentence_id}
   * 覆盖保存；只回终稿的模型不带 id，则按到达顺序各自成句。 {@link LinkedHashMap} 保证覆盖时不改变首次出现的位置，也就是时间顺序。
   *
   * <p>只在 okhttp 的读线程上写，调用线程在 {@link CountDownLatch} 之后读，可见性由 latch 保证。
   */
  static final class Transcript {
    private final Map<Object, String> sentences = new LinkedHashMap<>();
    private int anonymous;

    void accept(JSONObject payload) {
      JSONObject output = objectOf(payload, "output");
      JSONObject sentence = objectOf(output, "sentence");
      if (sentence == null) return;
      String text = sentence.getString("text");
      if (text == null || text.isBlank()) return;
      Integer id = sentence.getInteger("sentence_id");
      sentences.put(id == null ? "anonymous-" + anonymous++ : id, text);
    }

    /** 没有任何一句时返回 null，由上层判为「返回空文本」。 */
    String text() {
      if (sentences.isEmpty()) return null;
      StringBuilder builder = new StringBuilder();
      for (String sentence : sentences.values()) {
        if (!builder.isEmpty()) builder.append('\n');
        builder.append(sentence);
      }
      return builder.toString();
    }
  }

  /** 一次识别会话：文本帧驱动状态机，音频帧由调用线程推送。 */
  private final class Session extends WebSocketListener {

    /** run-task 与 finish-task 必须用同一个 task_id，否则服务端会把结束帧当成另一个任务拒掉。 */
    private final String taskId;

    private final CountDownLatch started = new CountDownLatch(1);
    private final CountDownLatch finished = new CountDownLatch(1);
    private final AtomicReference<Exception> failure = new AtomicReference<>();
    private final Transcript transcript = new Transcript();

    Session(String taskId) {
      this.taskId = taskId;
    }

    @Override
    public void onOpen(WebSocket socket, Response response) {
      // run-task 必须在连接建立后立刻发；服务端不接受先来的音频帧。
      socket.send(runTaskFrame(taskId));
    }

    @Override
    public void onMessage(WebSocket socket, String text) {
      JSONObject root;
      try {
        root = JSON.parseObject(text);
      } catch (RuntimeException e) {
        log.warn("asr_ws_event_unparseable body={}", truncate(text));
        return;
      }
      String event = eventName(root);
      if (event == null) {
        log.warn("asr_ws_event_missing body={}", truncate(text));
        return;
      }
      switch (event) {
        case "task-started" -> started.countDown();
        case "result-generated" -> transcript.accept(objectOf(root, "payload"));
        // 有些实现不发 task-started 就直接结束，所以这里也要放行等待方，否则会卡到截止时间。
        case "task-finished" -> {
          started.countDown();
          finished.countDown();
        }
        case "task-failed" -> {
          failure.compareAndSet(null, taskFailed(objectOf(root, "header"), root));
          started.countDown();
          finished.countDown();
        }
        default -> log.debug("asr_ws_unhandled_event event={}", event);
      }
    }

    @Override
    public void onMessage(WebSocket socket, ByteString bytes) {
      // 识别结果只以文本帧回来，二进制帧属于协议外。
      log.debug("asr_ws_unexpected_binary_frame bytes={}", bytes.size());
    }

    @Override
    public void onFailure(WebSocket socket, Throwable error, Response response) {
      failure.compareAndSet(null, transportFailure(error, response));
      started.countDown();
      finished.countDown();
    }

    @Override
    public void onClosing(WebSocket socket, int code, String reason) {
      // 服务端在 task-finished 之后会主动关流，回一个 close 把握手补完。
      socket.close(code, reason);
    }

    @Override
    public void onClosed(WebSocket socket, int code, String reason) {
      if (finished.getCount() > 0) {
        failure.compareAndSet(
            null,
            new IllegalStateException("ASR WebSocket 提前关闭 code=" + code + " reason=" + reason));
        started.countDown();
        finished.countDown();
      }
    }

    void awaitTaskStarted(long deadlineNanos) throws IOException {
      await(started, deadlineNanos, "task-started");
      rethrowIfFailed();
    }

    String awaitTranscript(long deadlineNanos) throws IOException {
      await(finished, deadlineNanos, "task-finished");
      rethrowIfFailed();
      return transcript.text();
    }

    void rethrowIfFailed() throws IOException {
      Exception error = failure.get();
      if (error == null) return;
      if (error instanceof IOException io) throw io;
      if (error instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(error.getMessage(), error);
    }

    /**
     * 等待服务端事件。超时与中断都按 {@link IllegalStateException} 抛出，与 multipart 实现里 CompletableFuture 的截止时间语义一致：
     * 这是「外层预算耗尽」，不是可以靠重投变好的抖动。socket 由 transcribe 的 finally 负责 cancel。
     */
    private void await(CountDownLatch latch, long deadlineNanos, String what) {
      long remaining = deadlineNanos - System.nanoTime();
      if (remaining <= 0) {
        throw new IllegalStateException("ASR WebSocket 等待 " + what + " 超时：预算已耗尽");
      }
      try {
        if (!latch.await(remaining, TimeUnit.NANOSECONDS)) {
          throw new IllegalStateException("ASR WebSocket 等待 " + what + " 超时");
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("ASR WebSocket 中断", e);
      }
    }
  }

  private static String eventName(JSONObject root) {
    JSONObject header = objectOf(root, "header");
    return header == null ? null : header.getString("event");
  }
}
