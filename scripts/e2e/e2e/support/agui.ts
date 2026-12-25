/**
 * AG-UI / A2UI 官方契约支撑层（e2e 验收用）：
 * - SSE 解码用官方 @ag-ui/client 的 parseSSEStream，事件校验用官方 verifyEvents；
 * - A2UI v1.0 消息用官方 JSON schema（support/a2ui-schemas/，随仓库 vendored 自
 *   a2ui-project/a2ui specification/v1_0/json）经 ajv 校验。
 */
import { parseSSEStream, verifyEvents } from "@ag-ui/client";
import { Subject } from "rxjs";
import Ajv from "ajv/dist/2020";
import agentToRendererSchema from "./a2ui-schemas/agent_to_renderer.json";
import commonTypesSchema from "./a2ui-schemas/common_types.json";

export type AgUiWireEvent = Record<string, any>;

/** 官方解码器解析 SSE 文本 → 事件列表（结构断言用；协议校验用 verifyWireEvents） */
export function decodeSse(text: string): AgUiWireEvent[] {
  const events: AgUiWireEvent[] = [];
  const encoder = new TextEncoder();
  // parseSSEStream 接收「{type: 'data', data: Uint8Array} HTTP 块」流
  const source = new Subject<any>();
  parseSSEStream(source).subscribe({
    next: (event: any) => events.push(event as AgUiWireEvent),
    error: (err: unknown) => {
      throw err;
    },
  });
  source.next({ type: "data", data: encoder.encode(text) });
  source.complete();
  return events;
}

/** 官方校验器：事件必须全部通过 @ag-ui/core 官方 schema，否则抛错 */
export function verifyWireEvents(events: AgUiWireEvent[]): void {
  verifyEvents(events as any);
}

/** 官方 A2UI v1.0 wire schema 校验器（createSurface/updateComponents/updateDataModel） */
export function makeA2uiMessageValidator() {
  const ajv = new (Ajv as any)({ strict: false, allErrors: true });
  ajv.addSchema(commonTypesSchema as any);
  return ajv.compile(agentToRendererSchema as any);
}

export function validateA2uiMessage(
  validate: { (data: unknown): boolean; errors?: { instancePath: string; message?: string }[] } | undefined,
  message: Record<string, unknown>
): string[] {
  if (!validate) {
    return [];
  }
  const ok = validate(message);
  if (ok) {
    return [];
  }
  return (validate.errors || []).map(
    (err) => `${err.instancePath} ${err.message}`
  );
}

/** 从事件流提取 CUSTOM(a2ui) 携带的 A2UI 消息 */
export function extractA2uiMessages(events: AgUiWireEvent[]): Record<string, any>[] {
  return events
    .filter((event) => event.type === "CUSTOM" && event.name === "a2ui")
    .map((event) => event.value as Record<string, any>);
}
