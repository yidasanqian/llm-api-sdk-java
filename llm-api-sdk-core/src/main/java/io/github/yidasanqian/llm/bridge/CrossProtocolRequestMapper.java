package io.github.yidasanqian.llm.bridge;

import io.github.yidasanqian.llm.bridge.anthropic.AnthropicMessagesToOpenAIChatRequestMapper;
import io.github.yidasanqian.llm.bridge.openai.OpenAIChatToAnthropicMessagesRequestMapper;
import io.github.yidasanqian.llm.bridge.openai.OpenAIChatToResponsesRequestMapper;
import io.github.yidasanqian.llm.error.ProtocolConversionException;
import io.github.yidasanqian.llm.protocol.Protocol;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.JacksonException;

import java.util.ArrayList;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Translates requests for the eight protocol pairs that are not delegated to a legacy adapter. */
final class CrossProtocolRequestMapper {
    private static final int MAX_CANDIDATES = 1;
    private final Protocol client;
    private final Protocol upstream;
    private final ObjectMapper mapper;

    CrossProtocolRequestMapper(Protocol client, Protocol upstream, ObjectMapper mapper) {
        this.client = Objects.requireNonNull(client, "client");
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
    }

    Map<String, Object> map(Map<String, Object> request, boolean stream) {
        Objects.requireNonNull(request, "request");
        rejectMultipleCandidates(request);
        rejectUnsupportedCrossProviderState(request);
        if (Protocol.OPENAI_RESPONSES.equals(client)) rejectGeminiSignature(request);
        Map<String, Object> mapped = switch (client.id() + " -> " + upstream.id()) {
            case "openai-responses -> openai-chat" -> responsesToChatModel(request, stream);
            case "openai-responses -> anthropic-messages" -> responsesToAnthropic(request, stream);
            case "openai-chat -> gemini" -> openAiToGemini(request);
            case "openai-responses -> gemini" -> openAiToGemini(responsesToChatModel(request, stream));
            case "anthropic-messages -> gemini" -> openAiToGemini(anthropicToChat(request, stream));
            case "gemini -> openai-chat" -> geminiToChat(request, stream);
            case "gemini -> openai-responses" -> { rejectGeminiSignature(request); yield chatToResponses(geminiToChat(request, stream), stream); }
            case "gemini -> anthropic-messages" -> { rejectGeminiSignature(request); yield chatToAnthropic(geminiToChat(request, stream)); }
            default -> throw new IllegalArgumentException("Unsupported cross-protocol request: " + client + " -> " + upstream);
        };
        rejectMultipleCandidates(mapped);
        return mapped;
    }

    private Map<String, Object> responsesToChatModel(Map<String, Object> source, boolean stream) {
        Object input = source.get("input");
        List<Map<String, Object>> messages = new ArrayList<>();
        if (source.get("instructions") instanceof String instructions && !instructions.isBlank()) {
            messages.add(Map.of("role", "system", "content", instructions));
        }
        if (input instanceof String text) {
            messages.add(Map.of("role", "user", "content", text));
        } else if (input instanceof List<?> items) {
            mapResponsesInputItems(items, messages);
        } else if (input != null) {
            throw badRequest("Responses input must be a string or an array of input items.");
        }
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("messages", messages);
        target.put("stream", stream);
        copyResponsesScalars(source, target);
        mapResponsesToolsToChat(source.get("tools"), target);
        mapResponsesToolChoiceToChat(source.get("tool_choice"), target);
        mapResponsesTextFormatToChat(source.get("text"), target);
        if (stream && Protocol.OPENAI_CHAT.equals(upstream)) target.put("stream_options", Map.of("include_usage", true));
        return target;
    }

    private void mapResponsesInputItems(List<?> items, List<Map<String, Object>> target) {
        for (Object value : items) {
            Map<?, ?> item = requireObject(value, "Responses input item");
            String type = string(item.get("type"), "message");
            switch (type) {
                case "message" -> target.add(mapResponsesMessage(item));
                case "function_call" -> {
                    String id = requireText(item.get("call_id"), "Responses function call ID");
                    String name = requireText(item.get("name"), "Responses function name");
                    Map<String, Object> function = new LinkedHashMap<>();
                    function.put("name", name);
                    function.put("arguments", string(item.get("arguments"), "{}"));
                    Map<String, Object> call = new LinkedHashMap<>();
                    call.put("id", id);
                    call.put("type", "function");
                    call.put("function", function);
                    appendAssistantToolCall(target, call);
                }
                case "function_call_output" -> {
                    Map<String, Object> message = new LinkedHashMap<>();
                    message.put("role", "tool");
                    message.put("tool_call_id", requireText(item.get("call_id"), "Responses function output call ID"));
                    message.put("content", string(item.get("output"), ""));
                    target.add(message);
                }
                default -> throw badRequest("Unsupported Responses input item type: " + type);
            }
        }
    }

    private Map<String, Object> mapResponsesMessage(Map<?, ?> source) {
        String role = string(source.get("role"), "user");
        Object content = source.get("content");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("role", role);
        if (content instanceof String text) {
            result.put("content", text);
            return result;
        }
        if (!(content instanceof List<?> parts)) throw badRequest("Responses message content must be a string or an array.");
        List<Map<String, Object>> mapped = new ArrayList<>();
        for (Object partValue : parts) {
            Map<?, ?> part = requireObject(partValue, "Responses content part");
            String type = string(part.get("type"), "");
            if ("input_text".equals(type) || "output_text".equals(type)) {
                mapped.add(Map.of("type", "text", "text", string(part.get("text"), "")));
            } else if ("input_image".equals(type)) {
                String url = requireText(part.get("image_url"), "Responses image URL");
                mapped.add(Map.of("type", "image_url", "image_url", Map.of("url", url, "detail", string(part.get("detail"), "auto"))));
            } else throw badRequest("Unsupported Responses content part type: " + type);
        }
        result.put("content", mapped);
        return result;
    }

    private void mapResponsesToolsToChat(Object value, Map<String, Object> target) {
        if (!(value instanceof List<?> tools)) return;
        List<Map<String, Object>> mapped = new ArrayList<>();
        for (Object toolValue : tools) {
            Map<?, ?> tool = requireObject(toolValue, "Responses tool");
            if (!"function".equals(string(tool.get("type"), "function")))
                throw badRequest("This Chat Completions target supports function tools only.");
            Map<String, Object> function = new LinkedHashMap<>();
            copyIfPresent(tool, function, "name");
            copyIfPresent(tool, function, "description");
            copyIfPresent(tool, function, "parameters");
            copyIfPresent(tool, function, "strict");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("type", "function");
            item.put("function", function);
            mapped.add(item);
        }
        target.put("tools", mapped);
    }

    private void mapResponsesToolChoiceToChat(Object value, Map<String, Object> target) {
        if (value instanceof String choice) { target.put("tool_choice", choice); return; }
        if (!(value instanceof Map<?, ?> choice)) return;
        String type = string(choice.get("type"), "");
        if ("function".equals(type) && choice.get("name") != null) {
            target.put("tool_choice", Map.of("type", "function", "function", Map.of("name", choice.get("name"))));
            return;
        }
        if ("allowed_tools".equals(type)) throw badRequest("Responses allowed_tools tool choice has no Chat Completions equivalent.");
        target.put("tool_choice", type);
    }

    private void mapResponsesTextFormatToChat(Object value, Map<String, Object> target) {
        if (!(value instanceof Map<?, ?> text) || !(text.get("format") instanceof Map<?, ?> format)) return;
        String type = string(format.get("type"), "");
        if ("json_schema".equals(type)) {
            Map<String, Object> schema = new LinkedHashMap<>();
            schema.put("type", "json_schema");
            Map<String, Object> definition = new LinkedHashMap<>();
            copyIfPresent(format, definition, "name");
            copyIfPresent(format, definition, "description");
            copyIfPresent(format, definition, "strict");
            copyIfPresent(format, definition, "schema");
            schema.put("json_schema", definition);
            target.put("response_format", schema);
        } else if ("json_object".equals(type)) {
            target.put("response_format", Map.of("type", "json_object"));
        } else if (!type.isBlank() && !"text".equals(type)) throw badRequest("Unsupported Responses text.format: " + type);
    }

    private Map<String, Object> responsesToAnthropic(Map<String, Object> request, boolean stream) {
        Map<String, Object> normalized = responsesToChatModel(request, stream);
        return chatToAnthropic(normalized);
    }

    private Map<String, Object> chatToAnthropic(Map<String, Object> request) {
        Map<String, Object> input = new LinkedHashMap<>(request);
        input.remove("reasoning_effort");
        input.remove("prompt_cache_options");
        Map<String, Object> target = new OpenAIChatToAnthropicMessagesRequestMapper()
                .map(input, Boolean.TRUE.equals(input.get("stream")));
        if (request.get("response_format") instanceof Map<?, ?> format
                && format.get("json_schema") instanceof Map<?, ?> definition
                && definition.get("schema") instanceof Map<?, ?> schema) {
            target.put("output_config", Map.of("format", Map.of("type", "json_schema", "schema", schema)));
        }
        return target;
    }


    private Map<String, Object> chatToResponses(Map<String, Object> request, boolean stream) {
        Map<String, Object> target = new OpenAIChatToResponsesRequestMapper().map(request, stream);
        if (request.get("response_format") instanceof Map<?, ?> format
                && format.get("json_schema") instanceof Map<?, ?> definition) {
            Map<String, Object> flattened = toMap(definition);
            flattened.put("type", "json_schema");
            target.put("text", Map.of("format", flattened));
        }
        return target;
    }

    private Map<String, Object> anthropicToChat(Map<String, Object> request, boolean stream) {
        return new AnthropicMessagesToOpenAIChatRequestMapper().map(request, stream);
    }

    private Map<String, Object> openAiToGemini(Map<String, Object> request) {
        List<Map<String, Object>> contents = new ArrayList<>();
        List<Map<String, Object>> instructions = new ArrayList<>();
        Map<String, String> calls = new LinkedHashMap<>();
        List<Map<String, Object>> functionDeclarations = new ArrayList<>();
        collectOpenAiFunctions(request.get("tools"), functionDeclarations);
        for (Map<String, Object> message : messageList(request)) {
            String role = requireText(message.get("role"), "OpenAI message role");
            if ("system".equals(role) || "developer".equals(role)) {
                appendTextParts(message.get("content"), instructions);
            } else {
                appendMessageToGemini(message, role, contents, calls);
            }
        }
        if (contents.isEmpty()) throw badRequest("Gemini requires conversation contents.");
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("contents", contents);
        Map<String, Object> config = generationConfig(request);
        if (!config.isEmpty()) target.put("generationConfig", config);
        if (!instructions.isEmpty()) target.put("systemInstruction", Map.of("parts", instructions));
        if (!functionDeclarations.isEmpty()) {
            target.put("tools", List.of(Map.of("functionDeclarations", functionDeclarations)));
            if (request.get("tool_choice") != null) target.put("toolConfig", geminiToolConfig(request.get("tool_choice")));
        }
        return target;
    }

    private Map<String, Object> generationConfig(Map<String, Object> request) {
        Map<String, Object> config = new LinkedHashMap<>();
        String tokenLimit = request.get("max_completion_tokens") != null ? "max_completion_tokens" : "max_tokens";
        copyTo(request, config, tokenLimit, "maxOutputTokens");
        copyTo(request, config, "temperature", "temperature");
        copyTo(request, config, "top_p", "topP");
        copyTo(request, config, "presence_penalty", "presencePenalty");
        copyTo(request, config, "frequency_penalty", "frequencyPenalty");
        Object stop = request.get("stop");
        if (stop instanceof String text) config.put("stopSequences", List.of(text));
        else if (stop instanceof List<?>) config.put("stopSequences", stop);
        if (request.get("response_format") instanceof Map<?, ?> responseFormat) {
            String type = string(responseFormat.get("type"), "");
            if ("json_object".equals(type)) config.put("responseMimeType", "application/json");
            else if ("json_schema".equals(type)) {
                config.put("responseMimeType", "application/json");
                Map<?, ?> definition = requireObject(responseFormat.get("json_schema"), "OpenAI response format definition");
                config.put("responseJsonSchema", requireObject(definition.get("schema"), "OpenAI response JSON schema"));
            }
        }
        return config;
    }

    private void appendMessageToGemini(Map<String, Object> message, String role,
                                       List<Map<String, Object>> contents, Map<String, String> calls) {
        if ("tool".equals(role)) {
            String id = requireText(message.get("tool_call_id"), "OpenAI tool result ID");
            String name = calls.remove(id);
            if (name == null) throw badRequest("OpenAI tool result has no matching prior function call.");
            Map<String, Object> response = Map.of("id", id, "name", name,
                    "response", Map.of("output", message.getOrDefault("content", "")));
            appendGeminiParts(contents, "user", List.of(Map.of("functionResponse", response)));
            return;
        }
        if (!"assistant".equals(role) && !"user".equals(role))
            throw badRequest("Unsupported OpenAI message role for Gemini: " + role);
        List<Map<String, Object>> parts = new ArrayList<>();
        Object rawContent = message.get("content");
        if (rawContent instanceof String text && !text.isEmpty()) parts.add(Map.of("text", text));
        else if (rawContent instanceof List<?> values) {
            for (Object item : values) parts.add(mapOpenAiContentToGemini(requireObject(item, "OpenAI message content")));
        }
        if ("assistant".equals(role) && message.get("tool_calls") instanceof List<?> toolCalls) {
            for (Object value : toolCalls) {
                Map<?, ?> call = requireObject(value, "OpenAI tool call");
                Map<?, ?> function = requireObject(call.get("function"), "OpenAI function call");
                String id = requireText(call.get("id"), "OpenAI tool call ID");
                String name = requireText(function.get("name"), "OpenAI function name");
                if (calls.putIfAbsent(id, name) != null) throw badRequest("Duplicate OpenAI tool call ID.");
                Map<String, Object> part = new LinkedHashMap<>();
                part.put("functionCall", Map.of("id", id, "name", name,
                        "args", jsonObject(string(function.get("arguments"), "{}"))));
                String signature = findSignature(call, function);
                if (signature != null) part.put("thoughtSignature", signature);
                parts.add(part);
            }
        }
        if (!parts.isEmpty()) appendGeminiParts(contents, "assistant".equals(role) ? "model" : "user", parts);
    }

    private void appendGeminiParts(List<Map<String, Object>> contents, String role, List<Map<String, Object>> parts) {
        if (!contents.isEmpty() && role.equals(contents.get(contents.size() - 1).get("role"))) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> previous = (List<Map<String, Object>>) contents.get(contents.size() - 1).get("parts");
            previous.addAll(parts);
            return;
        }
        contents.add(Map.of("role", role, "parts", new ArrayList<>(parts)));
    }

    private void appendTextParts(Object content, List<Map<String, Object>> parts) {
        if (content instanceof String text) parts.add(Map.of("text", text));
        else if (content instanceof List<?> values) {
            for (Object item : values) {
                Map<?, ?> part = requireObject(item, "OpenAI instruction part");
                parts.add(Map.of("text", requireText(part.get("text"), "OpenAI instruction text")));
            }
        }
    }

    private Map<String, Object> mapOpenAiContentToGemini(Map<?, ?> part) {
        String type = string(part.get("type"), "");
        if ("text".equals(type) || "input_text".equals(type)) return Map.of("text", string(part.get("text"), ""));
        if ("image_url".equals(type) || "input_image".equals(type)) return geminiInlineOrUrlPart(part);
        throw badRequest("Unsupported OpenAI content part for Gemini: " + type);
    }

    private Map<String, Object> geminiInlineOrUrlPart(Map<?, ?> part) {
        Object raw = part.get("image_url");
        String url = raw instanceof Map<?, ?> image ? string(image.get("url"), "") : string(raw, "");
        if (url.startsWith("data:")) {
            int separator = url.indexOf(",");
            if (separator < 0 || !url.substring(0, separator).endsWith(";base64")) {
                throw badRequest("Gemini inline images must use base64 data URLs.");
            }
            String mimeType = requireImageMime(url.substring(5, separator - ";base64".length()));
            String data = requireText(url.substring(separator + 1), "Gemini inline image data");
            return Map.of("inlineData", Map.of("mimeType", mimeType, "data", data));
        }
        URI uri = requireExternalImageUri(url);
        return Map.of("fileData", Map.of("mimeType", detectMimeType(uri.getPath()), "fileUri", url));
    }

    private URI requireExternalImageUri(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException malformed) {
            throw badRequest("Invalid image URL.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
            throw badRequest("Gemini image fileData requires a public or signed HTTPS URL.");
        }
        return uri;
    }

    private String detectMimeType(String file) {
        String path = file.toLowerCase(Locale.ROOT);
        if (path.endsWith(".jpg") || path.endsWith(".jpeg")) return "image/jpeg";
        if (path.endsWith(".png")) return "image/png";
        if (path.endsWith(".webp")) return "image/webp";
        if (path.endsWith(".heic")) return "image/heic";
        if (path.endsWith(".heif")) return "image/heif";
        throw badRequest("Image URL requires a supported file extension or a base64 data URL for Gemini.");
    }

    private void collectOpenAiFunctions(Object raw, List<Map<String, Object>> target) {
        if (!(raw instanceof List<?> tools)) return;
        for (Object value : tools) {
            Map<?, ?> item = requireObject(value, "OpenAI tool");
            String type = string(item.get("type"), "function");
            if (!"function".equals(type)) throw badRequest("Gemini GenerateContent only supports function tools in protocol conversion.");
            Map<?, ?> function = requireObject(item.get("function"), "OpenAI function tool");
            Map<String, Object> declaration = new LinkedHashMap<>();
            copyIfPresent(function, declaration, "name");
            copyIfPresent(function, declaration, "description");
            copyTo(function, declaration, "parameters", "parametersJsonSchema");
            target.add(declaration);
        }
    }

    private Map<String, Object> geminiToolConfig(Object value) {
        String mode = "AUTO";
        if (value instanceof String choice) mode = switch (choice) { case "none" -> "NONE"; case "required", "any" -> "ANY"; default -> "AUTO"; };
        else if (value instanceof Map<?, ?> choice) {
            Map<?, ?> nested = choice.get("function") instanceof Map<?, ?> function ? function : choice;
            if (nested.get("name") != null) return Map.of("functionCallingConfig", Map.of("mode", "ANY", "allowedFunctionNames", List.of(nested.get("name"))));
        }
        return Map.of("functionCallingConfig", Map.of("mode", mode));
    }

    private Map<String, Object> geminiToChat(Map<String, Object> request, boolean stream) {
        Map<String, Object> target = new LinkedHashMap<>();
        List<Map<String, Object>> messages = new ArrayList<>();
        if (request.get("systemInstruction") instanceof Map<?, ?> instruction) {
            List<Map<String, Object>> parts = new ArrayList<>();
            for (Object value : requireArray(instruction.get("parts"), "Gemini system instruction parts")) {
                Map<?, ?> part = requireObject(value, "Gemini system instruction part");
                parts.add(Map.of("type", "text", "text", requireText(part.get("text"), "Gemini system instruction text")));
            }
            messages.add(Map.of("role", "system", "content", parts));
        }
        Map<String, String> pendingCalls = new LinkedHashMap<>();
        int callIndex = 0;
        for (Object value : requireArray(request.get("contents"), "Gemini contents")) {
            Map<?, ?> content = requireObject(value, "Gemini content");
            callIndex = appendGeminiContentToChat(content, messages, pendingCalls, callIndex);
        }
        target.put("messages", messages);
        target.put("stream", stream);
        if (stream && Protocol.OPENAI_CHAT.equals(upstream)) target.put("stream_options", Map.of("include_usage", true));
        mapGeminiToolsToChat(request, target);
        mapGeminiGenerationConfigToChat(request.get("generationConfig"), target);
        return target;
    }

    private int appendGeminiContentToChat(Map<?, ?> content, List<Map<String, Object>> messages,
                                          Map<String, String> pendingCalls, int callIndex) {
        String role = switch (string(content.get("role"), "user")) {
            case "model" -> "assistant";
            case "user", "function" -> "user";
            default -> throw badRequest("Unsupported Gemini content role.");
        };
        List<Map<String, Object>> messageParts = new ArrayList<>();
        List<Map<String, Object>> toolCalls = new ArrayList<>();
        for (Object partValue : requireArray(content.get("parts"), "Gemini content parts")) {
            Map<?, ?> part = requireObject(partValue, "Gemini part");
            if (part.get("functionCall") instanceof Map<?, ?> call) {
                if (!"assistant".equals(role)) throw badRequest("Gemini function calls require model content.");
                String id = string(call.get("id"), "call_" + callIndex++);
                String name = requireText(call.get("name"), "Gemini function name");
                if (pendingCalls.putIfAbsent(id, name) != null) throw badRequest("Duplicate Gemini function call ID.");
                Object args = call.get("args");
                appendChatMessage(messages, role, messageParts, List.of());
                Map<String, Object> function = new LinkedHashMap<>();
                function.put("name", name);
                function.put("arguments", mapper.writeValueAsString(args == null ? Map.of() : requireObject(args, "Gemini function arguments")));
                Map<String, Object> toolCall = new LinkedHashMap<>();
                toolCall.put("id", id); toolCall.put("type", "function"); toolCall.put("function", function);
                Object signature = part.containsKey("thoughtSignature") ? part.get("thoughtSignature") : part.get("thought_signature");
                if (signature != null) toolCall.put("extra_content", Map.of("google", Map.of("thought_signature", requireText(signature, "Gemini thought signature"))));
                toolCalls.add(toolCall);
            } else if (part.get("functionResponse") instanceof Map<?, ?> response) {
                if (!"user".equals(role)) throw badRequest("Gemini function responses require user content.");
                appendChatMessage(messages, role, messageParts, List.of());
                messages.add(geminiToolResponseToChat(response, pendingCalls));
            } else if (!Boolean.TRUE.equals(part.get("thought"))) {
                if (!toolCalls.isEmpty()) throw badRequest("The target cannot preserve Gemini content after a function call in the same message.");
                messageParts.add(geminiPartToChat(part, role));
            }
        }
        appendChatMessage(messages, role, messageParts, toolCalls);
        return callIndex;
    }

    private void appendChatMessage(List<Map<String, Object>> messages, String role,
                                  List<Map<String, Object>> parts, List<Map<String, Object>> calls) {
        if (parts.isEmpty() && calls.isEmpty()) return;
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        if (!parts.isEmpty()) {
            message.put("content", List.copyOf(parts));
            parts.clear();
        }
        if (!calls.isEmpty()) message.put("tool_calls", calls);
        messages.add(message);
    }

    private Map<String, Object> geminiToolResponseToChat(Map<?, ?> response, Map<String, String> pendingCalls) {
        if (response.containsKey("parts")) throw badRequest("The target cannot represent Gemini multimodal function responses.");
        String name = requireText(response.get("name"), "Gemini function response name");
        String id = string(response.get("id"), "");
        if (id.isEmpty()) {
            id = pendingCalls.entrySet().stream().filter(entry -> entry.getValue().equals(name))
                    .map(Map.Entry::getKey).findFirst().orElse("");
        }
        if (!name.equals(pendingCalls.remove(id))) throw badRequest("Gemini function response has no matching prior function call.");
        Map<?, ?> result = requireObject(response.get("response"), "Gemini function response");
        return Map.of("role", "tool", "tool_call_id", id, "content", mapper.writeValueAsString(result));
    }

    private Map<String, Object> geminiPartToChat(Map<?, ?> part, String role) {
        if (part.get("text") instanceof String text) return Map.of("type", "text", "text", text);
        if (!"user".equals(role)) throw badRequest("The target cannot represent Gemini model output media in history.");
        String url;
        if (part.get("inlineData") instanceof Map<?, ?> image) {
            String mimeType = requireImageMime(image.get("mimeType"));
            url = "data:" + mimeType + ";base64," + requireText(image.get("data"), "Gemini inline image data");
        } else if (part.get("fileData") instanceof Map<?, ?> image) {
            requireImageMime(image.get("mimeType"));
            url = requireText(image.get("fileUri"), "Gemini image URL");
            URI uri = requireExternalImageUri(url);
            if ("generativelanguage.googleapis.com".equalsIgnoreCase(uri.getHost())) {
                throw badRequest("Gemini File API resources must be materialized before conversion.");
            }
        } else throw badRequest("Unsupported Gemini content part.");
        return Map.of("type", "image_url", "image_url", Map.of("url", url));
    }

    private String requireImageMime(Object value) {
        String mimeType = requireText(value, "Image MIME type");
        if (!mimeType.startsWith("image/")) throw badRequest("The target can only represent image media in conversation input.");
        return mimeType;
    }

    private void mapGeminiToolsToChat(Map<String, Object> request, Map<String, Object> target) {
        if (request.get("tools") instanceof List<?> tools) {
            List<Map<String, Object>> declarations = new ArrayList<>();
            for (Object entry : tools) {
                Map<?, ?> tool = requireObject(entry, "Gemini tool");
                if (tool.size() != 1 || !(tool.get("functionDeclarations") instanceof List<?> functions)) {
                    throw badRequest("Only Gemini function tools can be converted.");
                }
                for (Object definition : functions) {
                    Map<?, ?> function = requireObject(definition, "Gemini function declaration");
                    Map<String, Object> properties = new LinkedHashMap<>();
                    properties.put("name", requireText(function.get("name"), "Gemini function name"));
                    copyIfPresent(function, properties, "description");
                    if (function.get("parametersJsonSchema") != null) copyTo(function, properties, "parametersJsonSchema", "parameters");
                    else if (function.get("parameters") != null) properties.put("parameters", geminiSchemaToJson(function.get("parameters")));
                    declarations.add(Map.of("type", "function", "function", properties));
                }
            }
            if (!declarations.isEmpty()) target.put("tools", declarations);
        }
        if (request.get("toolConfig") instanceof Map<?, ?> config
                && config.get("functionCallingConfig") instanceof Map<?, ?> choice) {
            String mode = string(choice.get("mode"), "AUTO");
            if ("ANY".equals(mode) && choice.get("allowedFunctionNames") instanceof List<?> names && !names.isEmpty()) {
                if (names.size() == 1) target.put("tool_choice", Map.of("type", "function", "function", Map.of("name", names.get(0))));
                else target.put("tool_choice", Map.of("type", "allowed_tools", "allowed_tools", Map.of(
                        "mode", "required", "tools", names.stream().map(name -> Map.of("type", "function", "function", Map.of("name", name))).toList())));
            } else {
                target.put("tool_choice", switch (mode) {
                    case "AUTO", "MODE_UNSPECIFIED" -> "auto";
                    case "NONE" -> "none";
                    case "ANY" -> "required";
                    default -> throw badRequest("The target cannot represent Gemini tool calling mode: " + mode);
                });
            }
        }
    }

    private void mapGeminiGenerationConfigToChat(Object value, Map<String, Object> target) {
        if (!(value instanceof Map<?, ?> config)) return;
        copyTo(config, target, "maxOutputTokens", "max_completion_tokens");
        copyTo(config, target, "temperature", "temperature");
        copyTo(config, target, "topP", "top_p");
        copyTo(config, target, "stopSequences", "stop");
        copyTo(config, target, "presencePenalty", "presence_penalty");
        copyTo(config, target, "frequencyPenalty", "frequency_penalty");
        Object schema = config.get("responseJsonSchema");
        if (schema == null && config.get("responseSchema") != null) schema = geminiSchemaToJson(config.get("responseSchema"));
        if (schema != null) {
            target.put("response_format", Map.of("type", "json_schema", "json_schema",
                    Map.of("name", "response", "schema", schema)));
        } else if ("application/json".equals(config.get("responseMimeType"))) {
            target.put("response_format", Map.of("type", "json_object"));
        }
    }

    private Object geminiSchemaToJson(Object value) {
        Map<?, ?> schema = requireObject(value, "Gemini schema");
        Map<String, Object> converted = toMap(schema);
        if (schema.get("type") instanceof String type) converted.put("type", type.toLowerCase(Locale.ROOT));
        if (schema.get("items") != null) converted.put("items", geminiSchemaToJson(schema.get("items")));
        if (schema.get("properties") instanceof Map<?, ?> properties) {
            Map<String, Object> fields = new LinkedHashMap<>();
            properties.forEach((name, definition) -> fields.put(String.valueOf(name), geminiSchemaToJson(definition)));
            converted.put("properties", fields);
        }
        if (schema.get("anyOf") instanceof List<?> variants) converted.put("anyOf", variants.stream().map(this::geminiSchemaToJson).toList());
        converted.remove("propertyOrdering");
        if (Boolean.TRUE.equals(converted.remove("nullable")) && converted.get("type") instanceof String type) {
            converted.put("type", List.of(type, "null"));
        }
        return converted;
    }

    private void appendAssistantToolCall(List<Map<String, Object>> messages, Map<String, Object> call) {
        if (!messages.isEmpty() && "assistant".equals(messages.get(messages.size() - 1).get("role")) && messages.get(messages.size() - 1).get("tool_calls") instanceof List<?> existing) {
            @SuppressWarnings("unchecked") List<Map<String, Object>> calls = (List<Map<String, Object>>) existing; calls.add(call); return;
        }
        Map<String, Object> message = new LinkedHashMap<>(); message.put("role", "assistant"); message.put("tool_calls", new ArrayList<>(List.of(call))); messages.add(message);
    }

    private Map<String, Object> jsonObject(String value) {
        JsonNode node = mapper.readTree(value);
        if (node == null || !node.isObject()) throw badRequest("Tool-call arguments must contain a JSON object.");
        return mapper.convertValue(node, mapper.getTypeFactory().constructMapType(LinkedHashMap.class, String.class, Object.class));
    }

    private String findSignature(Map<?, ?> call, Map<?, ?> function) {
        String direct = googleSignature(call);
        return direct != null ? direct : googleSignature(function);
    }

    private String googleSignature(Map<?, ?> object) {
        if (!(object.get("extra_content") instanceof Map<?, ?> extra)
                || !(extra.get("google") instanceof Map<?, ?> google)
                || !google.containsKey("thought_signature")) return null;
        return requireText(google.get("thought_signature"), "Gemini thought signature");
    }

    private void rejectGeminiSignature(Map<String, Object> source) {
        if (!(source.get("input") instanceof List<?> items)) return;
        for (Object value : items) {
            if (value instanceof Map<?, ?> item && "function_call".equals(item.get("type"))
                    && (item.containsKey("thoughtSignature") || item.containsKey("thought_signature") || googleSignature(item) != null)) {
                throw badRequest("Responses function-call items cannot represent Gemini thoughtSignature.");
            }
        }
    }

    private void rejectUnsupportedCrossProviderState(Map<String, Object> request) {
        if (Protocol.GEMINI.equals(client) && request.get("cachedContent") != null) {
            throw badRequest("Gemini cachedContent must be materialized into conversation contents before cross-provider conversion.");
        }
        if (Protocol.OPENAI_RESPONSES.equals(client)
                && (request.get("previous_response_id") != null || request.get("conversation") != null)) {
            throw badRequest("Responses hosted conversation state must be materialized into input before conversion.");
        }
    }

    private void rejectMultipleCandidates(Map<String, Object> request) {
        Object count = request.get("n");
        if (count instanceof Number value && value.intValue() > MAX_CANDIDATES) throw badRequest("Cross-protocol conversion supports one generated candidate per request.");
        Object config = request.get("generationConfig");
        if (config instanceof Map<?, ?> options && options.get("candidateCount") instanceof Number value && value.intValue() > MAX_CANDIDATES) throw badRequest("Cross-protocol conversion supports one generated candidate per request.");
    }

    private void copyResponsesScalars(Map<String, Object> source, Map<String, Object> target) {
        copyIfPresent(source, target, "temperature");
        copyIfPresent(source, target, "top_p");
        copyTo(source, target, "max_output_tokens", "max_completion_tokens");
        copyIfPresent(source, target, "parallel_tool_calls");
        copyIfPresent(source, target, "prompt_cache_key");
        if (Protocol.OPENAI_CHAT.equals(upstream)) {
            copyIfPresent(source, target, "prompt_cache_retention");
            copyIfPresent(source, target, "prompt_cache_options");
            if (source.get("reasoning") instanceof Map<?, ?> reasoning) copyTo(reasoning, target, "effort", "reasoning_effort");
        }
        if (Protocol.ANTHROPIC_MESSAGES.equals(upstream)) copyIfPresent(source, target, "cache_control");
    }

    private List<Map<String, Object>> messageList(Map<String, Object> request) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object value : requireArray(request.get("messages"), "OpenAI messages")) {
            result.add(toMap(requireObject(value, "OpenAI message")));
        }
        return result;
    }

    private static Map<String, Object> toMap(Map<?, ?> value) {
        Map<String, Object> result = new LinkedHashMap<>();
        value.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private Map<?, ?> requireObject(Object value, String label) {
        if (value instanceof Map<?, ?> map) return map;
        throw badRequest(label + " must be an object.");
    }

    private List<?> requireArray(Object value, String label) {
        if (value instanceof List<?> list) return list;
        throw badRequest(label + " must be an array.");
    }

    private String requireText(Object value, String label) {
        if (value instanceof String text && !text.isBlank()) return text;
        throw badRequest(label + " must be a non-empty string.");
    }

    private String string(Object value, String fallback) {
        return value instanceof String text ? text : fallback;
    }

    private void copyIfPresent(Map<?, ?> source, Map<String, Object> target, String key) {
        copyTo(source, target, key, key);
    }

    private void copyTo(Map<?, ?> source, Map<String, Object> target, String sourceKey, String targetKey) {
        if (source.get(sourceKey) != null) target.put(targetKey, source.get(sourceKey));
    }

    private ProtocolConversionException badRequest(String message) {
        return ProtocolConversionException.badRequest(message);
    }
}
