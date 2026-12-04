package com.code.aigateway.core.stats;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 模型价格表：基于常见模型的公开定价估算费用
 * <p>
 * 价格单位：USD / 百万 Token。
 * 支持缓存读取折扣价、Anthropic 5 分钟（1.25x）/ 1 小时（2.0x）缓存写入溢价。
 * 未匹配的模型使用默认价格。
 * </p>
 */
public final class ModelPriceTable {

    /** 默认价格：输入 $1.00 / 百万 Token，缓存读为输入价 1/10，输出 $3.00 / 百万 Token */
    private static final Price DEFAULT_PRICE = new Price(1.00, 0.10, 3.00);

    private static final Map<String, Price> PRICES = Map.ofEntries(
            // OpenAI GPT-4 / GPT-4.1 / GPT-5 / o 系列
            Map.entry("gpt-4o", new Price(2.50, 0.25, 10.00)),
            Map.entry("gpt-4o-mini", new Price(0.15, 0.015, 0.60)),
            Map.entry("gpt-4.1", new Price(2.00, 0.50, 8.00)),
            Map.entry("gpt-4.1-mini", new Price(0.40, 0.10, 1.60)),
            Map.entry("gpt-4.1-nano", new Price(0.10, 0.025, 0.40)),
            Map.entry("gpt-5", new Price(1.25, 0.125, 10.00)),
            Map.entry("gpt-5-mini", new Price(0.25, 0.025, 2.00)),
            Map.entry("gpt-5-nano", new Price(0.05, 0.005, 0.40)),
            Map.entry("gpt-3.5-turbo", new Price(0.50, 0.05, 1.50)),
            Map.entry("gpt-4-turbo", new Price(10.00, 1.00, 30.00)),
            Map.entry("o1-mini", new Price(3.00, 0.30, 12.00)),
            Map.entry("o3", new Price(2.00, 0.50, 8.00)),
            Map.entry("o3-mini", new Price(1.10, 0.275, 4.40)),
            Map.entry("o4-mini", new Price(1.10, 0.275, 4.40)),
            // Anthropic Claude 3.7 / 4 / 4.5 / 4.6
            Map.entry("claude-sonnet-4-6", new Price(3.00, 0.30, 15.00)),
            Map.entry("claude-opus-4-6", new Price(5.00, 0.50, 25.00)),
            Map.entry("claude-sonnet-4-5", new Price(3.00, 0.30, 15.00)),
            Map.entry("claude-haiku-4-5", new Price(1.00, 0.10, 5.00)),
            Map.entry("claude-opus-4-5", new Price(5.00, 0.50, 25.00)),
            Map.entry("claude-sonnet-4-20250514", new Price(3.00, 0.30, 15.00)),
            Map.entry("claude-haiku-4-20250506", new Price(0.80, 0.08, 4.00)),
            Map.entry("claude-opus-4-20250514", new Price(15.00, 1.50, 75.00)),
            Map.entry("claude-3-7-sonnet", new Price(3.00, 0.30, 15.00)),
            Map.entry("claude-3-5-sonnet", new Price(3.00, 0.30, 15.00)),
            Map.entry("claude-3-5-haiku", new Price(0.80, 0.08, 4.00)),
            // DeepSeek
            Map.entry("deepseek-chat", new Price(0.14, 0.014, 0.28)),
            Map.entry("deepseek-reasoner", new Price(0.55, 0.14, 2.19)),
            Map.entry("deepseek-r1", new Price(0.55, 0.14, 2.19)),
            // Google Gemini 2.0 / 2.5 / 3.0
            Map.entry("gemini-2.0-flash", new Price(0.10, 0.01, 0.40)),
            Map.entry("gemini-2.5-flash", new Price(0.30, 0.03, 2.50)),
            Map.entry("gemini-2.5-pro", new Price(1.25, 0.125, 10.00)),
            Map.entry("gemini-3-flash", new Price(0.50, 0.05, 3.00)),
            Map.entry("gemini-3-pro", new Price(2.00, 0.20, 12.00))
    );

    /** 前缀匹配表：按前缀长度降序插入，避免短前缀（如 gpt-4o / gpt-5）抢先命中更长前缀（如 gpt-4o-mini / gpt-5-mini） */
    private static final Map<String, Price> PRICE_PREFIXES = buildPrefixMap();

    private static Map<String, Price> buildPrefixMap() {
        Map<String, Price> raw = new LinkedHashMap<>();
        raw.put("gpt-4.1-mini", PRICES.get("gpt-4.1-mini"));
        raw.put("gpt-4.1-nano", PRICES.get("gpt-4.1-nano"));
        raw.put("gpt-4.1", PRICES.get("gpt-4.1"));
        raw.put("gpt-5-mini", PRICES.get("gpt-5-mini"));
        raw.put("gpt-5-nano", PRICES.get("gpt-5-nano"));
        raw.put("gpt-5", PRICES.get("gpt-5"));
        raw.put("gpt-4o-mini", PRICES.get("gpt-4o-mini"));
        raw.put("gpt-4o", PRICES.get("gpt-4o"));
        raw.put("gpt-3.5-turbo", PRICES.get("gpt-3.5-turbo"));
        raw.put("gpt-4-turbo", PRICES.get("gpt-4-turbo"));
        raw.put("o1-mini", PRICES.get("o1-mini"));
        raw.put("o3-mini", PRICES.get("o3-mini"));
        raw.put("o4-mini", PRICES.get("o4-mini"));
        raw.put("o3", PRICES.get("o3"));
        raw.put("claude-sonnet-4-6", PRICES.get("claude-sonnet-4-6"));
        raw.put("claude-opus-4-6", PRICES.get("claude-opus-4-6"));
        raw.put("claude-sonnet-4-5", PRICES.get("claude-sonnet-4-5"));
        raw.put("claude-haiku-4-5", PRICES.get("claude-haiku-4-5"));
        raw.put("claude-opus-4-5", PRICES.get("claude-opus-4-5"));
        raw.put("claude-sonnet-4", PRICES.get("claude-sonnet-4-20250514"));
        raw.put("claude-haiku-4", PRICES.get("claude-haiku-4-20250506"));
        raw.put("claude-opus-4", PRICES.get("claude-opus-4-20250514"));
        raw.put("claude-3-7-sonnet", PRICES.get("claude-3-7-sonnet"));
        raw.put("claude-3-5-sonnet", PRICES.get("claude-3-5-sonnet"));
        raw.put("claude-3-5-haiku", PRICES.get("claude-3-5-haiku"));
        raw.put("deepseek-reasoner", PRICES.get("deepseek-reasoner"));
        raw.put("deepseek-r1", PRICES.get("deepseek-r1"));
        raw.put("deepseek-chat", PRICES.get("deepseek-chat"));
        raw.put("gemini-2.0-flash", PRICES.get("gemini-2.0-flash"));
        raw.put("gemini-2.5-flash", PRICES.get("gemini-2.5-flash"));
        raw.put("gemini-2.5-pro", PRICES.get("gemini-2.5-pro"));
        raw.put("gemini-3-flash", PRICES.get("gemini-3-flash"));
        raw.put("gemini-3-pro", PRICES.get("gemini-3-pro"));
        return Map.copyOf(raw);
    }

    private ModelPriceTable() {
    }

    public static double estimateCost(String targetModel, int promptTokens, int completionTokens) {
        return estimateCost(targetModel, promptTokens, 0, completionTokens);
    }

    public static double estimateCost(String targetModel, int inputTokens, int cachedInputTokens, int completionTokens) {
        return estimateCost(targetModel, inputTokens, cachedInputTokens, 0, 0, completionTokens);
    }

    /**
     * 精确成本估算，支持区分缓存读取（0.1x）、5m 缓存写入（1.25x）、1h 缓存写入（2.0x）。
     *
     * @param targetModel         目标模型名称
     * @param inputTokens         总输入 Token 数（已包含缓存读+缓存写）
     * @param cachedInputTokens   缓存读取命中 Token 数
     * @param cacheCreation5m     5 分钟缓存写入 Token 数（未知分层时传总 cacheCreationInputTokens）
     * @param cacheCreation1h     1 小时缓存写入 Token 数
     * @param completionTokens    输出 Token 数
     */
    public static double estimateCost(String targetModel, int inputTokens, int cachedInputTokens,
                                      int cacheCreation5m, int cacheCreation1h, int completionTokens) {
        Price price = resolvePrice(targetModel);
        int safeInput = Math.max(inputTokens, 0);
        int billableCachedRead = Math.min(Math.max(cachedInputTokens, 0), safeInput);
        int remaining = safeInput - billableCachedRead;
        int billableWrite5m = Math.min(Math.max(cacheCreation5m, 0), remaining);
        remaining -= billableWrite5m;
        int billableWrite1h = Math.min(Math.max(cacheCreation1h, 0), remaining);
        int regularInput = remaining - billableWrite1h;
        int safeCompletion = Math.max(completionTokens, 0);

        return (regularInput * price.inputPrice()
                + billableCachedRead * price.cachedInputPrice()
                + billableWrite5m * (price.inputPrice() * 1.25)
                + billableWrite1h * (price.inputPrice() * 2.0)
                + safeCompletion * price.outputPrice()) / 1_000_000.0;
    }

    public static double cacheSavedCost(String targetModel, int cachedInputTokens) {
        Price price = resolvePrice(targetModel);
        int safeCachedTokens = Math.max(cachedInputTokens, 0);
        double savedPerMillion = price.inputPrice() - price.cachedInputPrice();
        return (safeCachedTokens * savedPerMillion) / 1_000_000.0;
    }

    private static Price resolvePrice(String targetModel) {
        if (targetModel == null || targetModel.isBlank()) {
            return DEFAULT_PRICE;
        }
        String normalizedModel = targetModel.trim().toLowerCase(Locale.ROOT);
        Price exactPrice = PRICES.get(normalizedModel);
        if (exactPrice != null) {
            return exactPrice;
        }
        // 按最长匹配前缀挑选，防止短前缀抢先匹配
        Price best = null;
        int bestLen = -1;
        for (Map.Entry<String, Price> entry : PRICE_PREFIXES.entrySet()) {
            if (normalizedModel.startsWith(entry.getKey()) && entry.getKey().length() > bestLen) {
                best = entry.getValue();
                bestLen = entry.getKey().length();
            }
        }
        return best != null ? best : DEFAULT_PRICE;
    }

    private record Price(double inputPrice, double cachedInputPrice, double outputPrice) {
    }
}
