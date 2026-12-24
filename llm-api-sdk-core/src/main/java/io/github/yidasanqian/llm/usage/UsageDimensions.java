package io.github.yidasanqian.llm.usage;

/** Standard usage dimensions. Custom meters can use additional names without changing the SDK. */
public final class UsageDimensions {
    public static final String RAW_INPUT_TOKENS = "raw_input_tokens";
    public static final String INPUT_TOKENS = "input_tokens";
    public static final String OUTPUT_TOKENS = "output_tokens";
    public static final String TEXT_INPUT_TOKENS = "text_input_tokens";
    public static final String IMAGE_INPUT_TOKENS = "image_input_tokens";
    public static final String TEXT_OUTPUT_TOKENS = "text_output_tokens";
    public static final String IMAGE_OUTPUT_TOKENS = "image_output_tokens";
    public static final String COST_IN_USD_TICKS = "cost_in_usd_ticks";
    public static final String TOTAL_TOKENS = "total_tokens";
    public static final String CACHE_READ_TOKENS = "cache_read_tokens";
    public static final String CACHE_WRITE_TOKENS = "cache_write_tokens";
    public static final String CACHE_WRITE_5M_TOKENS = "cache_write_5m_tokens";
    public static final String CACHE_WRITE_1H_TOKENS = "cache_write_1h_tokens";
    public static final String CACHE_WRITE_30M_TOKENS = "cache_write_30m_tokens";
    public static final String CACHE_WRITE_12H_TOKENS = "cache_write_12h_tokens";
    public static final String TIER_BASIS_TOKENS = "tier_basis_tokens";
    public static final String REQUESTS = "requests";
    public static final String WEB_SEARCH_REQUESTS = "web_search_requests";
    public static final String TOKEN_UNIT = "token";
    public static final String USD_TICK_UNIT = "usd_tick";
    public static final String REQUEST_UNIT = "request";
    private UsageDimensions() { }
}
