# OpenAI、Gemini 和 Grok 图像模型 usage 计价规则

本文覆盖第一方图像生成与编辑 API。公开费率核对日期为 2026 年 12 月 24 日，币种为 USD。宿主按实际账单平台、模型版本和服务档记录生效费率。Azure OpenAI、Vertex AI 和转售渠道应使用各自的价目表。

## 计价矩阵

| 提供方 | 费用依据 | SDK 支持 |
| --- | --- | --- |
| OpenAI Images API | 文本输入、参考图输入、图片输出三项实际 Token | `Protocol.OPENAI_IMAGES` 配合 `MeteredPricingStrategy`，支持 JSON 和单张无预览 SSE |
| Gemini Developer API · Nano Banana | 输入 Token、文本及思考输出 Token、图片输出 Token，按模型及服务档定价 | `Protocol.GEMINI_IMAGE` 支持 GenerateContent JSON 和单候选 SSE。`Protocol.GEMINI_INTERACTIONS_IMAGE` 支持已完成的 JSON 响应。均复用 `MeteredPricingStrategy` |
| Grok Imagine | 公示费率按图片计，结算读取 `usage.cost_in_usd_ticks` | `Protocol.GROK_IMAGES` 支持同步生成、编辑与已完成的延迟任务 JSON。`GrokImagesPricingStrategy` 精确换算 USD |

## OpenAI GPT Image

直连 `POST /v1/images/generations` 和 `POST /v1/images/edits` 按响应级 `usage` 结算。以下为 `gpt-image-2`、GPT Image 2.5 和 2.6 所列型号的公开费率，单位为 USD / 百万 Token。仅在所用模型和端点实际支持 Batch 时选择该档。`gpt-image-2` 及其 2026-04-21 快照计划于 2027 年 2 月 10 日下线。[官方定价](https://developers.openai.com/api/docs/pricing#image-generation) · [下线公告](https://developers.openai.com/api/docs/deprecations#2026-11-10-gpt-image-2)

| 服务档 | 文本输入 | 图片输入 | 图片输出 |
| --- | ---: | ---: | ---: |
| Standard | 5.00 | 8.00 | 30.00 |
| Batch | 2.50 | 4.00 | 15.00 |

| 上游字段 | SDK 计量项 |
| --- | --- |
| `usage.input_tokens_details.text_tokens` | `text_input_tokens` |
| `usage.input_tokens_details.image_tokens` | `image_input_tokens` |
| `usage.output_tokens_details.image_tokens` | `image_output_tokens`。纯图片输出且未提供输出明细时使用 `usage.output_tokens` |

`input_tokens` 和 `total_tokens` 用于校验。`size`、`quality` 和 `n` 可用于估价和验收，实际费用按上游报告的用量结算。SDK 支持 PNG、JPEG、WebP。必要计数缺失或不一致时，图片响应仍交付，宿主根据缺少已确认用量保留待结算。[生成接口](https://developers.openai.com/api/reference/resources/images/methods/generate) · [编辑接口](https://developers.openai.com/api/reference/resources/images/methods/edit)

- SSE 的 `image_generation.completed` 和 `image_edit.completed` 提供最终 `usage`。SDK 支持 `n=1`、`partial_images=0`，从完成事件确认用量。官方对每张实际生成的预览图额外收取 100 个图片输出 Token，Standard 为 $0.003。文档未明确最终 `output_tokens` 是否已经包含这部分用量，带预览的流需要实样和账单核对。[流式说明](https://developers.openai.com/api/docs/guides/image-generation#streaming) · [预览计费](https://developers.openai.com/api/docs/guides/image-generation#partial-images-cost)
- GPT Image 2 和 2.5 的缓存输入价适用于 Responses API 的生图工具，其中 Standard 缓存文本输入 $1.25、缓存图片输入 $2 / 百万 Token。Responses 还产生主模型费用，响应未暴露生图工具的缓存命中 Token，单凭响应无法完整复算。SVG 还可返回单独计价的 `svg_usage`。[缓存与 SVG 说明](https://developers.openai.com/api/docs/guides/image-generation#cost-and-latency)

用仓库回归样本核算 Standard 费用。`1536×1024` low 生图用量为 12 / 0 / 664，费用 $0.01998。`1254×1254` low 编辑用量为 23 / 1,024 / 962，费用 $0.037167。两份无预览流式样本分别报告了相同用量。样本来自 Azure OpenAI，金额按 OpenAI 公价演算。[SDK 接入示例](extensions.md#openai-image-usage-and-pricing)

## Gemini Developer API · Nano Banana

Gemini 官方价目表按 Token 收费，单张价格是指定分辨率的图片输出费用示例。文本回复、思考、输入及适用的搜索均可能增加费用。以下为代表型号的 Standard 价格，单位为 USD / 百万 Token。[Gemini API 价格](https://ai.google.dev/gemini-api/docs/pricing)

| 模型 | 输入 | 文本及思考输出 | 图片输出 | 1K 图片输出示例 |
| --- | ---: | ---: | ---: | ---: |
| `gemini-nano-banana-3` | 1.50 | 7.50 | 30.00 | 1,120 Token，$0.0336 |
| `gemini-nano-banana-2.1` | 1.50 | 7.50 | 30.00 | 1,120 Token，$0.0336 |
| `gemini-3.1-flash-image` | 0.50 | 3.00 | 60.00 | 1,120 Token，$0.0672 |
| `gemini-3.1-flash-lite-image` | 0.25 | 1.50 | 30.00 | 1,120 Token，$0.0336 |
| `gemini-3-pro-image` | 2.00 | 12.00 | 120.00 | 1,120 Token，$0.1344 |
| `gemini-2.5-flash-image` | 0.30 | 2.50 | 30.00 | 1,290 Token，$0.0387 |

Batch 使用型号对应的价表。按上表顺序，Nano Banana 3 为 $0.75 / $3.75 / $15，Flash Lite Image 为 $0.125 / $0.75 / $15。Nano Banana 3 的 1K、2K、4K、8K 图片输出分别为 1,120、1,680、3,780、11,340 Token。`gemini-2.5-flash-image` 计划于 2027 年 3 月 15 日下线。Gemini Developer API 的 Imagen 已下线。[模型及价格](https://ai.google.dev/gemini-api/docs/pricing#gemini-nano-banana-3) · [Imagen 迁移说明](https://ai.google.dev/gemini-api/docs/imagen)

### GenerateContent 与 Interactions 用量

| 计量项 | GenerateContent 的 `usageMetadata` | Interactions 的 `usage` |
| --- | --- | --- |
| 输入总量及模态 | `promptTokenCount`、`promptTokensDetails`。工具提示另见 `toolUsePromptTokenCount` 和 `toolUsePromptTokensDetails` | `total_input_tokens`、`input_tokens_by_modality`，另有 `total_tool_use_tokens` 和 `tool_use_tokens_by_modality` |
| 缓存输入 | `cachedContentTokenCount`、`cacheTokensDetails` | `total_cached_tokens`、`cached_tokens_by_modality` |
| 图片输出 | `candidatesTokensDetails` 中 `modality=IMAGE` 的 `tokenCount` | `output_tokens_by_modality` 中 `modality=image` 的 `tokens` |
| 文本输出与思考 | `candidatesTokensDetails` 中 `TEXT` 的 `tokenCount`，加 `thoughtsTokenCount` | `output_tokens_by_modality` 中 `text` 的 `tokens`，另读取 `total_thought_tokens` 并核对最终明细 |

GenerateContent 的 `promptTokenCount` 已包含缓存命中。使用独立缓存价时，从普通输入扣除缓存用量。`candidatesTokenCount` 是候选输出汇总，`totalTokenCount` 包含提示、工具提示、思考和候选输出，可用于核验。当文本和图片单价不同，结算需要足以拆分的模态计数。Gemini 搜索生图的 grounding 按实际查询单独计费，取官方计费数量和配额口径。[GenerateContent 用量结构](https://ai.google.dev/api/generate-content#UsageMetadata) · [Interactions 用量结构](https://ai.google.dev/api/interactions) · [工具计费](https://ai.google.dev/gemini-api/docs/pricing#pricing-for-tools)

### SDK 支持

- **GenerateContent JSON** 使用 `Protocol.GEMINI_IMAGE` 和 `LlmClient.execute`。模型随 `:generateContent` URI 指定，`apiKey(...)` 生成 `x-goog-api-key`。
- **GenerateContent SSE** 仍使用 `Protocol.GEMINI_IMAGE`，需配置 `:streamGenerateContent?alt=sse` 的 `streamUri`。SDK 支持一条候选，读取到正常流结束后确认最终用量，允许用量帧出现在候选结束事件之后。宿主从 `CallOptions.completionListener` 获取确认用量。缺少候选结束状态、缺少完整用量或传输异常时，保留待结算。
- **Interactions JSON** 使用 `Protocol.GEMINI_INTERACTIONS_IMAGE` 和 `LlmClient.execute`，模型在请求体。SDK 解析 `status=completed` 响应。异步或流式任务由宿主读取终态，`interaction.completed` 可能只含部分资源，必要时通过 `GET /v1beta/interactions/{id}` 补取并交给 `UsageParser`。[官方接口](https://ai.google.dev/api/interactions)

SDK 输出四个互斥计量项。`input_tokens` 为扣除缓存后的输入，`cache_read_tokens` 为缓存输入，`text_output_tokens` 为文本与思考输出，`image_output_tokens` 为图片输出。非零候选输出须有能与总量核对的模态明细。搜索 grounding 费用由宿主按 Google 的计费查询量另行处理。现有 `Protocol.GEMINI` 提供对话用的汇总输出，图像计价请选上述专用协议。

下例使用 Nano Banana 3 的 Standard 费率。若上游报告非零缓存输入，用于结算的价表还需提供模型实际适用的缓存费率。

```java
var prices = new PriceSpec(Currency.getInstance("USD"), Map.of(
    UsageDimensions.INPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("1.50")),
    UsageDimensions.TEXT_OUTPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("7.50")),
    UsageDimensions.IMAGE_OUTPUT_TOKENS, UnitPrice.perMillionTokens(new BigDecimal("30.00"))));
var cost = response.usage().map(usage -> new MeteredPricingStrategy()
    .calculate(new PricingRequest(usage, prices, context)));
```

## Grok Imagine

`POST /v1/images/generations` 和 `POST /v1/images/edits` 的公开价目表列出 `grok-imagine-image` $0.02 / 张、`grok-imagine-image-2.0` $0.04 / 张。2.0 的实际价格还取决于分辨率、服务端生效质量和参考图。官方迁移说明列出 low 档 1K $0.04 / 张、2K $0.06 / 张，编辑每张参考图另加 $0.01。`quality=auto` 当前生图使用 low、编辑使用 medium，以实际提供的质量计费。[官方价格](https://docs.grok.com/developers/pricing#image--video-pricing) · [质量与分辨率说明](https://docs.grok.com/developers/migration/imagine-image-quality-nov-2#pricing-impact) · [生图质量](https://docs.grok.com/developers/model-capabilities/images/generation#quality)

- **结算金额**取 `usage.cost_in_usd_ticks`。这是整次请求上游报告的实收成本，已计入适用费用及折扣。$1 等于 10,000,000,000 ticks。使用整数保存 ticks，或用 `new BigDecimal(ticks).movePointLeft(10)` 精确换算，例如 `400000000` 等于 $0.04。成功响应缺少该字段时，应保留待对账，公示价可单独用于估价。[官方成本追踪](https://docs.grok.com/developers/cost-tracking)
- **Token 明细**用于观察和核验。`input_tokens_details.cached_tokens` 是 `text_tokens` 的子集。`output_tokens_details` 分别列出图片、提示词重写文本和推理 Token。已有 ticks 时费用以该字段结算一次。[Images API 参考](https://docs.grok.com/developers/rest-api-reference/inference/images)
- **延迟任务**由 `deferred=true` 提交并返回 `request_id`。轮询 `GET /v1/images/{request_id}`，在 `status=done` 时读取 `data` 与 `usage`，按 `request_id` 幂等结算。[延迟生成与编辑](https://docs.grok.com/developers/model-capabilities/images/generation#deferred-generation)

### SDK 支持

同步生成或编辑使用 `Protocol.GROK_IMAGES` 和 `LlmClient.execute`，`apiKey(...)` 生成 Bearer 认证，模型在请求体。对延迟任务，宿主负责 GET 轮询，SDK 通过 `UsageParser` 解析 `done` 响应。官方参考中的部分旧示例只包含 `image_cost`，SDK 在缺少 `cost_in_usd_ticks` 时保留待对账。[Images API 参考](https://docs.grok.com/developers/rest-api-reference/inference/images)

```java
var usage = new UsageParser().parse(rawJson, new UsageContext(Protocol.GROK_IMAGES));
var cost = usage.map(reported -> new GrokImagesPricingStrategy().calculate(
    new PricingRequest(reported, GrokImagesPricingStrategy.priceSpec(), context)));
```
