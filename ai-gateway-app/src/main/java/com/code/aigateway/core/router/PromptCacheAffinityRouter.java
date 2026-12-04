package com.code.aigateway.core.router;

import com.code.aigateway.core.GatewayMetadataKeys;
import com.code.aigateway.core.stats.RequestStatsContext;
import com.code.aigateway.sdk.model.UnifiedMessage;
import com.code.aigateway.sdk.model.UnifiedPart;
import com.code.aigateway.sdk.model.UnifiedRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prompt Cache 亲和性 / 会话粘性路由器（Provider + Key 细粒度）。
 * <p>
 * 借鉴 Bifrost / OpenRouter / LiteLLM 最佳实践：
 * 上游 Prompt Caching（Anthropic cache_control 5m/1h、OpenAI/DeepSeek/Gemini 隐式前缀缓存）
 * 严格绑定在特定的上游 Provider 与 API Key 上。若多轮对话被打散到不同通道或不同 Key，缓存命中率将归零。
 * </p>
 * <p>
 * 亲和键提取优先级：
 * <ol>
 *   <li>请求体 {@code prompt_cache_key}（OpenAI Chat / Responses）</li>
 *   <li>会话请求头 {@code X-Session-Id} / {@code X-Bf-Session-Id} / {@code Anthropic-Session-Id}（Agent Harness）</li>
 *   <li>前缀指纹：{@code SHA-256(apiKeyPrefix | model | systemPrompt | firstUserMessagePrefix)}</li>
 * </ol>
 * </p>
 */
@Slf4j
@Component
public class PromptCacheAffinityRouter {

    /** 默认粘性 TTL：5 分钟（对齐 Anthropic 5m 缓存周期，每次命中自动续期） */
    private static final long DEFAULT_TTL_MS = 5 * 60 * 1000L;
    private static final int MAX_ENTRIES = 10_000;
    private static final int PREFIX_SAMPLE_CHARS = 512;

    private static final List<String> SESSION_HEADERS = List.of(
            "x-session-id", "x-bf-session-id", "anthropic-session-id", "x-conversation-id");

    /** 粘性目标：绑定到具体的 (providerCode, providerKeyId) */
    public record AffinityTarget(String providerCode, Long providerKeyId, long expiresAtMs) {
        public boolean isExpired(long nowMs) {
            return nowMs >= expiresAtMs;
        }
    }

    private final ConcurrentHashMap<String, AffinityTarget> bindings = new ConcurrentHashMap<>();

    /**
     * 为当前请求计算亲和键（若信息不足以稳定归类则返回 null）。
     */
    public String resolveAffinityKey(UnifiedRequest request) {
        if (request == null || request.getModel() == null) {
            return null;
        }
        String model = request.getModel();

        // 1. 显式 prompt_cache_key（OpenAI Chat / Responses 原生字段）
        if (request.getNativeHistory() != null
                && request.getNativeHistory().get("prompt_cache_key") instanceof String cacheKey
                && !cacheKey.isBlank()) {
            return "pck:" + model + ":" + cacheKey.trim();
        }

        // 2. 会话请求头（兼容 Claude Code / Codex / OpenCode / 自定义 Agent）
        RequestStatsContext stats = extractStatsContext(request);
        if (stats != null) {
            for (String header : SESSION_HEADERS) {
                String sessionId = stats.getInboundHeader(header);
                if (sessionId != null && !sessionId.isBlank()) {
                    return "sess:" + model + ":" + sessionId.trim();
                }
            }
        }

        // 3. 系统提示词 + 首条用户消息前缀指纹（针对多轮对话隐式/显式前缀缓存）
        String prefixSeed = buildPrefixSeed(request, stats);
        if (prefixSeed != null) {
            return "pfx:" + sha256Short(prefixSeed);
        }
        return null;
    }

    /** 查询未过期的粘性目标 */
    public AffinityTarget lookup(String affinityKey) {
        if (affinityKey == null) {
            return null;
        }
        AffinityTarget target = bindings.get(affinityKey);
        if (target == null) {
            return null;
        }
        if (target.isExpired(System.currentTimeMillis())) {
            bindings.remove(affinityKey, target);
            return null;
        }
        return target;
    }

    /** 记录或续期亲和绑定到实际成功执行的 (providerCode, providerKeyId) */
    public void recordBinding(String affinityKey, String providerCode, Long providerKeyId) {
        if (affinityKey == null || providerCode == null || providerCode.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (bindings.size() >= MAX_ENTRIES) {
            evictExpired(now);
        }
        bindings.put(affinityKey, new AffinityTarget(providerCode, providerKeyId, now + DEFAULT_TTL_MS));
    }

    private void evictExpired(long now) {
        bindings.entrySet().removeIf(e -> e.getValue().isExpired(now));
        if (bindings.size() >= MAX_ENTRIES) {
            int toDrop = bindings.size() - (MAX_ENTRIES * 8 / 10);
            var it = bindings.keySet().iterator();
            while (toDrop-- > 0 && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private String buildPrefixSeed(UnifiedRequest request, RequestStatsContext stats) {
        StringBuilder sb = new StringBuilder();
        String apiKeyPrefix = stats != null && stats.getApiKeyPrefix() != null ? stats.getApiKeyPrefix() : "";
        sb.append(apiKeyPrefix).append('|').append(request.getModel()).append('|');

        boolean hasStableContent = false;
        if (request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()) {
            String sys = request.getSystemPrompt();
            sb.append(sys.length() > PREFIX_SAMPLE_CHARS ? sys.substring(0, PREFIX_SAMPLE_CHARS) : sys);
            hasStableContent = true;
        }
        sb.append('|');
        if (request.getMessages() != null) {
            for (UnifiedMessage msg : request.getMessages()) {
                if ("user".equals(msg.getRole()) && msg.getParts() != null) {
                    for (UnifiedPart p : msg.getParts()) {
                        if ("text".equals(p.getType()) && p.getText() != null && !p.getText().isBlank()) {
                            String txt = p.getText();
                            sb.append(txt.length() > PREFIX_SAMPLE_CHARS ? txt.substring(0, PREFIX_SAMPLE_CHARS) : txt);
                            hasStableContent = true;
                            break;
                        }
                    }
                    break;
                }
            }
        }
        // 只有存在稳定系统提示词或多轮历史（>=2条消息）时才启用前缀粘性，避免单轮短提问过度粘性化
        boolean multiTurn = request.getMessages() != null && request.getMessages().size() >= 2;
        return (hasStableContent && (multiTurn || (request.getSystemPrompt() != null && request.getSystemPrompt().length() >= 128)))
                ? sb.toString() : null;
    }

    private static RequestStatsContext extractStatsContext(UnifiedRequest request) {
        Map<String, Object> ctxMap = request.getInternalContext();
        if (ctxMap == null) {
            return null;
        }
        Object obj = ctxMap.get(GatewayMetadataKeys.STATS_CONTEXT);
        return obj instanceof RequestStatsContext stats ? stats : null;
    }

    private static String sha256Short(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
