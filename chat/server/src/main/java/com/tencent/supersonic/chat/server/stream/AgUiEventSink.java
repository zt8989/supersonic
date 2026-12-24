package com.tencent.supersonic.chat.server.stream;

/**
 * AG-UI 事件出口抽象：SSE 通道实现转发给前端，单测用收集器断言事件顺序与载荷。
 */
public interface AgUiEventSink {

    void send(AgUiEvent event);
}
