package com.tencent.supersonic.chat.server.stream;

import com.agui.community.core.event.Event;

/**
 * AG-UI 事件出口抽象（SDK 类型化事件）：SSE 通道实现转发给前端，单测用收集器断言事件顺序与载荷。
 */
public interface AgUiEventSink {

    void send(Event event);
}
