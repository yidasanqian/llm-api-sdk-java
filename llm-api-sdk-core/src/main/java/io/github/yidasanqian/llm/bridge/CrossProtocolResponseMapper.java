package io.github.yidasanqian.llm.bridge;

import io.github.yidasanqian.llm.bridge.anthropic.AnthropicSseEvent;
import io.github.yidasanqian.llm.error.ProtocolConversionException;
import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.protocol.SseEvent;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/** Maps normalized response text, function calls, usage and stream completion. */
final class CrossProtocolResponseMapper implements BridgeStreamMapper {
    private final Protocol client;
    private final Protocol upstream;
    private final ObjectMapper mapper;
    private final BridgeResponseUsage responseUsage;

    CrossProtocolResponseMapper(Protocol client, Protocol upstream, ObjectMapper mapper) {
        this.client = Objects.requireNonNull(client, "client");
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        responseUsage = new BridgeResponseUsage(client, upstream, mapper);
    }

    String map(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            if (root == null || !root.isObject()) {
                throw ProtocolConversionException.badRequest("Upstream response must be a JSON object.");
            }
            return mapper.writeValueAsString(render(read(root)));
        } catch (JacksonException exception) {
            throw ProtocolConversionException.of("Failed to map cross-protocol response: " + exception.getMessage(), 500);
        }
    }

    @Override
    public Predicate<SseEvent<String>> createStreamReadiness() {
        Session session = new Session();
        return event -> !session.map(event).isEmpty();
    }

    @Override
    public BridgeStreamSession newSession() {
        return new Session();
    }

    private final class Session implements BridgeStreamSession {
        private final Map<String, ToolState> tools = new LinkedHashMap<>();
        private final List<ResponseItem> responseItems = new ArrayList<>();
        private ResponseItem activeText;
        private boolean started;
        private boolean finished;
        private boolean terminalSeen;
        private final long created = System.currentTimeMillis() / 1000L;
        private int sequence;
        private int nextBlock;
        private String responseId;
        private String model = "";
        private JsonNode usage;
        private final Map<String, String> toolIds = new LinkedHashMap<>();
        private int nextTool;
        private String finishReason;

        @Override
        public List<SseEvent<String>> map(SseEvent<String> event) {
            if (event == null || finished || event.data() == null || event.data().isBlank()) return List.of();
            String data = event.data();
            if ("[DONE]".equals(data.trim())) {
                if (Protocol.OPENAI_CHAT.equals(upstream)) terminalSeen = true;
                return List.of();
            }

            try {
                JsonNode root = mapper.readTree(data);
                if (root == null || !root.isObject()) return List.of();
                JsonNode metadata = root.has("response") ? root.path("response")
                        : root.has("message") ? root.path("message") : root;
                responseId = value(metadata.get("id"), value(metadata.get("responseId"), responseId));
                model = value(metadata.get("model"), value(metadata.get("modelVersion"), model));
                Snapshot snapshot = readStream(event.event(), root, this);
                if (snapshot.usage() != null && snapshot.usage().isObject()) {
                    usage = Protocol.ANTHROPIC_MESSAGES.equals(upstream)
                            ? mergeUsage(usage, snapshot.usage()) : snapshot.usage();
                } else if (snapshot.finish() && Protocol.GEMINI.equals(upstream)) {
                    usage = null;
                }
                if (snapshot.finishReason() != null) finishReason = snapshot.finishReason();

                List<SseEvent<String>> output = new ArrayList<>();
                for (Part part : snapshot.parts()) {
                    Tool tool = part.tool();
                    if (tool != null) {
                        ToolState state = tools.computeIfAbsent(tool.id(),
                                key -> new ToolState(key, tool.name(), tools.size()));
                        if (!tool.name().isBlank()) state.name = tool.name();
                        if (tool.signature() != null) state.signature = tool.signature();
                        append(state.arguments, tool.arguments());
                    }
                    output.addAll(renderPart(part));
                }
                if (snapshot.finish()) terminalSeen = true;
                return output;
            } catch (JacksonException exception) {
                throw ProtocolConversionException.of("Failed to map upstream stream event: " + exception.getMessage(), 502);
            }
        }

        @Override
        public List<SseEvent<String>> finishSuccess() {
            if (finished) return List.of();
            if (!terminalSeen) throw ProtocolConversionException.of("Upstream stream ended without a terminal event", 502);
            finished = true;
            try {
                if (Protocol.GEMINI.equals(client)) return List.of(renderGeminiFinish());
                if (Protocol.OPENAI_CHAT.equals(client)) return renderChatFinish();
                if (Protocol.OPENAI_RESPONSES.equals(client)) return renderResponsesFinish();
                return renderAnthropicFinish();
            } catch (JacksonException exception) {
                throw ProtocolConversionException.of("Failed to render mapped stream completion: " + exception.getMessage(), 502);
            }
        }

        private List<SseEvent<String>> renderPart(Part part) throws JacksonException {
            if (part.text() == null && part.tool() == null) return List.of();
            if (Protocol.OPENAI_CHAT.equals(client)) return List.of(renderChatPart(part));
            if (Protocol.OPENAI_RESPONSES.equals(client)) return renderResponsesPart(part);
            if (Protocol.ANTHROPIC_MESSAGES.equals(client)) return renderAnthropicPart(part);
            return part.tool() != null ? List.of() : List.of(renderGeminiPart(part));
        }

        private SseEvent<String> renderChatPart(Part part) throws JacksonException {
            ObjectNode chunk = chatEnvelope();
            ObjectNode delta = mapper.createObjectNode();
            if (!started) {
                delta.put("role", "assistant");
                started = true;
            }
            if (part.text() != null) delta.put("content", part.text());
            if (part.tool() != null) {
                Tool tool = part.tool();
                ToolState state = tools.get(tool.id());
                ObjectNode call = mapper.createObjectNode().put("index", state.chatIndex);
                ObjectNode function = mapper.createObjectNode().put("arguments", tool.arguments());
                if (!state.started) {
                    call.put("id", tool.id()).put("type", "function");
                    function.put("name", state.name);
                    state.started = true;
                }
                call.set("function", function);
                writeSignature(call, tool.signature());
                delta.set("tool_calls", mapper.createArrayNode().add(call));
            }
            ObjectNode choice = mapper.createObjectNode().put("index", 0).set("delta", delta).putNull("finish_reason");
            chunk.set("choices", mapper.createArrayNode().add(choice));
            return anonymous(mapper.writeValueAsString(chunk));
        }

        private List<SseEvent<String>> renderResponsesPart(Part part) throws JacksonException {
            List<SseEvent<String>> events = new ArrayList<>();
            ensureResponsesStarted(events);
            if (part.text() != null) {
                if (activeText == null) {
                    int index = responseItems.size();
                    activeText = new ResponseItem(messageId() + "_" + index, index, new StringBuilder(), null);
                    responseItems.add(activeText);
                    events.add(responsesEvent("response.output_item.added", outputItem(activeText, false)));
                    events.add(responsesEvent("response.content_part.added", contentEvent(activeText)
                            .set("part", textPart(""))));
                }
                append(activeText.text(), part.text());
                events.add(responsesEvent("response.output_text.delta", contentEvent(activeText)
                        .put("delta", part.text()).set("logprobs", mapper.createArrayNode())));
                return events;
            }
            Tool tool = part.tool();
            ToolState state = tools.get(tool.id());
            activeText = null;
            if (state.responseItem == null) {
                state.responseItem = new ResponseItem("fc_" + state.id, responseItems.size(), null, state);
                responseItems.add(state.responseItem);
                events.add(responsesEvent("response.output_item.added", outputItem(state.responseItem, false)));
            }
            if (!tool.arguments().isEmpty()) {
                events.add(responsesEvent("response.function_call_arguments.delta", itemEvent(state.responseItem)
                        .put("delta", tool.arguments())));
            }
            return events;
        }

        private List<SseEvent<String>> renderAnthropicPart(Part part) throws JacksonException {
            List<SseEvent<String>> events = new ArrayList<>();
            ensureAnthropicStarted(events);
            if (part.text() != null) {
                int index = nextBlock++;
                ObjectNode block = mapper.createObjectNode().put("type", "text").put("text", "");
                events.add(anthropicBlock("content_block_start", index, "content_block", block));
                events.add(anthropicBlock("content_block_delta", index, "delta",
                        mapper.createObjectNode().put("type", "text_delta").put("text", part.text())));
                events.add(anthropicBlock("content_block_stop", index, null, null));
                return events;
            }
            Tool tool = part.tool();
            ToolState state = tools.get(tool.id());
            if (!state.started) {
                state.anthropicIndex = nextBlock++;
                state.started = true;
                ObjectNode block = mapper.createObjectNode().put("type", "tool_use")
                        .put("id", tool.id()).put("name", state.name).set("input", mapper.createObjectNode());
                events.add(anthropicBlock("content_block_start", state.anthropicIndex, "content_block", block));
            }
            if (!tool.arguments().isEmpty()) {
                events.add(anthropicBlock("content_block_delta", state.anthropicIndex, "delta",
                        mapper.createObjectNode().put("type", "input_json_delta").put("partial_json", tool.arguments())));
            }
            return events;
        }

        private SseEvent<String> renderGeminiPart(Part part) throws JacksonException {
            ArrayNode parts = mapper.createArrayNode();
            parts.addObject().put("text", part.text());
            ObjectNode content = mapper.createObjectNode().put("role", "model").set("parts", parts);
            ObjectNode candidate = mapper.createObjectNode().put("index", 0).set("content", content);
            return anonymous(mapper.writeValueAsString(mapper.createObjectNode().set("candidates", mapper.createArrayNode().add(candidate))));
        }

        private List<SseEvent<String>> renderChatFinish() throws JacksonException {
            ObjectNode chunk = chatEnvelope();
            chunk.set("choices", mapper.createArrayNode().add(mapper.createObjectNode().put("index", 0)
                    .set("delta", mapper.createObjectNode()).put("finish_reason", chatFinishReason(finishReason, tools.isEmpty()))));
            responseUsage.write(chunk, usage);
            return List.of(anonymous(mapper.writeValueAsString(chunk)), anonymous("[DONE]"));
        }

        private List<SseEvent<String>> renderResponsesFinish() throws JacksonException {
            List<SseEvent<String>> events = new ArrayList<>();
            ensureResponsesStarted(events);
            ArrayNode output = mapper.createArrayNode();
            for (ResponseItem item : responseItems) {
                if (item.tool() == null) {
                    String text = item.text().toString();
                    events.add(responsesEvent("response.output_text.done", contentEvent(item)
                            .put("text", text).set("logprobs", mapper.createArrayNode())));
                    events.add(responsesEvent("response.content_part.done", contentEvent(item).set("part", textPart(text))));
                } else {
                    events.add(responsesEvent("response.function_call_arguments.done", itemEvent(item)
                            .put("name", item.tool().name).put("arguments", item.tool().arguments.toString())));
                }
                ObjectNode done = outputItem(item, true);
                output.add(done.get("item"));
                events.add(responsesEvent("response.output_item.done", done));
            }
            String incomplete = incompleteReason(finishReason);
            String status = incomplete == null ? "completed" : "incomplete";
            ObjectNode response = responsesEnvelope(status).set("output", output);
            if (incomplete != null) response.putObject("incomplete_details").put("reason", incomplete);
            responseUsage.write(response, usage);
            events.add(responsesEvent("response." + status, mapper.createObjectNode().set("response", response)));
            return events;
        }

        private List<SseEvent<String>> renderAnthropicFinish() throws JacksonException {
            List<SseEvent<String>> events = new ArrayList<>();
            ensureAnthropicStarted(events);
            for (ToolState tool : tools.values()) {
                events.add(anthropicBlock("content_block_stop", tool.anthropicIndex, null, null));
            }
            String stop = tools.isEmpty() ? "end_turn" : "tool_use";
            ObjectNode delta = mapper.createObjectNode().put("type", "message_delta")
                    .set("delta", mapper.createObjectNode().put("stop_reason", anthropicFinishReason(finishReason, stop)).putNull("stop_sequence"));
            responseUsage.write(delta, usage);
            events.add(anthropic("message_delta", mapper.writeValueAsString(delta)));
            events.add(anthropic("message_stop", mapper.writeValueAsString(mapper.createObjectNode().put("type", "message_stop"))));
            return events;
        }

        private SseEvent<String> renderGeminiFinish() throws JacksonException {
            ObjectNode candidate = mapper.createObjectNode().put("index", 0).put("finishReason", geminiFinishReason(finishReason));
            ArrayNode parts = mapper.createArrayNode();
            for (ToolState tool : tools.values()) {
                ObjectNode part = parts.addObject();
                ObjectNode call = part.putObject("functionCall");
                call.put("id", tool.id).put("name", tool.name).set("args", readObject(tool.arguments.toString()));
                if (tool.signature != null) part.put("thoughtSignature", tool.signature);
            }
            candidate.set("content", mapper.createObjectNode().put("role", "model").set("parts", parts));
            ObjectNode root = mapper.createObjectNode().set("candidates", mapper.createArrayNode().add(candidate));
            responseUsage.write(root, usage);
            return anonymous(mapper.writeValueAsString(root));
        }

        private void ensureResponsesStarted(List<SseEvent<String>> events) throws JacksonException {
            if (started) return;
            started = true;
            events.add(responsesEvent("response.created", mapper.createObjectNode().set("response", responsesEnvelope("in_progress"))));
        }

        private ObjectNode responsesEnvelope(String status) {
            return mapper.createObjectNode().put("id", responseId == null ? "resp_bridge" : responseId)
                    .put("object", "response").put("status", status).put("model", model).put("created_at", created)
                    .set("output", mapper.createArrayNode());
        }

        private SseEvent<String> responsesEvent(String type, ObjectNode body) throws JacksonException {
            return named(type, mapper.writeValueAsString(body.put("type", type).put("sequence_number", sequence++)));
        }

        private ObjectNode outputItem(ResponseItem item, boolean done) {
            ObjectNode value = mapper.createObjectNode().put("id", item.id())
                    .put("status", done ? "completed" : "in_progress");
            if (item.tool() == null) {
                ArrayNode content = mapper.createArrayNode();
                if (done) content.add(textPart(item.text().toString()));
                value.put("type", "message").put("role", "assistant").set("content", content);
            } else {
                ToolState tool = item.tool();
                value.put("type", "function_call").put("call_id", tool.id).put("name", tool.name)
                        .put("arguments", done ? tool.arguments.toString() : "");
            }
            return mapper.createObjectNode().put("output_index", item.index()).set("item", value);
        }

        private ObjectNode itemEvent(ResponseItem item) {
            return mapper.createObjectNode().put("item_id", item.id()).put("output_index", item.index());
        }

        private ObjectNode contentEvent(ResponseItem item) {
            return itemEvent(item).put("content_index", 0);
        }

        private ObjectNode textPart(String text) {
            return mapper.createObjectNode().put("type", "output_text").put("text", text)
                    .set("annotations", mapper.createArrayNode());
        }

        private void ensureAnthropicStarted(List<SseEvent<String>> events) throws JacksonException {
            if (started) return;
            ObjectNode message = mapper.createObjectNode().put("id", messageId()).put("type", "message")
                    .put("role", "assistant").put("model", model).set("content", mapper.createArrayNode())
                    .putNull("stop_reason").putNull("stop_sequence");
            responseUsage.write(message, usage);
            started = true;
            events.add(anthropic("message_start", mapper.writeValueAsString(mapper.createObjectNode()
                    .put("type", "message_start").set("message", message))));
        }

        private SseEvent<String> anthropicBlock(String type, int index, String field, ObjectNode content) {
            ObjectNode event = mapper.createObjectNode().put("type", type).put("index", index);
            if (field != null) event.set(field, content);
            return anthropic(type, mapper.writeValueAsString(event));
        }

        private ObjectNode chatEnvelope() {
            return mapper.createObjectNode().put("id", responseId == null ? "chatcmpl_bridge" : "chatcmpl_" + responseId)
                    .put("object", "chat.completion.chunk").put("created", created).put("model", model);
        }
        private String messageId() { return responseId == null ? "msg_bridge" : "msg_" + responseId; }
    }

    private Snapshot readStream(String eventName, JsonNode root, Session session) throws JacksonException {
        List<Part> parts = new ArrayList<>();
        if (Protocol.OPENAI_CHAT.equals(upstream)) {
            JsonNode choice = root.path("choices").path(0);
            JsonNode delta = choice.has("delta") ? choice.path("delta") : choice.path("message");
            addOpenAiText(delta.get("content"), parts);
            for (JsonNode call : delta.path("tool_calls")) {
                String key = "chat:" + call.path("index").asInt();
                JsonNode function = call.path("function");
                String id = value(call.get("id"), session.toolIds.get(key));
                if (id == null) throw unsupported("Chat function delta before function ID");
                session.toolIds.put(key, id);
                parts.add(Part.tool(id, value(function.get("name"), ""), value(function.get("arguments"), "")));
            }
            return new Snapshot(parts, false, root.get("usage"), value(choice.get("finish_reason"), null));
        }
        if (Protocol.OPENAI_RESPONSES.equals(upstream)) {
            String type = value(root.get("type"), eventName);
            if ("response.output_text.delta".equals(type)) parts.add(Part.text(value(root.get("delta"), "")));
            if ("response.output_item.added".equals(type) && "function_call".equals(root.path("item").path("type").asString(""))) {
                JsonNode item = root.path("item");
                String id = value(item.get("call_id"), value(item.get("id"), null));
                if (id == null) throw unsupported("Responses function item without ID");
                session.toolIds.put(value(item.get("id"), id), id);
                parts.add(Part.tool(id, value(item.get("name"), ""), value(item.get("arguments"), "")));
            } else if ("response.function_call_arguments.delta".equals(type)) {
                String id = session.toolIds.get(value(root.get("item_id"), ""));
                if (id == null) throw unsupported("Responses function delta before output item");
                parts.add(Part.tool(id, "", value(root.get("delta"), "")));
            }
            boolean finish = "response.completed".equals(type) || "response.incomplete".equals(type);
            JsonNode response = root.path("response");
            String reason = "response.incomplete".equals(type) ? value(response.path("incomplete_details").get("reason"), "max_output_tokens") : null;
            return new Snapshot(parts, finish, finish ? response.get("usage") : null,
                    "max_output_tokens".equals(reason) || "max_tokens".equals(reason) ? "length" : reason);
        }
        if (Protocol.ANTHROPIC_MESSAGES.equals(upstream)) {
            String type = value(root.get("type"), eventName);
            JsonNode message = root.path("message");
            if ("message_start".equals(type)) return new Snapshot(parts, false, message.get("usage"), null);
            if ("content_block_start".equals(type) && "tool_use".equals(value(root.path("content_block").get("type"), ""))) {
                JsonNode block = root.path("content_block");
                String id = value(block.get("id"), null);
                if (id == null) throw unsupported("Anthropic tool block without ID");
                session.toolIds.put("anthropic:" + root.path("index").asInt(), id);
                parts.add(Part.tool(id, value(block.get("name"), ""), ""));
            } else if ("content_block_delta".equals(type)) {
                JsonNode delta = root.path("delta");
                String deltaType = value(delta.get("type"), "");
                if ("text_delta".equals(deltaType)) parts.add(Part.text(value(delta.get("text"), "")));
                if ("input_json_delta".equals(deltaType)) {
                    String id = session.toolIds.get("anthropic:" + root.path("index").asInt());
                    if (id == null) throw unsupported("Anthropic tool delta before content block");
                    parts.add(Part.tool(id, "", value(delta.get("partial_json"), "")));
                }
            } else if ("message_delta".equals(type)) {
                return new Snapshot(parts, false, root.get("usage"), value(root.path("delta").get("stop_reason"), null));
            } else if ("message_stop".equals(type)) return new Snapshot(parts, true, root.get("usage"), null);
            return new Snapshot(parts, false, root.get("usage"), null);
        }
        JsonNode candidate = root.path("candidates").path(0);
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (part.path("functionCall").isObject()) {
                JsonNode call = part.path("functionCall");
                parts.add(geminiTool(part, call, "call_" + session.nextTool++));
            } else if (part.path("text").isTextual() && !part.path("thought").asBoolean(false)) {
                parts.add(Part.text(part.path("text").asText()));
            }
        }
        String finish = value(candidate.get("finishReason"), null);
        return new Snapshot(parts, finish != null && !"FINISH_REASON_UNSPECIFIED".equals(finish), root.get("usageMetadata"), finish);
    }

    private Normalized read(JsonNode root) throws JacksonException {
        List<Part> parts = new ArrayList<>();
        String id;
        String model;
        String reason;
        JsonNode usage;
        if (Protocol.OPENAI_CHAT.equals(upstream)) {
            JsonNode choice = root.path("choices").path(0);
            JsonNode message = choice.path("message");
            id = value(root.get("id"), "chatcmpl_bridge"); model = value(root.get("model"), ""); usage = root.get("usage");
            reason = value(choice.get("finish_reason"), null);
            addOpenAiText(message.get("content"), parts); addOpenAiTools(message.path("tool_calls"), parts);
        } else if (Protocol.OPENAI_RESPONSES.equals(upstream)) {
            id = value(root.get("id"), "resp_bridge"); model = value(root.get("model"), ""); usage = root.get("usage");
            String status = value(root.get("status"), "completed");
            String incompleteReason = value(root.path("incomplete_details").get("reason"), "");
            reason = "incomplete".equals(status) && "max_output_tokens".equals(incompleteReason)
                    ? "length" : "failed".equals(status) ? "content_filter" : "stop";
            for (JsonNode item : root.path("output")) {
                String type = value(item.get("type"), "");
                if ("message".equals(type)) addOpenAiText(item.path("content"), parts);
                else if ("function_call".equals(type)) parts.add(Part.tool(value(item.get("call_id"), value(item.get("id"), "")),
                        value(item.get("name"), ""), value(item.get("arguments"), "{}")));
                else if (!List.of("reasoning", "custom_tool_call").contains(type)) throw unsupported(type);
            }
        } else if (Protocol.ANTHROPIC_MESSAGES.equals(upstream)) {
            id = value(root.get("id"), "msg_bridge"); model = value(root.get("model"), ""); usage = root.get("usage");
            reason = value(root.get("stop_reason"), "end_turn");
            for (JsonNode block : root.path("content")) {
                String type = value(block.get("type"), "");
                if ("text".equals(type)) parts.add(Part.text(value(block.get("text"), "")));
                else if ("tool_use".equals(type)) parts.add(Part.tool(value(block.get("id"), ""), value(block.get("name"), ""), mapper.writeValueAsString(block.path("input"))));
                else if (!List.of("thinking", "redacted_thinking").contains(type)) throw unsupported(type);
            }
        } else {
            JsonNode candidates = root.path("candidates");
            if (candidates.size() > 1) throw ProtocolConversionException.badRequest("Cross-protocol response supports one Gemini candidate.");
            JsonNode candidate = candidates.path(0);
            id = value(candidate.get("responseId"), value(root.get("responseId"), "gemini_bridge"));
            model = value(root.get("modelVersion"), ""); usage = root.get("usageMetadata");
            reason = value(candidate.get("finishReason"), "STOP");
            int functionIndex = 0;
            for (JsonNode part : candidate.path("content").path("parts")) {
                if (part.path("functionCall").isObject()) {
                    JsonNode call = part.path("functionCall");
                    parts.add(geminiTool(part, call, "call_" + functionIndex++));
                } else if (part.path("functionResponse").isObject()) throw unsupported("functionResponse in a model response");
                else if (part.path("text").isTextual() && !part.path("thought").asBoolean(false)) parts.add(Part.text(part.path("text").asText()));
                else if (!part.path("inlineData").isMissingNode() || !part.path("fileData").isMissingNode()) throw unsupported("binary Gemini output");
            }
        }
        return new Normalized(id, model, parts, usage, reason);
    }

    private ObjectNode render(Normalized value) throws JacksonException {
        if (Protocol.OPENAI_CHAT.equals(client)) {
            ObjectNode message = mapper.createObjectNode().put("role", "assistant");
            StringBuilder text = new StringBuilder(); ArrayNode calls = mapper.createArrayNode();
            for (Part part : value.parts()) {
                if (part.tool() == null) {
                    text.append(part.text());
                    continue;
                }
                Tool tool = part.tool();
                ObjectNode call = calls.addObject().put("id", tool.id()).put("type", "function")
                        .set("function", mapper.createObjectNode().put("name", tool.name()).put("arguments", tool.arguments()));
                writeSignature(call, tool.signature());
            }
            message.put("content", text.isEmpty() ? null : text.toString()); if (!calls.isEmpty()) message.set("tool_calls", calls);
            ObjectNode choice = mapper.createObjectNode().put("index", 0).set("message", message)
                    .put("finish_reason", chatFinishReason(value.finishReason(), calls.isEmpty()));
            ObjectNode result = mapper.createObjectNode().put("id", "chatcmpl_" + value.id()).put("object", "chat.completion")
                    .put("created", System.currentTimeMillis() / 1000L).put("model", value.model())
                    .set("choices", mapper.createArrayNode().add(choice));
            responseUsage.write(result, value.usage());
            return result;
        }
        if (Protocol.OPENAI_RESPONSES.equals(client)) {
            ArrayNode output = mapper.createArrayNode(); ArrayNode content = mapper.createArrayNode(); StringBuilder text = new StringBuilder();
            for (Part part : value.parts()) {
                if (part.tool() != null) output.addObject().put("type", "function_call").put("id", "fc_" + part.tool().id())
                        .put("call_id", part.tool().id()).put("name", part.tool().name()).put("arguments", part.tool().arguments()).put("status", "completed");
                else text.append(part.text());
            }
            if (!text.isEmpty()) content.addObject().put("type", "output_text").put("text", text.toString()).set("annotations", mapper.createArrayNode());
            if (!content.isEmpty()) output.addObject().put("type", "message").put("id", "msg_" + value.id()).put("role", "assistant").set("content", content);
            ObjectNode result = mapper.createObjectNode().put("id", value.id()).put("object", "response")
                    .put("status", "length".equals(value.finishReason()) ? "incomplete" : "completed")
                    .put("model", value.model()).put("created_at", System.currentTimeMillis() / 1000L).set("output", output);
            if ("length".equals(value.finishReason())) result.set("incomplete_details", mapper.createObjectNode().put("reason", "max_output_tokens"));
            responseUsage.write(result, value.usage());
            return result;
        }
        if (Protocol.ANTHROPIC_MESSAGES.equals(client)) {
            ArrayNode content = mapper.createArrayNode();
            for (Part part : value.parts()) {
                if (part.tool() != null) content.addObject().put("type", "tool_use").put("id", part.tool().id())
                        .put("name", part.tool().name()).set("input", readObject(part.tool().arguments()));
                else content.addObject().put("type", "text").put("text", part.text());
            }
            ObjectNode result = mapper.createObjectNode().put("id", "msg_" + value.id()).put("type", "message")
                    .put("role", "assistant").put("model", value.model()).set("content", content)
                    .put("stop_reason", anthropicFinishReason(value.finishReason(), value.parts().stream().anyMatch(part -> part.tool() != null) ? "tool_use" : "end_turn"))
                    .putNull("stop_sequence");
            responseUsage.write(result, value.usage());
            return result;
        }
        ArrayNode parts = mapper.createArrayNode();
        for (Part part : value.parts()) {
            if (part.tool() != null) parts.addObject().set("functionCall", mapper.createObjectNode().put("id", part.tool().id())
                    .put("name", part.tool().name()).set("args", readObject(part.tool().arguments())));
            else parts.addObject().put("text", part.text());
        }
        ObjectNode candidate = mapper.createObjectNode().put("index", 0).put("finishReason", geminiFinishReason(value.finishReason()))
                .set("content", mapper.createObjectNode().put("role", "model").set("parts", parts));
        ObjectNode result = mapper.createObjectNode().put("responseId", value.id()).put("modelVersion", value.model())
                .set("candidates", mapper.createArrayNode().add(candidate));
        responseUsage.write(result, value.usage());
        return result;
    }

    private JsonNode mergeUsage(JsonNode previous, JsonNode current) {
        ObjectNode merged = previous != null && previous.isObject()
                ? (ObjectNode) previous.deepCopy() : mapper.createObjectNode();
        current.properties().forEach(field -> merged.set(field.getKey(), field.getValue().deepCopy()));
        return merged;
    }

    private String chatFinishReason(String source, boolean noTools) {
        if (source == null || source.isBlank() || "STOP".equals(source)) return noTools ? "stop" : "tool_calls";
        return switch (source) {
            case "tool_use", "tool_calls", "function_call" -> "tool_calls";
            case "length", "max_output_tokens", "max_tokens", "MAX_TOKENS" -> "length";
            case "SAFETY", "RECITATION", "content_filter", "refusal" -> "content_filter";
            default -> "stop";
        };
    }

    private String anthropicFinishReason(String source, String fallback) {
        if (source == null || source.isBlank() || "STOP".equals(source)) return fallback;
        return switch (source) {
            case "length", "MAX_TOKENS", "max_output_tokens" -> "max_tokens";
            case "tool_calls", "function_call", "tool_use" -> "tool_use";
            case "content_filter", "SAFETY", "RECITATION", "refusal" -> "refusal";
            default -> "end_turn";
        };
    }

    private String geminiFinishReason(String source) {
        if (source == null || source.isBlank()) return "STOP";
        return switch (source) {
            case "length", "max_tokens", "max_output_tokens" -> "MAX_TOKENS";
            case "content_filter", "refusal", "SAFETY" -> "SAFETY";
            case "RECITATION" -> "RECITATION";
            default -> "STOP";
        };
    }

    private String incompleteReason(String source) {
        return switch (chatFinishReason(source, true)) {
            case "length" -> "max_output_tokens";
            case "content_filter" -> "content_filter";
            default -> null;
        };
    }

    private void append(StringBuilder buffer, String delta) {
        long length = (long) buffer.length() + delta.length();
        mapper.tokenStreamFactory().streamReadConstraints().validateStringLengthLong(length);
        buffer.append(delta);
    }
    private void addOpenAiText(JsonNode value, List<Part> parts) {
        if (value == null || value.isNull()) return;
        if (value.isTextual()) { parts.add(Part.text(value.asText())); return; }
        if (!value.isArray()) throw unsupported("OpenAI content");
        for (JsonNode item : value) {
            String type = value(item.get("type"), "");
            if (List.of("text", "output_text", "refusal").contains(type)) parts.add(Part.text(value(item.get("text"), value(item.get("refusal"), ""))));
            else if (List.of("image_url", "input_image", "input_audio", "output_audio").contains(type)) throw unsupported("OpenAI " + type + " output");
            else throw unsupported(type);
        }
    }

    private void addOpenAiTools(JsonNode calls, List<Part> parts) {
        if (!calls.isArray()) return;
        for (JsonNode call : calls) {
            if (!"function".equals(value(call.get("type"), "function"))) throw unsupported("OpenAI tool type");
            JsonNode function = call.path("function");
            parts.add(Part.tool(value(call.get("id"), ""), value(function.get("name"), ""), value(function.get("arguments"), "{}"), signature(call)));
        }
    }

    private ObjectNode readObject(String json) {
        try {
            JsonNode node = mapper.readTree(json == null || json.isBlank() ? "{}" : json);
            if (node == null || !node.isObject()) throw ProtocolConversionException.badRequest("Tool arguments must be a JSON object.");
            return (ObjectNode) node;
        } catch (JacksonException exception) {
            throw ProtocolConversionException.badRequest("Tool arguments must be valid JSON.");
        }
    }

    private String value(JsonNode node, String fallback) { return node != null && node.isTextual() ? node.asText() : fallback; }
    private ProtocolConversionException unsupported(String feature) {
        return ProtocolConversionException.badRequest("Unsupported cross-protocol response content: " + feature);
    }
    private SseEvent<String> anonymous(String data) { return SseEvent.<String>builder().data(data).build(); }
    private SseEvent<String> named(String event, String data) { return SseEvent.<String>builder().event(event).data(data).build(); }
    private SseEvent<String> anthropic(String event, String data) { return new AnthropicSseEvent(event, data).toSseEvent(); }

    private Part geminiTool(JsonNode part, JsonNode call, String fallbackId) {
        String signature = value(part.get("thoughtSignature"), value(part.get("thought_signature"), null));
        if (signature != null && !Protocol.OPENAI_CHAT.equals(client)) {
            throw unsupported("Gemini function thoughtSignature for " + client.id());
        }
        JsonNode arguments = call.get("args");
        return new Part(null, new Tool(value(call.get("id"), fallbackId), value(call.get("name"), ""),
                arguments == null || arguments.isNull() ? "{}" : mapper.writeValueAsString(arguments), signature));
    }

    private void writeSignature(ObjectNode call, String signature) {
        if (signature != null) call.putObject("extra_content").putObject("google").put("thought_signature", signature);
    }

    private String signature(JsonNode call) {
        return value(call.path("extra_content").path("google").get("thought_signature"),
                value(call.path("function").path("extra_content").path("google").get("thought_signature"), null));
    }

    private record Part(String text, Tool tool) {
        static Part text(String value) { return new Part(value, null); }
        static Part tool(String id, String name, String arguments) { return new Part(null, new Tool(id, name, arguments, null)); }
        static Part tool(String id, String name, String arguments, String signature) { return new Part(null, new Tool(id, name, arguments, signature)); }
    }
    private record Tool(String id, String name, String arguments, String signature) { }
    private record Snapshot(List<Part> parts, boolean finish, JsonNode usage, String finishReason) { }
    private record Normalized(String id, String model, List<Part> parts, JsonNode usage, String finishReason) { }
    private record ResponseItem(String id, int index, StringBuilder text, ToolState tool) { }
    private static final class ToolState {
        private final String id;
        private final int chatIndex;
        private String name;
        private String signature;
        private boolean started;
        private int anthropicIndex;
        private ResponseItem responseItem;
        private final StringBuilder arguments = new StringBuilder();
        private ToolState(String id, String name, int chatIndex) {
            this.id = id;
            this.name = name;
            this.chatIndex = chatIndex;
        }
    }
}
