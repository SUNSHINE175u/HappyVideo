package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.util.Base64;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 阿里云百炼 DashScope 原生协议的语音识别客户端。
 *
 * <p>DashScope 的 OpenAI 兼容模式没有任何 {@code /audio/*} 端点（实测一律 404），语音识别只能走原生多模态生成接口：音频以 base64 data URI
 * 放进 {@code input.messages}，转写结果在 {@code output.choices[0].message.content} 里。 请求与响应结构都跟 multipart
 * 实现不兼容，因此单独成类，由 {@link AliyunAsrUtils} 按 {@code ai.asr.url} 选择协议， 两套实现共用同一份重试与截止时间逻辑。
 */
public final class DashScopeAsrUtils implements AsrTransport {

  private static final Logger log = LoggerFactory.getLogger(DashScopeAsrUtils.class);

  /** 原生协议的端点路径前缀，用于和 OpenAI 兼容的 multipart 端点区分。 */
  private static final String NATIVE_PATH_PREFIX = "/api/v1/services/";

  /** base64 会把体积放大 4/3，超过该值的分段判定为请求本身不合法。 流水线的分段固定是 60 秒 MP3（约 1MB），远低于该上限。 */
  private static final long MAX_AUDIO_BYTES = 10L * 1024 * 1024;

  /**
   * data URI 前缀。DashScope 文档示例用的是不带 MIME 的 {@code data:;base64,}；若接口报音频格式不支持， 第一处要试的就是补上 {@code
   * data:audio/mpeg;base64,}。
   */
  private static final String DATA_URI_PREFIX = "data:;base64,";

  private final OkHttpClient client;
  private final String url;
  private final String apiKey;
  private final String model;

  DashScopeAsrUtils(OkHttpClient client, String url, String apiKey, String model) {
    this.client = client;
    this.url = url;
    this.apiKey = apiKey;
    this.model = model;
  }

  /** 该 URL 是否需要走 DashScope 原生协议，而不是 OpenAI 兼容的 multipart {@code /audio/transcriptions}。 */
  public static boolean isNativeEndpoint(String url) {
    String path = pathOf(url);
    return path != null && path.startsWith(NATIVE_PATH_PREFIX);
  }

  /** DashScope 兼容模式下不存在音频端点，这是最容易踩的配错：URL 看着像 OpenAI 兼容，实际一律 404。 单独识别出来，好在启动时就给出可执行的提示。 */
  public static boolean isUnsupportedCompatibleAudioUrl(String url) {
    String path = pathOf(url);
    return path != null && path.startsWith("/compatible-mode/") && path.contains("/audio/");
  }

  private static String pathOf(String url) {
    if (url == null || url.isBlank()) return null;
    try {
      return new URI(url).getPath();
    } catch (URISyntaxException e) {
      log.warn("asr_url_unparseable url={}", url);
      return null;
    }
  }

  /**
   * 识别一段音频。异常语义与 multipart 实现保持一致，方便上层复用同一套重试：
   *
   * <ul>
   *   <li>{@link IOException}：429 / 5xx / 网络问题，重投可能变好；
   *   <li>{@link IllegalArgumentException}：4xx，请求本身不合法（鉴权、模型名、音频格式），重投无意义；
   *   <li>{@link IllegalStateException}：本地音频或响应体的意外状态。
   * </ul>
   */
  @Override
  public String transcribe(File audio, long deadlineNanos) throws IOException {
    long length = audio.length();
    if (length <= 0) throw new IllegalStateException("ASR 音频为空文件: " + audio.getName());
    if (length > MAX_AUDIO_BYTES) {
      throw new IllegalArgumentException(
          "ASR 音频 " + length + " 字节超过 DashScope 单次上限 " + MAX_AUDIO_BYTES + " 字节");
    }

    Request request =
        new Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer " + apiKey)
            .post(
                RequestBody.create(
                    buildRequestBody(audio), MediaType.parse("application/json; charset=utf-8")))
            .build();

    Call call = client.newCall(request);
    call.timeout().deadlineNanoTime(deadlineNanos);
    try (Response response = call.execute()) {
      String body = response.body() == null ? "" : response.body().string();
      if (!response.isSuccessful()) {
        if (response.code() == 429 || response.code() >= 500) {
          throw new IOException("ASR transient HTTP " + response.code() + " " + truncate(body));
        }
        throw new IllegalArgumentException(
            "ASR request rejected with HTTP " + response.code() + " " + truncate(body));
      }
      return parseTranscript(body);
    }
  }

  private String buildRequestBody(File audio) throws IOException {
    String encoded = Base64.getEncoder().encodeToString(Files.readAllBytes(audio.toPath()));
    JSONObject audioPart = new JSONObject();
    audioPart.put("audio", DATA_URI_PREFIX + encoded);
    JSONArray content = new JSONArray();
    content.add(audioPart);
    JSONObject userMessage = new JSONObject();
    userMessage.put("role", "user");
    userMessage.put("content", content);
    JSONArray messages = new JSONArray();
    messages.add(userMessage);
    JSONObject input = new JSONObject();
    input.put("messages", messages);
    JSONObject requestBody = new JSONObject();
    requestBody.put("model", model);
    requestBody.put("input", input);
    return requestBody.toJSONString();
  }

  /**
   * 从原生响应里取转写文本。{@code message.content} 在不同模型上可能是字符串，也可能是 {@code [{"text": ...}]} 数组， 两种都要兼容；再退回
   * {@code output.text} 这个旧结构。取不到时返回 null，由上层判为「返回空文本」。
   */
  static String parseTranscript(String body) {
    if (body == null || body.isBlank()) return null;
    JSONObject root;
    try {
      root = JSON.parseObject(body);
    } catch (RuntimeException e) {
      log.warn("asr_response_unparseable body={}", truncate(body));
      return null;
    }
    if (root == null) return null;
    JSONObject output = root.getJSONObject("output");
    if (output == null) return null;
    JSONArray choices = output.getJSONArray("choices");
    if (choices != null && !choices.isEmpty()) {
      JSONObject first = choices.getJSONObject(0);
      JSONObject message = first == null ? null : first.getJSONObject("message");
      String text = extractText(message == null ? null : message.get("content"));
      if (text != null && !text.isBlank()) return text;
    }
    return output.getString("text");
  }

  private static String extractText(Object content) {
    if (content == null) return null;
    if (content instanceof String text) return text;
    if (content instanceof JSONObject object) return object.getString("text");
    if (content instanceof JSONArray array) {
      StringBuilder builder = new StringBuilder();
      for (int i = 0; i < array.size(); i++) {
        Object element = array.get(i);
        if (element instanceof String text) {
          builder.append(text);
        } else if (element instanceof JSONObject object) {
          String text = object.getString("text");
          if (text != null) builder.append(text);
        }
      }
      return builder.toString();
    }
    return null;
  }

  /** 响应体可能很长，只保留开头一段用于定位问题。 */
  private static String truncate(String body) {
    if (body == null || body.isBlank()) return "";
    String trimmed = body.strip();
    return trimmed.length() <= 300 ? trimmed : trimmed.substring(0, 300) + "...";
  }
}
