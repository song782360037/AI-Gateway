import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import TraceDecisionFlow from '../../components/trace/TraceDecisionFlow.vue'
import TraceWaterfallPanel from '../../components/trace/TraceWaterfallPanel.vue'
import {
  failoverActionLabel,
  filterStageLabel,
  keySelectionStrategyLabel,
  normalizePreviewProtocol,
  routeBranchLabel,
} from '../../utils/request-log'
import type { TraceDetails } from '../../types/request-log'

function buildSampleTrace(): TraceDetails {
  return {
    finalProviderCode: 'claude-2',
    finalTargetModel: 'claude-sonnet-4',
    totalAttempts: 3,
    totalFailovers: 1,
    totalRetries: 1,
    circuitOpenSkippedCount: 1,
    keySelectionStrategy: 'FALLBACK',
    keySelectionReason: '降级策略按序命中（sortOrder=0）',
    admission: {
      authEnabled: true,
      authStatus: 'PASSED',
      apiKeyPrefix: 'ak-9f2a',
      apiKeyName: 'prod-app',
      quotaStatus: 'PASSED',
      rateLimitEnabled: true,
      rateLimitStatus: 'PASSED',
      rateLimitDetail: '通过（分钟剩余 58/60）',
    },
    routeDecision: {
      requestedModel: 'auto:coding',
      requestProtocol: 'anthropic',
      snapshotVersion: 12,
      branch: 'AUTO',
      matchedRule: 'auto:coding',
      selectionBasis: 'Auto 智能路由（策略 SMART_SCORE，意图 AGENT / 复杂度 COMPLEX）',
      totalRawCandidates: 4,
      autoProfile: {
        visionRequired: false,
        toolsRequired: true,
        toolChoiceRequired: true,
        reasoningRequired: true,
        jsonRequired: false,
        streamRequired: true,
        estimatedInputTokens: 4200,
        requestedOutputTokens: 2048,
        complexity: 'COMPLEX',
        intent: 'AGENT',
      },
      selectedCandidates: [
        {
          index: 0,
          providerCode: 'openai-a',
          providerType: 'OPENAI',
          targetModel: 'gpt-4.1',
          rank: 1,
          selectionReason: 'Auto 评分第 1 名',
          autoScore: {
            totalScore: 88.5,
            policyFitScore: 90,
            taskFitScore: 88,
            capabilityScore: 100,
            priorityScore: 80,
            reliabilityScore: 85,
          },
        },
        {
          index: 1,
          providerCode: 'claude-2',
          providerType: 'ANTHROPIC',
          targetModel: 'claude-sonnet-4',
          rank: 2,
          selectionReason: 'Auto 评分第 2 名',
        },
      ],
      filteredCandidates: [
        {
          providerCode: 'gemini-pro',
          providerType: 'GEMINI',
          targetModel: 'gemini-2.5',
          stage: 'AUTO_CAPABILITY',
          reason: '候选模型不支持强制工具调用',
        },
      ],
    },
    candidateAttempts: [
      {
        index: 0,
        providerCode: 'openai-a',
        providerType: 'OPENAI',
        targetModel: 'gpt-4.1',
        status: 'CIRCUIT_OPEN',
        errorMessage: '失败率 85.0% 超过阈值 80.0%',
        httpStatus: null,
        errorType: 'CIRCUIT_OPEN',
        retryCount: 0,
        attemptStartTime: 1000,
        durationMs: 0,
        circuitBreaker: {
          state: 'OPEN',
          failureRate: 85,
          failureRateThreshold: 80,
          bufferedCalls: 20,
          failedCalls: 17,
          remainingOpenMs: 34000,
          triggerReason: '失败率 85.0% 超过阈值 80.0%',
          lastErrorMessage: 'HTTP 503 upstream overloaded',
        },
        failoverDecision: {
          action: 'SWITCH_NEXT',
          reason: '当前候选熔断器处于 OPEN 状态，跳过调用并切换至下一候选',
          nextProviderCode: 'claude-2',
          nextTargetModel: 'claude-sonnet-4',
        },
      },
      {
        index: 1,
        providerCode: 'claude-2',
        providerType: 'ANTHROPIC',
        targetModel: 'claude-sonnet-4',
        status: 'SUCCESS',
        errorMessage: null,
        httpStatus: null,
        errorType: null,
        retryCount: 1,
        attemptStartTime: 1010,
        durationMs: 1420,
        selectedKeyMasked: 'sk-ant-1***1111',
        selectedKeyRemark: '主账号',
        keySelectionStrategy: 'FALLBACK',
        keySelectionReason: '降级策略按序命中（sortOrder=0）',
        keyDegradations: [
          {
            step: 1,
            fromKeyMasked: 'sk-ant-1***1111',
            fromKeyRemark: '主账号',
            toKeyMasked: 'sk-ant-2***2222',
            toKeyRemark: '备用1',
            httpStatus: 429,
            reason: '上游返回 HTTP 429 限流',
            durationMs: 320,
          },
        ],
        retryEvents: [
          {
            attempt: 1,
            maxRetries: 3,
            errorCode: 'PROVIDER_SERVER_ERROR',
            httpStatus: 502,
            reason: 'bad gateway',
            baseBackoffMs: 1000,
          },
        ],
        failoverDecision: {
          action: 'NONE',
          reason: 'Failover 降级至此候选后调用成功',
        },
      },
    ],
  }
}

describe('trace visualization utils & components', () => {
  it('maps labels and normalizes protocols correctly', () => {
    expect(routeBranchLabel('AUTO')).toContain('AUTO')
    expect(filterStageLabel('CAPABILITY_CHECK')).toBe('协议能力拦截')
    expect(failoverActionLabel('FAST_FAIL')).toContain('快速失败')
    expect(keySelectionStrategyLabel('FALLBACK')).toBe('降级排序')
    expect(normalizePreviewProtocol('ANTHROPIC', '/v1/messages')).toBe('anthropic')
    expect(normalizePreviewProtocol(null, '/v1beta/models/gemini:generateContent')).toBe('gemini')
  })

  it('renders 5-stage decision flow and emits section selection', async () => {
    const trace = buildSampleTrace()
    const wrapper = mount(TraceDecisionFlow, {
      props: {
        model: 'auto:coding',
        protocol: 'anthropic',
        isStream: true,
        thinkingEnabled: true,
        overallStatus: 'SUCCESS',
        durationMs: 1430,
        candidateCount: 2,
        retryCount: 1,
        failoverCount: 1,
        circuitOpenSkippedCount: 1,
        traceDetails: trace,
      },
    })

    expect(wrapper.text()).toContain('auto:coding')
    expect(wrapper.text()).toContain('智能路由 (AUTO)')
    expect(wrapper.text()).toContain('openai-a')
    expect(wrapper.text()).toContain('熔断跳过')
    expect(wrapper.text()).toContain('claude-2')

    const buttons = wrapper.findAll('.flow-node')
    await buttons[2].trigger('click')
    expect(wrapper.emitted('select-section')?.[0]).toEqual(['routing'])
  })

  it('renders routing rationale, filtered candidates, circuit diagnostics, key degradations, and quick fault trigger', async () => {
    const trace = buildSampleTrace()
    const wrapper = mount(TraceWaterfallPanel, {
      props: {
        traceDetails: trace,
        totalDurationMs: 1430,
        isPreview: true,
        allowQuickFault: true,
      },
    })

    const text = wrapper.text()
    expect(text).toContain('Auto 智能路由请求画像')
    expect(text).toContain('候选模型不支持强制工具调用')
    expect(text).toContain('失败率 85.0% 超过阈值 80.0%')
    expect(text).toContain('HTTP 503 upstream overloaded')
    expect(text).toContain('同通道 429 Key 降级轨迹')
    expect(text).toContain('指数退避重试明细')

    const faultButtons = wrapper.findAll('.qf-btn')
    expect(faultButtons.length).toBeGreaterThan(0)
    await faultButtons[0].trigger('click')
    expect(wrapper.emitted('inject-fault')?.[0]?.[0]).toMatchObject({
      providerCode: 'openai-a',
      faultType: 'CIRCUIT_OPEN',
    })
  })
})
