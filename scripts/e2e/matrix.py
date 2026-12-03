#!/usr/bin/env python3
"""End-to-end protocol matrix tests against a running gateway.

Runs every inbound protocol (OpenAI Chat / Anthropic Messages / OpenAI Responses) against each
configured upstream alias, for non-stream, stream and tool-call round trips.

Usage (env):
  E2E_GATEWAY            gateway base url          (default http://127.0.0.1:18080)
  E2E_GATEWAY_KEY        gateway API key           (default x)
  E2E_UPSTREAM_CHAT      alias whose upstream is OpenAI Chat       (default ds-chat)
  E2E_UPSTREAM_ANTHROPIC alias whose upstream is Anthropic         (default ds-claude)
  E2E_UPSTREAM_RESPONSES alias whose upstream is OpenAI Responses  (default ds-resp)

The aliases must be model-redirect rules in the gateway pointing at providers of the matching protocol.
Exit code is non-zero when any check fails.
"""
import json, os, sys, time, urllib.request, urllib.error

GW = os.environ.get("E2E_GATEWAY", "http://127.0.0.1:18080").rstrip("/")
KEY = os.environ.get("E2E_GATEWAY_KEY", "x")
RESULTS = []

def http(method, path, body=None, headers=None, stream=False, timeout=180):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(GW + path, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", "replace")
            return resp.status, dict(resp.headers), raw
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode("utf-8", "replace")

def record(name, ok, detail=""):
    RESULTS.append((ok, name, detail))
    print(("PASS " if ok else "FAIL ") + name + ("  -- " + detail if detail else ""), flush=True)

# ---------- inbound protocol calls ----------
def chat(model, messages, **extra):
    body = {"model": model, "messages": messages, **extra}
    st, _, raw = http("POST", "/v1/chat/completions", body, {"Authorization": "Bearer " + KEY})
    return st, raw

def chat_stream(model, messages, **extra):
    body = {"model": model, "messages": messages, "stream": True, "stream_options": {"include_usage": True}, **extra}
    st, _, raw = http("POST", "/v1/chat/completions", body, {"Authorization": "Bearer " + KEY})
    return st, raw

def anthropic(model, messages, **extra):
    body = {"model": model, "max_tokens": 1024, "messages": messages, **extra}
    st, _, raw = http("POST", "/v1/messages", body, {"x-api-key": KEY, "anthropic-version": "2023-06-01"})
    return st, raw

def anthropic_stream(model, messages, **extra):
    body = {"model": model, "max_tokens": 1024, "messages": messages, "stream": True, **extra}
    st, _, raw = http("POST", "/v1/messages", body, {"x-api-key": KEY, "anthropic-version": "2023-06-01"})
    return st, raw

def responses(model, inp, **extra):
    body = {"model": model, "input": inp, **extra}
    st, _, raw = http("POST", "/v1/responses", body, {"Authorization": "Bearer " + KEY})
    return st, raw

def responses_stream(model, inp, **extra):
    body = {"model": model, "input": inp, "stream": True, **extra}
    st, _, raw = http("POST", "/v1/responses", body, {"Authorization": "Bearer " + KEY})
    return st, raw

# ---------- SSE parsing ----------
def sse_events(raw):
    evs, name, data = [], None, []
    for line in raw.splitlines():
        if line.startswith("event:"):
            name = line[6:].strip()
        elif line.startswith("data:"):
            data.append(line[5:].strip())
        elif line == "":
            if data:
                evs.append((name, "\n".join(data)))
            name, data = None, []
    if data:
        evs.append((name, "\n".join(data)))
    return evs

def parse_json(raw):
    try:
        return json.loads(raw)
    except Exception:
        return None

INBOUND = {
    "chat":      {"call": chat,      "stream": chat_stream},
    "anthropic": {"call": anthropic, "stream": anthropic_stream},
    "responses": {"call": responses, "stream": responses_stream},
}
UPSTREAM = {"chat": os.environ.get("E2E_UPSTREAM_CHAT", "ds-chat"),
           "anthropic": os.environ.get("E2E_UPSTREAM_ANTHROPIC", "ds-claude"),
           "responses": os.environ.get("E2E_UPSTREAM_RESPONSES", "ds-resp")}

# ---------- response assertions per inbound ----------
def text_of(proto, js):
    if js is None:
        return None
    if proto == "chat":
        return js.get("choices", [{}])[0].get("message", {}).get("content")
    if proto == "anthropic":
        return "".join(b.get("text", "") for b in js.get("content", []) if b.get("type") == "text")
    if proto == "responses":
        return "".join(c.get("text", "") for item in js.get("output", []) if item.get("type") == "message"
                       for c in item.get("content", []) if c.get("type") == "output_text")
    return None

def finish_of(proto, js):
    if proto == "chat":
        return js.get("choices", [{}])[0].get("finish_reason")
    if proto == "anthropic":
        return js.get("stop_reason")
    if proto == "responses":
        return js.get("status")
    return None

def tool_calls_of(proto, js):
    """Return list of (id, name, args_json_string)."""
    if js is None:
        return []
    if proto == "chat":
        return [(t.get("id"), t["function"]["name"], t["function"]["arguments"])
                for t in js.get("choices", [{}])[0].get("message", {}).get("tool_calls", [])]
    if proto == "anthropic":
        return [(b.get("id"), b.get("name"), json.dumps(b.get("input", {})))
                for b in js.get("content", []) if b.get("type") == "tool_use"]
    if proto == "responses":
        return [(i.get("call_id"), i.get("name"), i.get("arguments", "{}"))
                for i in js.get("output", []) if i.get("type") == "function_call"]
    return []

def stream_text(proto, raw):
    evs = sse_events(raw)
    text, done = "", False
    if proto == "chat":
        for _, d in evs:
            if d.strip() == "[DONE]":
                done = True
                continue
            js = parse_json(d)
            if js:
                for ch in js.get("choices", []):
                    text += ch.get("delta", {}).get("content") or ""
    elif proto == "anthropic":
        for n, d in evs:
            if n == "message_stop":
                done = True
            js = parse_json(d)
            if js and js.get("type") == "content_block_delta" and js["delta"].get("type") == "text_delta":
                text += js["delta"]["text"]
    elif proto == "responses":
        for n, d in evs:
            if n in ("response.completed", "response.incomplete"):
                done = True
            js = parse_json(d) if d else None
            if js and js.get("type") == "response.output_text.delta":
                text += js.get("delta", "")
    return text, done

# ---------- tool-call turn builders ----------
TOOLS = {
    "chat": [{"type": "function", "function": {"name": "get_weather", "description": "Get weather for a city",
              "parameters": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}}}],
    "anthropic": [{"name": "get_weather", "description": "Get weather for a city",
                   "input_schema": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}}],
    "responses": [{"type": "function", "name": "get_weather", "description": "Get weather for a city",
                   "parameters": {"type": "object", "properties": {"city": {"type": "string"}}, "required": ["city"]}}],
}

def tool_history(proto, tool_calls, results):
    """Build messages/input with assistant tool calls followed by tool results."""
    if proto == "chat":
        msgs = [{"role": "user", "content": "What's the weather in Shanghai? Use the tool."}]
        asst = {"role": "assistant", "content": None, "tool_calls": [
            {"id": i, "type": "function", "function": {"name": n, "arguments": a}} for i, n, a in tool_calls]}
        msgs.append(asst)
        for (i, n, a), r in zip(tool_calls, results):
            msgs.append({"role": "tool", "tool_call_id": i, "content": r})
        return msgs
    if proto == "anthropic":
        msgs = [{"role": "user", "content": "What's the weather in Shanghai? Use the tool."}]
        blocks = []
        for i, n, a in tool_calls:
            blocks.append({"type": "tool_use", "id": i, "name": n, "input": json.loads(a)})
        msgs.append({"role": "assistant", "content": blocks})
        msgs.append({"role": "user", "content": [
            {"type": "tool_result", "tool_use_id": i, "content": r} for (i, n, a), r in zip(tool_calls, results)]})
        return msgs
    if proto == "responses":
        inp = [{"role": "user", "content": "What's the weather in Shanghai? Use the tool."}]
        for i, n, a in tool_calls:
            inp.append({"type": "function_call", "call_id": i, "name": n, "arguments": a})
        for (i, n, a), r in zip(tool_calls, results):
            inp.append({"type": "function_call_output", "call_id": i, "output": r})
        return inp


def run_matrix():
    for inb, fns in INBOUND.items():
        for up in ("chat", "anthropic", "responses"):
            model = UPSTREAM[up]
            tag = f"[{inb} -> {up}]"

            # 1. non-stream
            st, raw = fns["call"](model, [{"role": "user", "content": "Reply with exactly: PONG"}] if inb != "responses" else "Reply with exactly: PONG")
            js = parse_json(raw)
            txt = text_of(inb, js)
            record(f"{tag} non-stream text", st == 200 and txt and "PONG" in txt, f"status={st} text={txt!r} finish={finish_of(inb, js)}" if js else f"status={st} raw={raw[:200]}")

            # 2. stream
            st, raw = fns["stream"](model, [{"role": "user", "content": "Reply with exactly: PONG"}] if inb != "responses" else "Reply with exactly: PONG")
            txt, done = stream_text(inb, raw)
            record(f"{tag} stream text + terminator", st == 200 and txt and "PONG" in txt and done, f"status={st} text={txt!r} terminated={done}")

            # 3. tool call round trip
            prompt = [{"role": "user", "content": "Call get_weather for Shanghai, then answer in one short sentence."}]
            extra = {"tools": TOOLS[inb], "tool_choice": {"chat": "auto", "anthropic": "auto", "responses": "auto"}[inb]}
            st, raw = fns["call"](model, prompt if inb != "responses" else "Call get_weather for Shanghai, then answer in one short sentence.", **extra)
            js = parse_json(raw)
            calls = tool_calls_of(inb, js)
            record(f"{tag} tool call emitted", st == 200 and len(calls) >= 1 and calls[0][1] == "get_weather",
                   f"status={st} calls={calls} finish={finish_of(inb, js)}" if js else f"status={st} raw={raw[:300]}")
            if calls:
                args_ok = all(isinstance(parse_json(a), dict) for _, _, a in calls)
                record(f"{tag} tool arguments are complete JSON objects", args_ok, str([a for _, _, a in calls]))
                history = tool_history(inb, calls, ["Sunny, 25C, humidity 60%"] * len(calls))
                if inb == "responses":
                    st, raw = fns["call"](model, history, tools=TOOLS[inb])
                else:
                    st, raw = fns["call"](model, history, tools=TOOLS[inb])
                js = parse_json(raw)
                txt = text_of(inb, js)
                record(f"{tag} multi-turn tool result -> final answer", st == 200 and txt and "25" in txt,
                       f"status={st} text={txt!r}" if js else f"status={st} raw={raw[:300]}")

            # 4. tool_choice = none
            extra = {"tools": TOOLS[inb], "tool_choice": "none"}
            st, raw = fns["call"](model, prompt if inb != "responses" else "Call get_weather for Shanghai, then answer in one short sentence.", **extra)
            js = parse_json(raw)
            record(f"{tag} tool_choice=none -> no tool call", st == 200 and not tool_calls_of(inb, js),
                   f"status={st} calls={tool_calls_of(inb, js)} text={text_of(inb, js)!r}" if js else f"status={st} raw={raw[:300]}")

            # 5. structured output (json_schema)
            schema = {"type": "object", "properties": {"city": {"type": "string"}, "temp": {"type": "integer"}}, "required": ["city", "temp"]}
            if inb == "chat":
                extra = {"response_format": {"type": "json_schema", "json_schema": {"name": "weather", "schema": schema}}}
            elif inb == "anthropic":
                extra = {"output_config": {"format": {"type": "json_schema", "name": "weather", "schema": schema}}}
            else:
                extra = {"text": {"format": {"type": "json_schema", "name": "weather", "schema": schema}}}
            st, raw = fns["call"](model, [{"role": "user", "content": "Return only a JSON object for the fictional city Atlantis with city and an integer temp of 21."}] if inb != "responses" else "Return only a JSON object for the fictional city Atlantis with city and an integer temp of 21.", **extra)
            js = parse_json(raw)
            txt = text_of(inb, js)
            parsed = parse_json(txt) if isinstance(txt, str) else None
            record(f"{tag} structured output json_schema", st == 200 and isinstance(parsed, dict) and "city" in parsed and "temp" in parsed,
                   f"status={st} text={txt!r}" if js else f"status={st} raw={raw[:300]}")

            # 6. max tokens param + sampling extras passthrough
            if inb == "chat":
                st, raw = fns["call"](model, [{"role": "user", "content": "Say hi"}], max_completion_tokens=400, seed=7, store=False, prompt_cache_key="e2e")
                js = parse_json(raw)
                record(f"{tag} max_completion_tokens/seed/store passthrough", st == 200, f"status={st} raw={raw[:200]}" if not js else "ok")
            if inb == "anthropic":
                st, raw = fns["call"](model, [{"role": "user", "content": "Say hi"}], metadata={"user_id": "e2e"})
                js = parse_json(raw)
                record(f"{tag} metadata passthrough", st == 200, f"status={st}" + ("" if js else raw[:200]))
            if inb == "responses":
                st, raw = fns["call"](model, "Say hi", store=False, include=["reasoning.encrypted_content"])
                js = parse_json(raw)
                record(f"{tag} store/include passthrough", st == 200, f"status={st}" + ("" if js else raw[:200]))

            # 7. orphan tool result dropped / unanswered call completed
            if inb == "chat":
                msgs = [{"role": "user", "content": "hi"},
                        {"role": "assistant", "content": None, "tool_calls": [{"id": "call_x", "type": "function", "function": {"name": "get_weather", "arguments": "{\"city\":\"Shanghai\"}"}}]},
                        {"role": "tool", "tool_call_id": "call_orphan", "content": "stale"}]
                st, raw = fns["call"](model, msgs, tools=TOOLS[inb])
            elif inb == "anthropic":
                msgs = [{"role": "user", "content": "hi"},
                        {"role": "assistant", "content": [{"type": "tool_use", "id": "call_x", "name": "get_weather", "input": {"city": "Shanghai"}}]},
                        {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "call_orphan", "content": "stale"}]}]
                st, raw = fns["call"](model, msgs, tools=TOOLS[inb])
            else:
                inp = [{"role": "user", "content": "hi"},
                       {"type": "function_call", "call_id": "call_x", "name": "get_weather", "arguments": "{\"city\":\"Shanghai\"}"},
                       {"type": "function_call_output", "call_id": "call_orphan", "output": "stale"}]
                st, raw = fns["call"](model, inp, tools=TOOLS[inb])
            js = parse_json(raw)
            record(f"{tag} orphan tool result dropped + unanswered call completed", st == 200,
                   f"status={st} text={text_of(inb, js)!r}" if js else f"status={st} raw={raw[:300]}")

            # 8. anthropic-specific: thinking effort in output_config
            if inb == "anthropic":
                st, raw = fns["call"](model, [{"role": "user", "content": "Reply with exactly: PONG"}], output_config={"effort": "low"})
                js = parse_json(raw)
                record(f"{tag} output_config.effort accepted", st == 200 and "PONG" in (text_of(inb, js) or ""), f"status={st} text={text_of(inb, js)!r}" if js else raw[:300])

if __name__ == "__main__":
    run_matrix()
    fails = [r for r in RESULTS if not r[0]]
    print(f"\n==== {len(RESULTS) - len(fails)} passed, {len(fails)} failed ====")
    for _, name, detail in fails:
        print("  FAILED:", name, "--", detail)
    sys.exit(1 if fails else 0)
