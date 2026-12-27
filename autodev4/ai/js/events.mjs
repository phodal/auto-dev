import { JsEventStream } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
export class EventStream extends JsEventStream {
  [Symbol.asyncIterator]() { return this; }
}

export class AssistantMessageEventStream extends EventStream {
  constructor() {
    super(event => event.type === "done" || event.type === "error",
      event => event.type === "done" ? event.message : event.error, true);
  }
}
export const createAssistantMessageEventStream = () => new AssistantMessageEventStream();
