# Community extensions

Extensions are explicit Java objects passed by the host. There is no classpath scanning, network-loaded code, global registry or pricing DSL.

## Protocol conversion

`Protocol` is an open value type. Built-in IDs are `openai-chat`, `openai-responses`, `anthropic-messages`, `gemini`, `seedance-video`, `embeddings` and `rerank`. A new wire format can use `Protocol.of("community-format-v1")`; compare protocols by value, not object identity.

Implement `ProtocolAdapter` for one **client -> upstream** pair. Its five operations cover request mapping, non-stream response mapping, stream mapping, first-output readiness and HTTP error mapping. Stream mapping must also translate protocol error events. The return response is mapped in the reverse direction to the client protocol.

```java
var registry = ProtocolAdapterRegistry.builder()
    .register(Protocol.GEMINI, Protocol.OPENAI_CHAT, new GeminiToChatAdapter())
    .build();
var bridge = new ProtocolBridge(Protocol.GEMINI, Protocol.OPENAI_CHAT, registry);
```

All 12 directional pairs among OpenAI Chat, OpenAI Responses, Anthropic Messages and Gemini have built-in adapters. To supply your own adapter for a built-in pair, omit `.builtins()` and register the pair in an empty registry as shown. For a new protocol, call `.builtins()` and register a pair with a distinct `Protocol.of(...)` value. Duplicate registrations remain errors. Same-protocol conversion is pass-through.

Contributor tests must cover:

- Request text, tools, supported content parts, unknown/unsupported fields and preservation of the original input.
- JSON and SSE responses, terminal events, HTTP errors and in-stream errors.
- A fresh stream session and readiness predicate for each attempt; interleaved concurrent calls cannot share state.
- One subscription to the input stream, backpressure/cancellation propagation and no eager subscribe or full-stream collection.
- Usage observed from the original upstream body before mapping. Mapping must never fabricate authoritative usage.

The core module's `ProtocolAdapterRegistryTest` and mapper fixtures provide executable registration and conversion examples. Add a contributor adapter as a separate Maven library depending on `llm-api-sdk-core`; users register it without changing SDK source.

## Usage decoding

Register a `UsageDecoder` through immutable `UsageParser.withDecoder(protocol, decoder)`. It receives the JSON tree and `UsageContext` and returns optional normalized usage. Unknown fields remain absent rather than becoming zeros. Meters use a name, BigDecimal quantity, explicit unit and attributes.

Streaming additionally needs protocol-specific confirmation and termination semantics. Supply a per-call stream decoder through `withStreamDecoder`; JSON decoder registration alone must not make every intermediate SSE counter authoritative. Use confirmed usage for billing, and expose partial observations separately.

Built-in streaming parsing uses the supplied `UsageParser` mapper and its JSON read constraints. Anthropic state retains only supported numeric token/cache/TTL counters and aggregates iteration counters before storage. Extra provider usage fields require a stream decoder; arbitrary JSON fields are not accumulated across events.

## Usage pricing

`PricingStrategy.calculate(PricingRequest)` is the common boundary. Its input contains `Usage`, a `PriceSpec` and a `PricingContext`; its output is `CostBreakdown`. The host selects the billable instant (for example request acceptance or task completion) and time zone. Strategies never read the system clock or fetch prices.

## OpenAI image usage and pricing

Use `Protocol.OPENAI_IMAGES` with `LlmClient.execute` for `/v1/images/generations` and JSON `/v1/images/edits`. For PNG, JPEG and WebP, the SDK exposes three disjoint upstream meters when the response contains usable billing details. A successful response may still have empty usage. The host can keep that request pending settlement while returning the original image body.

The example uses the published Standard rates in USD per million tokens. Supply the applicable rate card for your upstream account. [OpenAI image generation pricing](https://developers.openai.com/api/docs/pricing#image-generation)

```java
var prices = new PriceSpec(Currency.getInstance("USD"), Map.of(
    UsageDimensions.TEXT_INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("5")),
    UsageDimensions.IMAGE_INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("8")),
    UsageDimensions.IMAGE_OUTPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("30"))));
var cost = response.usage().map(usage -> new MeteredPricingStrategy()
    .calculate(new PricingRequest(usage, prices, context)));
```

Use `LlmClient.stream` for single-image SSE generation and JSON edits with `n=1` and `partial_images=0`. Both parameters can be omitted to use the API defaults. Confirmed usage is available through `CallOptions.completionListener` when the completed event reports all required counters. Streams that end before the completed event or contain unexpected previews leave usage unconfirmed. [OpenAI image streaming](https://developers.openai.com/api/docs/guides/image-generation#streaming)

For Gemini use `Protocol.GEMINI_IMAGE` or `Protocol.GEMINI_INTERACTIONS_IMAGE` with `MeteredPricingStrategy`. For Grok use `Protocol.GROK_IMAGES` with `GrokImagesPricingStrategy` and its fixed USD conversion card. See [image usage and pricing by provider (Chinese)](provider-image-token-pricing.zh-CN.md) for supported endpoints and examples.

## Peak and off-peak pricing

`PeakOffPeakPricingStrategy` selects a complete rate card before delegating to a pricing strategy such as `TokenPricingStrategy`. Pass the peak card in `PricingRequest` and the off-peak card to the strategy constructor. Both cards must have the same currency. The selected card supplies all rates and context tiers for the calculation.

A request uses the peak card when its billable instant, converted to the context's time zone, falls on a configured peak weekday, outside the supplied holiday dates and within a peak window. A window includes its start and excludes its end. An end of `00:00` means the end of that local date. Split a window such as `22:00–02:00` into `22:00–00:00` and `00:00–02:00`. Each segment follows its own date's weekday and holiday rules.

DeepSeek uses Beijing time. Monday through Friday, `09:00–12:00` and `14:00–18:00` are peak windows. Weekends and Chinese public holidays are off-peak all day, and off-peak rates are half the peak rates. This example uses the published `deepseek-flash` rates in CNY per million tokens. The host supplies normalized upstream `usage`, a `billableAt` instant and the applicable `chinesePublicHolidays` as a `Set<LocalDate>`. Keep both cards and the holiday dates current with the provider's tariff. [DeepSeek pricing](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)

```java
var cny = Currency.getInstance("CNY");
var peak = new PriceSpec(cny, Map.of(
    UsageDimensions.CACHE_READ_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("0.04")),
    UsageDimensions.INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("2")),
    UsageDimensions.OUTPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("8"))));
var offPeak = new PriceSpec(cny, Map.of(
    UsageDimensions.CACHE_READ_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("0.02")),
    UsageDimensions.INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("1")),
    UsageDimensions.OUTPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("4"))));
var strategy = new PeakOffPeakPricingStrategy(
    new TokenPricingStrategy(), offPeak, EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
    List.of(new PeakWindow(LocalTime.of(9, 0), LocalTime.NOON),
            new PeakWindow(LocalTime.of(14, 0), LocalTime.of(18, 0))),
    chinesePublicHolidays);
var context = new PricingContext(billableAt, ZoneId.of("Asia/Shanghai"));
var cost = strategy.calculate(new PricingRequest(usage, peak, context));
```

## Video usage and pricing

- **Seedance:** `Protocol.SEEDANCE_VIDEO` has a built-in succeeded-only usage decoder and `SeedanceVideoPricingStrategy`. It bills actual output tokens with six caller-supplied rates selected by final resolution and an explicit `has_video_input` pricing attribute. See [Seedance video tasks](seedance-video.md). Task persistence, polling and settlement remain host-owned.
- **Custom video:** a decoder can emit `video_seconds`, quantity `2.5`, unit `second`, with attributes such as `resolution=1080p`. A strategy selects the explicit rate from those attributes and delegates to `MeteredPricingStrategy`. Integer-only token counters do not limit video measurements.
- **Different units:** the same meter can be priced per second, per frame or per pixel only when its usage unit matches the selected rate. Conversion requires an explicit caller/provider contract; the SDK does not infer it.
- **Currencies:** each price specification and result has one currency. FX remains an explicit host operation.

The pricing tests demonstrate a fractional-duration custom video charge and the Seedance six-tier output-token calculation using invented rates.
