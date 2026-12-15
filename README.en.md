# AI Gateway

[简体中文](README.md) · English

Run a single gateway for clients that speak OpenAI Chat, OpenAI Responses, Anthropic Messages or Gemini. Give a client a gateway key and a model alias, then change the upstream provider or failover order in the admin console without editing the client.

[Quick start](#quick-start) · [API routes](#api-routes) · [Java SDK](#java-sdk) · [Contributing](CONTRIBUTING.md)

![Request volume, token usage and provider activity in the dashboard](img/仪表盘.png)

## Quick start

Use Docker Engine 24+ and Compose 2.20+ on a trusted host. The local stack publishes ports 8080, 3306 and 6379. Restrict network access before starting, especially during administrator setup.

```bash
git clone https://github.com/song782360037/AI-Gateway.git
cd AI-Gateway
cp -n .env.example .env
openssl rand -hex 32
```

Edit `.env` before the first start. Set `GATEWAY_API_KEY_SECRET` to the generated value. Keep it private and stable so the gateway can decrypt stored provider credentials. Set a separate strong `DB_PASS` for MySQL and use `DB_USER=root`, `DB_HOST=mysql` and `REDIS_HOST=redis` for the bundled services.

```bash
docker compose -f docker-compose.yml -f docker-compose.infra.yml up -d --wait mysql redis
docker compose -f docker-compose.yml -f docker-compose.infra.yml up -d --build --wait app
curl -fsS http://localhost:8080/actuator/health/liveness
```

The liveness probe checks the process. To test routing, complete these steps first.

1. Open the [admin console](http://localhost:8080/admin-console) and create the first administrator. The root URL returns service status.
2. Add a provider with its upstream key, choose a supported protocol and map the alias `demo` to an available model.
3. Create a gateway API key and save it when shown. Read it into your shell and send a request. The upstream provider may charge for this call.

```bash
read -rs -p 'Gateway API key: ' GATEWAY_KEY
curl -sS http://localhost:8080/v1/chat/completions \
  -H "Authorization: Bearer $GATEWAY_KEY" \
  -H 'Content-Type: application/json' \
  -d '{"model":"demo","messages":[{"role":"user","content":"Say hello"}]}'
unset GATEWAY_KEY
```

Look for the reply in `choices[0].message.content` and check the request log for the selected provider and any retries. To stop the stack and keep its database volumes, run `docker compose -f docker-compose.yml -f docker-compose.infra.yml down`.

## API routes

| Client protocol | POST path | Response when streaming |
| --- | --- | --- |
| OpenAI Chat | `/v1/chat/completions` | SSE ending in `[DONE]` |
| OpenAI Responses | `/v1/responses` | Named SSE events |
| Anthropic Messages | `/v1/messages` | Named SSE events |
| Gemini | `/v1beta/models/{model}:generateContent` | JSON only |
| Gemini streaming | `/v1beta/models/{model}:streamGenerateContent` | NDJSON by default, SSE with `?alt=sse` |

Use `GET /v1/models` to list configured public models. Translation handles multi-turn histories and tool calls, including parallel calls. Provider-specific features and stored conversation references can depend on the upstream model and account. Test the combinations you use before switching providers.

## Routing and operations

- Match model aliases with exact, glob or regular expression rules. Score candidates and refresh routing snapshots at runtime.
- Configure retries and failover. Inspect the selected route, attempts and errors in the [request log](img/请求日志2.png).
- Set request and usage limits per gateway key. The admin console uses separate cookie sessions with CSRF protection.
- The Spring Boot WebFlux application serves the Vue console. It uses MySQL for persistent data and Redis for caching. See the [architecture diagram](img/img_2.png).

## Java SDK

For translation inside a Java 21 application, install the parent POM and Spring-free SDK into your local Maven repository from the repository root.

```bash
mvn -pl ai-gateway-sdk -am install
```

Add `com.code.aigateway:ai-gateway-sdk:1.0-SNAPSHOT` to your project. The [SDK guide](ai-gateway-sdk/README.md) covers request parsing, response encoding and stream events.

## License

[MIT](LICENSE)
