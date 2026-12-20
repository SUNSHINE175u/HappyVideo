package com.example.server.utils;

import java.io.File;
import java.io.IOException;

/**
 * 一种 ASR 传输协议。{@link AliyunAsrUtils} 只负责重试、截止时间与异常语义，协议差异全部收在实现里， 因此三套实现（multipart / DashScope 原生
 * HTTP / DashScope WebSocket）必须遵守同一套约定：
 *
 * <ul>
 *   <li>{@link IOException}：429 / 5xx / 网络问题，重投可能变好；
 *   <li>{@link IllegalArgumentException}：4xx，请求本身不合法（鉴权、模型名、音频格式），重投无意义；
 *   <li>{@link IllegalStateException}：本地音频、截止时间或响应的意外状态。
 * </ul>
 *
 * @return 转写文本；取不到内容时返回 null，由上层判为「返回空文本」而不是抛异常
 */
interface AsrTransport {
  String transcribe(File audio, long deadlineNanos) throws IOException;
}
