# Protocol support and limitations

Protocol identifiers describe wire formats, not commercial providers. OpenAI-compatible endpoints may be hosted by many providers; select the protocol from the actual upstream endpoint, not from the client-facing route or provider name.

The built-in bridges translate the currently supported text, function-tool and multimodal content structures; they are not lossless schema-to-schema translators. Request mappers construct destination-specific payloads and can omit source-only fields or unsupported content blocks. They remove or rewrite model-related fields; the host must assign the actual upstream deployment model through the endpoint configuration.

Important preserved boundaries:

- Chat to Responses drops Chat-only fields and unsupported role/content/tool variants according to the existing mapper. Responses hosted state is not reconstructed by the converter.
- Messages/Chat adapters translate tools and supported content; vendor-specific features outside their tested mappings are not automatically portable.
- A Chat `[DONE]` marker is not a Responses terminal event. Final Responses usage must be observed from `response.completed` or `response.incomplete` before conversion ends.
- Built-in bridges require the upstream protocol's terminal event: Chat `[DONE]`, Responses `response.completed`/`response.incomplete`, or Anthropic `message_stop`. HTTP EOF alone does not synthesize success. Missing termination fails before output or becomes a destination-protocol error after output has started.
- Responses tool-argument deltas retain only a character count and SHA-256 prefix digest. Final snapshots can supply a missing suffix, but inconsistent snapshots are ignored and deltas after a final snapshot are rejected. Digest comparison follows UTF-16 code units so split surrogate pairs do not depend on SSE boundaries.
- Anthropic usage can span `message_start` and `message_delta`; Gemini intermediate cumulative counters are not automatically final usage.
- OpenAI cached input is a subset of input; Anthropic cache creation/read accounting differs. Quote normalized upstream meters, never parse the mapped response to derive a bill.
- Gemini GenerateContent, Chat Completions, Responses and Messages share a built-in 12-direction bridge matrix. New conversion pairs support one generated candidate per request. Supported input modalities, function tools and schema options are subject to the actual upstream model and endpoint.
- Seedance video task JSON is supported natively for authoritative succeeded-only usage and six-tier output-token pricing. Task tables, polling, ownership, settlement and deletion remain host responsibilities.
- Binary image/audio, realtime WebSocket sessions, other async video lifecycles and Responses database-backed state are outside the current transport scope.

For each new feature, add concrete JSON/SSE fixtures and document how unsupported fields behave. Do not claim support based only on successful compilation or a single happy-path response.

## Prompt caching

OpenAI and Gemini perform implicit prefix caching on eligible models. Keep the same target model, endpoint and account and a stable sequence of instructions, tool declarations and input parts. An upstream cache read is visible in the provider’s usage when a hit is observed. Gemini `cachedContent` identifies provider-hosted context. Supply its full contents and remove the resource reference before bridging to a different protocol.

Messages prompt caching requires `cache_control`. Chat-to-Messages continues to interpret a non-blank `prompt_cache_key` as opt-in. For any route to Messages, use `bridge.mapRequest(request, stream, new BridgeRequestOptions(true))` to opt in explicitly. It adds the native top-level `{"type":"ephemeral"}` with the provider’s default TTL and preserves an already mapped `cache_control` value.

Use the original upstream JSON or SSE usage for billing. The mapped response emits the counters that its client protocol can represent. OpenAI and Gemini input totals include cached reads, whereas Anthropic reports uncached input, cache reads and cache creation separately. Gemini streaming confirms final usage after the native finish marker and clean transport completion so a usage-only tail can be consumed.

The [manual verification example](../examples/basic/README.md#manual-live-protocol-verification) validates the configured model per route and can probe cache reads with a fixed prefix.
