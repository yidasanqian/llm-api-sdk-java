package io.github.yidasanqian.llm.bridge;

/** Per-call options which affect client-to-upstream protocol conversion. */
public record BridgeRequestOptions(boolean anthropicPromptCaching) {
    public static final BridgeRequestOptions DEFAULT = new BridgeRequestOptions(false);
}
