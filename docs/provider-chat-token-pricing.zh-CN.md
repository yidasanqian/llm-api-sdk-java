# OpenAI、Anthropic 和 Gemini 对话模型 usage 计价规则

本文根据三家第一方 API 的价格和 usage 文档归纳对话 token 计价口径。价格会随模型、服务档及官方调整变化，宿主应按实际结算平台提供适用的费率快照。Anthropic on Vertex AI 和 Bedrock、OpenAI 在其他云平台托管的费率不在第一方 API 价格表内。

## SDK 实现状态

以下状态以当前源码为准。**已实现**表示 SDK 从原始上游响应解析所需用量，并根据传入的费率计算；**需宿主配置**表示计算能力已具备，费率选择或生效规则由宿主处理；**未内置**表示默认解码与计价流程缺少对应能力。示例单价均由宿主传入。

| 计费规则 | 状态 | 当前覆盖范围 |
| --- | --- | --- |
| OpenAI Chat Completions / Responses 普通输入、输出和缓存读取 | 已实现 | 从总输入扣除缓存读写。输出总数包含 reasoning token |
| OpenAI 缓存写入 | 已实现 | Chat Completions 使用报告的写入总量。Responses 另外按 30 分钟、12 小时分别计价，通用写入价仅用于扣除时长明细后的剩余用量 |
| Anthropic Messages 输入、输出、缓存读取、5 分钟和 1 小时写入 | 已实现 | 直接使用普通输入量，输出总数包含 thinking token。Compaction 的迭代明细按已上报的 token 字段汇总 |
| Gemini GenerateContent 普通输入、工具提示、缓存读取、输出及思考 token | 已实现 | 工具提示计入输入，思考 token 与候选输出相加。缓存读取从普通输入扣除 |
| 长上下文整单切档 | 需宿主配置 | SDK 按协议计算用于选档的输入量，再从 PriceSpec 中选择整套 PriceTier。宿主配置模型支持范围、阈值和各档单价；SDK 按单次响应计量，会话级规则由宿主处理 |
| Fast、Ultrafast、Priority、Flex、Batch | 需宿主配置 | 同一计价器可计算各档费用。宿主根据实际请求渠道和原始响应确认生效档位，包括服务端降级场景。SDK 不会自动识别服务档或切换费率 |
| 官方费率、地区倍率、限时优惠与生效日 | 需宿主配置 | 宿主提供适用模型、服务档和地区的完整费率快照，包含有效缓存倍率。SDK 不自动维护价目或应用 1.1 倍等调价 |
| OpenAI Responses 和 Anthropic 网页搜索调用费 | 已实现 | 使用上游报告的搜索请求数和宿主提供的按次费率 |
| OpenAI 搜索内容的专用 token 计费规则 | 未内置 | SDK 读取上游报告的输入总量和可计费搜索次数。特定模型与工具模式的定额搜索 token 等规则没有独立计量 |
| Gemini Google Search grounding 调用费和免费额度 | 未内置 | 需要 Google Cloud Billing 的可计费用量及项目额度，响应中展示的查询列表不能替代账单用量 |
| Gemini 显式缓存存储费、独立计费的工具运行费用 | 未内置 | 分别需要缓存容量和存储时长，或实际工具运行用量 |
| Gemini 4 自 2027-01-12 起的隐式缓存写入费 | 未内置 | 通用计价器支持缓存写入价，但默认 Gemini 解码器未提取可计价的写入 token |
| 对话模型按文本、图像、音频等模态分价 | 未内置 | 通用对话解析器使用汇总 token。不同模态需要独立单价时，宿主需补充模态用量与计价 |
| Gemini Interactions 对话 usage | 未内置 | 本文记录其服务档规则供参考。内置 Gemini 对话用量解码针对 GenerateContent 的 usageMetadata |

## 计价矩阵

| 提供方 | 输入与缓存 | 输出 | 上下文档位 |
| --- | --- | --- | --- |
| OpenAI | 普通输入、缓存命中、缓存写入使用各自单价。Responses API 可单列 30 分钟和 12 小时 cache-write tokens | usage.output_tokens 或 completion_tokens 已包含 reasoning token，不能重复加算 | 仅有 Long 费率的模型适用长上下文价格。Responses 官方文档规定，计入 cached input 的请求输入不超过 272,000 token 时用 Short。超过时，整次请求的输入与输出使用 Long 价格 |
| Anthropic | 普通输入、cache-read、cache-write 分开计价。5 分钟与 1 小时缓存写入使用不同单价 | usage.output_tokens 已包含 thinking token | Claude Haiku 5.5 按整次请求提示长度判断 100,000 token 档位，缓存读写也包括在提示长度中。Claude 4.6 及以后所列的模型将 1M 上下文纳入标准单价 |
| Gemini Developer API | promptTokenCount 加 toolUsePromptTokenCount 构成输入。cachedContentTokenCount 适用缓存读价，不能再按普通输入收费 | candidatesTokenCount 加 thoughtsTokenCount | 官方列出的 200K 档模型按提示总量选择整张费率表。按具体模型和 Standard、Priority、Flex、Batch 服务档使用各自费率 |

reasoning 与 thinking 属于输出计费。OpenAI 的 reasoning_tokens 与 Anthropic 的 thinking_tokens 已包含在各自的输出总数中。Gemini 需要把 thoughtsTokenCount 加到 candidatesTokenCount。total_tokens 供核验。

上下文阈值为整次请求选择一套费率。Gemini 的工具提示 token 计入输入费用，当前 SDK 按官方价目表的提示长度描述使用 promptTokenCount 选档。服务档费率、模型版本和区域加价以实际上游调用为准。

## 官方 Standard 费率示例

以下为第一方标准服务档公开价格，单位为 USD/百万 token。Long 栏用于有多档价的模型。上下文价表用 SDK 的左闭右开区间表示。例如 OpenAI GPT-5.4 的 Long 档从 272,001 开始，Claude Haiku 5.5 从 100,001 开始，Gemini 3.1 Pro Preview 从 200,001 开始。Flex、Batch、Priority、Fast、区域路由和限时优惠的有效费率应按实际生效档位提供。

| 模型与档位 | 普通输入 | 缓存读取 | 5m 写入 | 1h 写入 | 30m 写入 | 12h 写入 | 输出 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| GPT-5.4 Short / Long | 2.50 / 5.00 | 0.25 / 0.50 | — | — | — | — | 15.00 / 22.50 |
| GPT-5.6 Terra Short / Long | 2.00 / 4.00 | 0.20 / 0.40 | — | — | 2.50 / 5.00 | 5.00 / 10.00 | 12.00 / 18.00 |
| Claude Sonnet 4.6 | 3.00 | 0.30 | 3.75 | 6.00 | — | — | 15.00 |
| Claude Haiku 5.5 短 / 长 | 0.10 / 0.50 | 0.01 / 0.05 | 0.125 / 0.625 | 0.20 / 1.00 | — | — | 0.50 / 2.50 |
| Gemini 3.1 Pro Preview 短 / 长 | 2.00 / 4.00 | 0.20 / 0.40 | — | — | — | — | 12.00 / 18.00 |
| Gemini 3.8 Flash 至 2026-12-31 | 0.75 | 0.075 | — | — | — | — | 3.75 |
| Gemini 3.8 Flash 自 2027-01-01 | 1.50 | 0.15 | — | — | — | — | 7.50 |
| Gemini 3.5 Flash-Lite | 0.30 | 0.03 | — | — | — | — | 2.50 |

server-side 搜索另收调用费。OpenAI Web search 价格按模型和 search 模式为每千次 10 或 25 美元，搜索结果 token 是否另计也按所选模式。Anthropic web search 为每千次 10 美元，加搜索结果按普通输入计 token。Gemini 3 及以后 Google Search grounding 每月共享 5,000 次免费查询，超出后每千次 14 美元。Gemini 2.5 按 grounded prompt 每千次 35 美元，并有另行规定的每日免费 RPD。web_fetch 不收额外调用费。

## Fast 与 Priority 服务档

Flash / Flash-Lite 是 Gemini 的模型系列，每个型号都有自己的价目。Fast / Priority 是同一模型可选的付费加速档。下面按普通输入 / 缓存读取 / 输出列出示例，单位为 USD/百万 token。

| 模型 | Standard | 加速档 | 适用范围 |
| --- | --- | --- | --- |
| GPT-5.6 Sol Short | 5 / 0.50 / 30 | Fast 10 / 1 / 60 | Fast Short 的 30 分钟和 12 小时写入为 12.50 和 25。Long Fast 的输入 / 缓存读 / 输出为 20 / 2 / 90，两档写入为 25 和 50 |
| Claude Opus 5.5 | 4 / 0.20 / 20 | Fast 8 / 0.40 / 40 | Fast 费率适用完整上下文。5 分钟和 1 小时写入按 Fast 普通输入价的 1.25 倍和 2 倍，即 10 和 16 USD/百万 token。适用美国专属推理的请求再对 token 单价乘 1.1 |
| Gemini 3.8 Flash 至 2026-12-31 | 0.75 / 0.075 / 3.75 | Priority 1.35 / 0.135 / 6.75 | 自 2027-01-01，Standard 为 1.50 / 0.15 / 7.50，Priority 为 2.70 / 0.27 / 13.50 |

- **OpenAI** 请求支持 service_tier=fast 或 priority。结算读 Responses / Chat Completions 回包的 service_tier。GPT-5.6 及更早模型可回 priority。触发流量爬升限制而降档时返回 default，按 Standard 计价。Ultrafast 有独立价格和可用模型。 [Fast mode](https://developers.openai.com/api/docs/guides/fast-mode) · [价格页](https://developers.openai.com/api/docs/pricing)
- **Anthropic** 请求使用 speed=fast，结算读 Messages 回包的 usage.speed，并结合 usage.service_tier 与 inference_geo。官方 Fast 缓存倍率作用在 Fast 输入价上。容量或限额不足可返回 429 或 529，成功重试按该次返回的速度计价。 [Fast mode](https://platform.claude.com/docs/en/build-with-claude/fast-mode) · [价格页](https://platform.claude.com/docs/en/about-claude/pricing#fast-mode-pricing)
- **Gemini** Priority inference 指南列出 Interactions API 的加速请求方式，流量超限可降到 Standard。检查 Interactions 响应的 service_tier。GenerateContent usageMetadata.serviceTier 定义也有服务档字段，具体入口以 API 支持范围为准。 [Priority inference](https://ai.google.dev/gemini-api/docs/priority-inference) · [Interactions API](https://aistudio.google.com/api-reference/interactions-api) · [GenerateContent usage](https://ai.google.dev/api/generate-content#UsageMetadata) · [价格页](https://ai.google.dev/gemini-api/docs/pricing)

**SDK 状态为需宿主配置。** 对于已支持 usage 解码的对话协议，调用方从原始 JSON 或 CallOptions.rawEventHandler 读取实际服务档，并按模型、服务档和费率生效时间选择 PriceSpec。配置长上下文档位后，TokenPricingStrategy 再按用量选取对应的 PriceTier。

## usage 字段到 SDK 计量项

### OpenAI

OpenAI Chat Completions 和 Responses 分别提供 prompt_tokens/completion_tokens 与 input_tokens/output_tokens。SDK 解析成 input_tokens、output_tokens，并另外解析缓存字段。输入分解采用普通输入 = 总输入 - 缓存读取 - 缓存写入。

| 上游字段 | SDK 计量项 |
| --- | --- |
| prompt_tokens 或 input_tokens | raw_input_tokens |
| 普通输入部分 | input_tokens |
| prompt_tokens_details.cached_tokens 或 input_tokens_details.cached_tokens | cache_read_tokens |
| cache_write_tokens_details.ttl_30m_tokens | cache_write_30m_tokens |
| cache_write_tokens_details.ttl_12h_tokens | cache_write_12h_tokens |
| cache_write_tokens | 解析保留总量。计价时扣除已有时长费率的分项，对剩余写入套用通用写入价 |
| completion_tokens 或 output_tokens | output_tokens |
| Responses tool_usage.web_search.num_requests | web_search_requests |

Chat Completions 流式请求需设置 stream_options.include_usage=true 才能收到最终 usage。Responses 流使用 response.completed 或 response.incomplete 携带的 usage 结算。OpenAI Responses 的 tool_usage.web_search.num_requests 是官方标记的 billable search requests。最终显示的搜索结果数不能替代其计费数量。

### Anthropic

Messages API 的 input_tokens、cache_creation_input_tokens、cache_read_input_tokens 与 output_tokens 是核心计费字段。cache_creation.ephemeral_5m_input_tokens 和 ephemeral_1h_input_tokens 对应不同写入时长单价。cache_read 单价按模型区分，可能分别为普通输入价的 0.025、0.05 或 0.1 倍。

服务器端搜索由 usage.server_tool_use.web_search_requests 报告额外调用数。Web fetch 的抓取内容按标准输入 token 计价。客户端工具调用、工具结果、工具 schema 和自动注入的工具提示也计入正常的输入输出用量。

实际生效的 service_tier、inference_geo 和 speed 可关联服务档费率。Claude 4.6 及以后通过 Anthropic API 使用美国专属推理区时，全部 token 单价乘以 1.1。Fast mode、Priority 和 Batch 等能力根据实际模型价表套用。第三方云平台的独立区域单价服从该平台价格表。

Anthropic 启用 context compaction 时还需处理 usage.iterations。官方说明顶层输入和输出用量可能排除 compaction iteration，因此要累计 iterations 里的用量。SDK 累加迭代里提供的输入、输出、缓存读写与 TTL 分类，并按顶层 server_tool_use 统计搜索次数。

### Gemini

GenerateContent 的 promptTokenCount 表示提示总量且包括缓存部分。toolUsePromptTokenCount 是 tool-use prompts 的 token 数，totalTokenCount 定义为 prompt、tool-use prompt、thoughts 与候选输出之和。计价输入总量因此需包含 promptTokenCount 与 toolUsePromptTokenCount。cachedContentTokenCount 从输入总量中单独按缓存命中价计费。输出是 candidatesTokenCount 加 thoughtsTokenCount。

显式缓存资源的 token-hour 存储费按缓存容量与存储时长计量。Gemini 3 及以后的 grounding with Google Search 按实际执行的非空搜索查询计费。响应中列出的查询可能遗漏多步骤推理执行的内部搜索，以 Google Cloud Billing 的用量为准。

Google 当前文档称 implicit caching 无存储费。自 2027-01-12 起，Gemini 4 cache writes 使用基础输入费率的 1.25 倍，cache reads 使用 0.05 倍，Batch API 暂不遵循新写入费率。**缓存读取已实现，Gemini 4 写入费用未内置。** 宿主提供缓存读取单价。计算写入费用需要另外取得上游确认的写入 token。

## SDK 支持与边界

SDK 从原始上游 JSON 或经确认的 SSE usage 读取用量。缺少完整的输入或输出，或有非零计量项缺少费率时，计价失败。web_search_requests 的单位是 request，按次费率可用 UnitPrice.perUnit 提供。汇率、优惠和结算舍入由宿主处理。

## 官方资料

- OpenAI [API pricing](https://developers.openai.com/api/docs/pricing) | [Responses API](https://developers.openai.com/api/reference/resources/responses/methods/create) | [Chat Completions](https://developers.openai.com/api/reference/resources/chat) | [Prompt caching](https://developers.openai.com/api/docs/guides/prompt-caching) | [Reasoning models](https://developers.openai.com/api/docs/guides/reasoning)
- Anthropic [API pricing](https://platform.claude.com/docs/en/about-claude/pricing) | [Messages API](https://platform.claude.com/docs/en/api/messages/create) | [Prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) | [Compaction usage](https://platform.claude.com/docs/en/build-with-claude/compaction-threshold#understanding-usage)
- Google Gemini [Gemini API pricing](https://ai.google.dev/gemini-api/docs/pricing) | [GenerateContent usage](https://ai.google.dev/api/generate-content#UsageMetadata) | [Context caching](https://ai.google.dev/gemini-api/docs/caching) | [Search billing](https://ai.google.dev/gemini-api/docs/google-search#pricing)

核对日期为 2026-12-24。模型目录、费率、促销和服务区策略会更新，使用结算时适用的官方价表。
