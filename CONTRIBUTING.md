# 参与 AI Gateway 开发

欢迎用中文或英文提交 Issue 和 Pull Request。参与讨论前请阅读[社区行为准则](CODE_OF_CONDUCT.md)。

## 提交问题

先搜索已关闭和开放的 Issue。报告缺陷时，请给出网关版本或提交、部署方式、客户端与上游协议、模型别名、是否流式，并附最小复现步骤、预期行为和实际结果。请移除API Key、Cookie、上游地址中的凭据、请求正文和用户标识。涉及安全风险时，请勿公开敏感细节。

协议问题请附最小脱敏请求和关键响应事件。涉及工具调用时保留匿名化后的调用 ID 与返回结果的对应关系。涉及路由时说明期望和实际选中的通道。

## 验证变更

使用 JDK 21 和 Maven 3.9，在仓库根目录按改动范围运行检查。SDK 可单独测试，完整构建会包含管理后台。

```bash
mvn -pl ai-gateway-sdk test
mvn test
mvn package -DskipTests
```

修改管理后台时，按 [CI](.github/workflows/ci.yml) 使用 Node.js 22，在 `ai-gateway-app/frontend-vue` 下运行以下命令。Lint 会自动修复文件，提交前请核对差异。

```bash
npm ci
npm run lint
npm run type-check
npm test
npm run build
```

协议转换改动请覆盖普通响应与流式事件。影响多轮对话时，验证连续和并行工具调用。说明测试使用了模拟上游还是真实服务。请勿提交 `.env` 或 `application-local.yml`。

## Pull Request

1. Fork 仓库，从 `master` 创建分支。一次提交聚焦一个问题，遵循 Conventional Commits，例如 `fix(protocol): 保留流式工具调用标识`。
2. 在 PR 中关联 Issue，说明变更前后行为、影响范围、验证命令和未验证项。界面改动附脱敏截图。
3. 以 `master` 为目标提交 PR，并根据 CI 结果和审查意见更新。

## For English-speaking contributors

Issues and pull requests in English are welcome. Include a minimal reproduction, your environment and expected behavior. Remove credentials and private data. Branch from `master`, run the relevant checks above and include the results and any untested cases in your PR.
