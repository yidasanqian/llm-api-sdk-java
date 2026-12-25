package io.github.yidasanqian.llm.usage;

import io.github.yidasanqian.llm.protocol.Protocol;
import io.github.yidasanqian.llm.protocol.SseEvent;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import java.util.Objects;
import java.util.Optional;

/** Per-call bounded usage state. No HTTP subscription, body buffering, estimation or settlement. */
public final class UsageAccumulator {
    private final UsageContext context;
    private final UsageParser parser;
    private final StreamUsageDecoder decoder;
    private ObjectNode anthropic;
    private Usage latest;
    private Usage confirmed;
    private boolean terminal;
    private boolean imagePreviewSeen;
    private boolean geminiImageFinished;
    private boolean geminiFinished;
    private Usage geminiFinalUsage;
    public UsageAccumulator(UsageContext context) { this(context, new UsageParser()); }
    public UsageAccumulator(UsageContext context, UsageParser parser) {
        this.context = Objects.requireNonNull(context, "context");
        this.parser = Objects.requireNonNull(parser, "parser");
        this.decoder = parser.newStreamDecoder(context.protocol());
    }

    public synchronized void accept(SseEvent<String> event) {
        if (terminal || event == null) return;
        if (decoder != null) {
            decoder.decode(event, context).ifPresent(update -> {
                if (update.usage() != null) latest = update.usage();
                if (update.authoritative()) confirmed = update.usage();
                terminal = update.terminal();
            });
            return;
        }
        String data = event.data();
        if (data != null && "[DONE]".equals(data.trim())) {
            if (Protocol.OPENAI_CHAT.equals(context.protocol())) terminal = true;
            return;
        }
        JsonNode root;
        try { root = parser.readTree(data); }
        catch (JacksonException malformed) { return; }
        if (root == null || !root.isObject()) return;
        String type = root.path("type").asString("");
        if (type.isBlank()) type = event.event() == null ? "" : event.event();
        Protocol protocol = context.protocol();
        if (Protocol.ANTHROPIC_MESSAGES.equals(protocol)) {
            JsonNode usage = "message_start".equals(type) ? root.path("message").get("usage") : root.get("usage");
            if (("message_start".equals(type) || "message_delta".equals(type)) && usage != null && usage.isObject()) {
                anthropic = parser.mergeAnthropicUsage(anthropic, usage);
                ObjectNode combined = anthropic.objectNode();
                combined.set("usage", anthropic);
                parser.parse(combined, context).ifPresent(value -> latest = value);
                if ("message_delta".equals(type) && usage.hasNonNull("output_tokens") && latest != null) confirmed = latest;
            }
            terminal = "message_stop".equals(type) || "error".equals(type);
        } else if (Protocol.OPENAI_RESPONSES.equals(protocol)) {
            parser.parse(root, context).ifPresent(value -> latest = value);
            if ("response.completed".equals(type) || "response.incomplete".equals(type)) {
                // Do not confirm a usage snapshot from an earlier non-terminal event.
                confirmed = parser.parse(root, context).orElse(null);
                terminal = true;
            } else if ("response.failed".equals(type) || "error".equals(type)) terminal = true;
        } else if (Protocol.OPENAI_IMAGES.equals(protocol)) {
            switch (type) {
                case "image_generation.partial_image", "image_edit.partial_image" -> imagePreviewSeen = true;
                case "image_generation.completed", "image_edit.completed" -> {
                    // The provider has not specified whether final usage includes preview tokens.
                    if (!imagePreviewSeen) {
                        confirmed = parser.parse(root, context).orElse(null);
                        latest = confirmed;
                    }
                    terminal = true;
                }
                case "error" -> terminal = true;
                default -> { }
            }
        } else if (Protocol.GEMINI_IMAGE.equals(protocol)) {
            acceptGeminiImage(root, type);
        } else if (Protocol.GEMINI.equals(protocol)) {
            if ("error".equals(type) || root.hasNonNull("error")) {
                terminal = true;
                geminiFinalUsage = null;
                return;
            }
            Optional<Usage> current = parser.parse(root, context);
            current.ifPresent(value -> latest = value);
            String reason = root.path("candidates").path(0).path("finishReason").asString("");
            if (!reason.isBlank() && !"FINISH_REASON_UNSPECIFIED".equals(reason)) {
                geminiFinished = true;
                geminiFinalUsage = current.orElse(null);
            } else if (geminiFinished && root.has("usageMetadata")) {
                geminiFinalUsage = current.orElse(null);
            }
        } else {
            parser.parse(root, context).ifPresent(value -> {
                latest = value;
                if (Protocol.OPENAI_CHAT.equals(protocol)) confirmed = value;
            });
            terminal = "error".equals(type);
        }
    }

    private void acceptGeminiImage(JsonNode root, String type) {
        if ("error".equals(type) || root.hasNonNull("error")) {
            latest = null;
            terminal = true;
            return;
        }
        JsonNode candidates = root.path("candidates");
        if (root.has("candidates") && !candidates.isArray()) {
            geminiImageFinished = false;
            latest = null;
        } else if (!candidates.isEmpty()) {
            String reason = candidates.path(0).path("finishReason").asString("");
            geminiImageFinished = candidates.size() == 1 && !reason.isBlank() && !"FINISH_REASON_UNSPECIFIED".equals(reason);
            latest = null;
        }
        if (geminiImageFinished && root.has("usageMetadata")) latest = parser.parse(root, context).orElse(null);
    }

    /** Confirms final Gemini usage after the SSE transport ends normally. */
    public synchronized void endOfStream() {
        if (Protocol.GEMINI.equals(context.protocol()) && decoder == null && !terminal && geminiFinished) {
            confirmed = geminiFinalUsage;
            terminal = true;
        } else if (Protocol.GEMINI_IMAGE.equals(context.protocol()) && decoder == null && !terminal) {
            confirmed = latest;
            terminal = true;
        }
    }

    public synchronized Optional<Usage> latestUsage() { return Optional.ofNullable(latest); }
    public synchronized Optional<Usage> confirmedUsage() { return Optional.ofNullable(confirmed); }
    public synchronized boolean terminal() { return terminal; }

}
