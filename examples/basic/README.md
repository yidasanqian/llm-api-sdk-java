# Standalone consumer

This example has no SDK parent and is intentionally outside its Maven reactor. It proves that installed or published artifacts expose sufficient transitive dependencies.

From the SDK root, install the SDK, then run:

```shell
mvn "-Dmaven.test.skip=true" install
mvn -f examples/basic/pom.xml test
mvn -f examples/basic/pom.xml org.codehaus.mojo:exec-maven-plugin:3.5.0:java -Dexec.mainClass=example.StandaloneExample
```

The default main only maps and prices a local fixture. To make a real, potentially billable model request, explicitly set `LLM_ENDPOINT` (the full Chat Completions URL), `LLM_MODEL` and `LLM_API_KEY`, and add `-Dexec.args=call`. Do not put keys in source files or command-line arguments.

The example defaults to `0.3.0`. Before Central publication, install the SDK from the repository root. After publication, verify the same version with an empty Maven local repository to confirm resolution from Central.

## Manual live protocol verification

`example.LiveProtocolVerification` sends potentially billable requests when invoked explicitly. Configure the targets you intend to verify.

| Variable | Value |
| --- | --- |
| `LLM_TEST_BASE_URL` | API root, for example `https://your-gateway.example/api`; do not include `/v1`, credentials, query parameters or a fragment |
| `LLM_TEST_API_KEY` | A valid key authorized for the selected models |
| `LLM_TEST_CHAT_MODEL` | Model available through `/v1/chat/completions` |
| `LLM_TEST_RESPONSES_MODEL` | Model available through `/v1/responses` |
| `LLM_TEST_MESSAGES_MODEL` | Model available through `/v1/messages` |
| `LLM_TEST_GEMINI_MODEL` | Model available through `/v1beta/models/{model}:generateContent`; `provider/model` is supported |

For provider-specific roots and keys, set `LLM_TEST_<TARGET>_BASE_URL` and `LLM_TEST_<TARGET>_API_KEY`, where `<TARGET>` is `CHAT`, `RESPONSES`, `MESSAGES` or `GEMINI`. A direction can override the root, key and model with `LLM_TEST_BASE_URL_<SOURCE>_TO_<TARGET>`, `LLM_TEST_API_KEY_<SOURCE>_TO_<TARGET>` and `LLM_TEST_MODEL_<SOURCE>_TO_<TARGET>`. For example, `LLM_TEST_MODEL_CHAT_TO_GEMINI` selects the target Gemini model for requests originating in Chat Completions. Route settings take precedence, then target settings, then the shared root and key. Use the matching API root and key for each provider. Keep credentials in environment variables and out of source files, Maven arguments and logs.

After installing the SDK, run from the SDK root:

```shell
mvn -f examples/basic/pom.xml compile org.codehaus.mojo:exec-maven-plugin:3.5.0:java -Dexec.mainClass=example.LiveProtocolVerification "-Dexec.args=route openai-chat:gemini sse"
```

`route <client>:<upstream> <json|sse>` runs one request. The protocol identifiers are `openai-chat`, `openai-responses`, `anthropic-messages` and `gemini`. Use `native-only` for the eight native cases, `bridge-only` for the 24 cross-protocol cases, or `all` (the default) for 32 sequential requests. All modes validate text, target and mapped protocol termination, and confirmed input/output usage from the original upstream. Each call requests a short answer with a 64-token cap and a 90-second timeout. Choose a model that accepts the generated parameters and can emit text within that budget, including any reasoning tokens it consumes.

### Cache verification

Use `cache <client>:<upstream> <json|sse>` to run a warm-up and one sequential replay against the same configured target. Set `LLM_TEST_CACHE_PREFIX` to synthetic shared text and set `LLM_TEST_CACHE_PREFIX_TOKENS` to its token count for the configured model. Set `LLM_TEST_CACHE_MINIMUM_TOKENS` to that model's documented threshold. The prefix must exceed the threshold. Use `LLM_TEST_CACHE_MINIMUM_TOKENS=unsupported` when the configured model has no applicable caching support. This reports `UNSUPPORTED` without invoking the model.

OpenAI and Gemini replay the same prefix with a different suffix. Anthropic replays the complete prompt to match its automatic cache breakpoint. Chat → Messages exercises the existing `prompt_cache_key` behavior. Other Messages targets exercise the explicit bridge request option. The report includes upstream read and write counters for both calls. A positive replay read is `HIT`, zero is `NOT_OBSERVED`, and an absent counter is `COUNTER_MISSING`. A successful request does not imply a cache hit.

The tool reports the direction, configured target model and host, transport result, and counters. It does not log credentials, prompts or response bodies. Requests are not retried. Record live results with the target model and route, and use the offline fixtures for tool, multimodal and error mapping contracts. When using a gateway, its internal upstream routing and billing require separate evidence.
