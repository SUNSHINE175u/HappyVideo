package com.example.server.utils;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class EmbeddingUtils {

  private static final Logger log = LoggerFactory.getLogger(EmbeddingUtils.class);

  private final String apiKey;
  private final String baseUrl;
  private final String model;
  private final int dimensions;

  private final OkHttpClient client =
      new OkHttpClient.Builder()
          .connectTimeout(30, TimeUnit.SECONDS)
          .readTimeout(120, TimeUnit.SECONDS)
          .build();

  public EmbeddingUtils(
      @Value("${ai.embedding.api-key:}") String apiKey,
      @Value("${ai.embedding.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}")
          String baseUrl,
      @Value("${ai.embedding.model:text-embedding-v3}") String model,
      @Value("${ai.embedding.dimensions:0}") int dimensions) {
    if (dimensions < 0) {
      throw new IllegalArgumentException("Embedding 维度不能为负数");
    }
    this.apiKey = apiKey;
    this.baseUrl = baseUrl.replaceAll("/+$", "");
    this.model = model;
    this.dimensions = dimensions;
    // Embedding 与 LLM 网关是两套凭据：漏配只会在分析中途以 401/404 暴露，这里提前提示。
    if (apiKey == null || apiKey.isBlank()) {
      log.warn("embedding_api_key_missing 请配置 EMBEDDING_API_KEY 或 DASHSCOPE_API_KEY");
    }
  }

  public List<Double> embed(String text) {
    if (text == null || text.isBlank()) return List.of();
    try {
      JSONObject requestJson = new JSONObject();
      requestJson.put("model", model);
      requestJson.put("input", text);
      // 维度必须与 Qdrant collection 一致；0 表示不下发该参数，由模型默认维度决定。
      if (dimensions > 0) requestJson.put("dimensions", dimensions);

      Request request =
          new Request.Builder()
              .url(baseUrl + "/embeddings")
              .addHeader("Authorization", "Bearer " + apiKey)
              .post(
                  RequestBody.create(
                      requestJson.toString(), MediaType.parse("application/json; charset=utf-8")))
              .build();

      var call = client.newCall(request);
      call.timeout()
          .timeout(
              Math.min(120000L, com.example.server.service.AgentExecutionBudget.remainingMillis()),
              TimeUnit.MILLISECONDS);
      try (Response response = call.execute()) {
        // 失败时把响应体带上：401（凭据错）、404（网关不提供 /embeddings）、400（模型名或维度不支持）
        // 是三套完全不同的修法，只记状态码无法区分。
        String body = response.body() == null ? "" : response.body().string();
        if (!response.isSuccessful()) {
          throw new IllegalStateException(
              "Embedding API failed: HTTP " + response.code() + " " + truncate(body));
        }
        JSONObject json = JSON.parseObject(body);
        JSONArray data = json.getJSONArray("data");
        if (data == null || data.isEmpty())
          throw new IllegalStateException("Embedding data is empty");
        JSONArray values = data.getJSONObject(0).getJSONArray("embedding");
        if (values == null || values.isEmpty())
          throw new IllegalStateException("Embedding vector is empty");
        List<Double> embedding = new ArrayList<>(values.size());
        for (Object value : values) {
          embedding.add(((Number) value).doubleValue());
        }
        return embedding;
      }
    } catch (Exception e) {
      // 调用方（VideoChunkingService / VideoEvidenceRetrievalService）会吞掉异常降级为空向量，
      // 只累加 embeddingFallbacks 计数器。这里必须留一条日志，否则凭据或网关配错会长期无人察觉。
      log.warn(
          "embedding_request_failed url={} model={} reason={}",
          baseUrl + "/embeddings",
          model,
          e.getMessage());
      throw new IllegalStateException("Embedding 生成失败", e);
    }
  }

  /** 响应体可能很长，只保留开头一段用于定位问题。 */
  private static String truncate(String body) {
    if (body == null || body.isBlank()) return "";
    String trimmed = body.strip();
    return trimmed.length() <= 300 ? trimmed : trimmed.substring(0, 300) + "...";
  }
}
