package io.github.yidasanqian.llm.usage;

import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Optional;

import static io.github.yidasanqian.llm.usage.UsageDimensions.CACHE_READ_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.IMAGE_OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.INPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageDimensions.TEXT_OUTPUT_TOKENS;
import static io.github.yidasanqian.llm.usage.UsageParser.number;

final class GeminiImageUsage {
    private static final Fields GENERATE_CONTENT = new Fields(
            "promptTokenCount", "cachedContentTokenCount", "cacheTokensDetails", "toolUsePromptTokenCount",
            "toolUsePromptTokensDetails", "candidatesTokenCount", "thoughtsTokenCount", "totalTokenCount",
            "candidatesTokensDetails", "tokenCount");
    private static final Fields INTERACTIONS = new Fields(
            "total_input_tokens", "total_cached_tokens", "cached_tokens_by_modality", "total_tool_use_tokens",
            "tool_use_tokens_by_modality", "total_output_tokens", "total_thought_tokens", "total_tokens",
            "output_tokens_by_modality", "tokens");

    private GeminiImageUsage() { }

    static Optional<Usage> parseGenerateContent(JsonNode root) {
        if (root.hasNonNull("error")) return Optional.empty();
        return parse(root.path("usageMetadata"), GENERATE_CONTENT);
    }

    static Optional<Usage> parseInteraction(JsonNode root) {
        if (root.hasNonNull("error") || !"completed".equals(root.path("status").asString(""))) return Optional.empty();
        return parse(root.path("usage"), INTERACTIONS);
    }

    private static Optional<Usage> parse(JsonNode usage, Fields fields) {
        try {
            Long prompt = number(usage, fields.prompt());
            Long candidates = number(usage, fields.candidates());
            if (prompt == null || candidates == null) return Optional.empty();

            long cache = optionalCounter(usage, fields.cache(), fields.cacheDetails(), fields.modalityCount());
            long tools = optionalCounter(usage, fields.tools(), fields.toolDetails(), fields.modalityCount());
            Long thoughtCount = number(usage, fields.thoughts());
            long thoughts = thoughtCount == null ? 0 : thoughtCount;
            if (cache > prompt) return Optional.empty();

            long input = Math.addExact(prompt, tools);
            long output = Math.addExact(candidates, thoughts);
            long countedTotal = Math.addExact(input, output);
            Long total = number(usage, fields.total());
            if (total != null && total != countedTotal) return Optional.empty();

            long image = imageOutputTokens(usage.path(fields.outputDetails()), fields.modalityCount(), candidates);
            return Optional.of(Usage.upstream(Map.of(
                    INPUT_TOKENS, UsageMeasurement.tokens(input - cache),
                    CACHE_READ_TOKENS, UsageMeasurement.tokens(cache),
                    TEXT_OUTPUT_TOKENS, UsageMeasurement.tokens(output - image),
                    IMAGE_OUTPUT_TOKENS, UsageMeasurement.tokens(image))));
        } catch (IllegalArgumentException | ArithmeticException invalidUsage) {
            // Missing or inconsistent billing metadata can leave the image response usable.
            return Optional.empty();
        }
    }

    private static long optionalCounter(JsonNode usage, String field, String detailsField, String countField) {
        Long count = number(usage, field);
        long aggregate = count == null ? 0 : count;
        JsonNode details = usage.path(detailsField);
        if (details.isMissingNode() || details.isNull()) return aggregate;
        if (!details.isArray()) throw new IllegalArgumentException("Expected an array: " + detailsField);
        long sum = 0;
        for (JsonNode detail : details) {
            sum = Math.addExact(sum, modalityCount(detail, countField));
        }
        if (sum != aggregate) throw new IllegalArgumentException("Inconsistent usage counter: " + field);
        return aggregate;
    }

    private static long imageOutputTokens(JsonNode details, String countField, long candidates) {
        if ((details.isMissingNode() || details.isNull()) && candidates == 0) return 0;
        if (!details.isArray()) throw new IllegalArgumentException("Missing output modality usage");
        long image = 0;
        long text = 0;
        for (JsonNode detail : details) {
            long count = modalityCount(detail, countField);
            switch (detail.path("modality").asString("")) {
                case "IMAGE", "image" -> image = Math.addExact(image, count);
                case "TEXT", "text" -> text = Math.addExact(text, count);
                default -> {
                    if (count != 0) throw new IllegalArgumentException("Unsupported output modality");
                }
            }
        }
        if (Math.addExact(image, text) != candidates) {
            throw new IllegalArgumentException("Output modality usage does not match candidate tokens");
        }
        return image;
    }

    private static long modalityCount(JsonNode detail, String countField) {
        Long count = number(detail, countField);
        if (count == null) throw new IllegalArgumentException("Missing modality token count");
        return count;
    }

    private record Fields(String prompt, String cache, String cacheDetails, String tools, String toolDetails,
                          String candidates, String thoughts, String total, String outputDetails, String modalityCount) { }
}
