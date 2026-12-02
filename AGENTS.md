# Parasol Test repository instructions

- Follow the domain names in README and docs/api.md. An endpoint is not a test node; a test case is a chain; a test instance is a runnable configuration; a run is an execution record.
- Keep project validation, run orchestration, bounded HTTP execution, JDBC and Vue separate. Prefer straightforward control flow, named intermediate values, explicit Java types and one business concern per method. Validate each contract condition at its actual boundary.
- New handwritten Java methods use multi-line Chinese Javadoc and explain each parameter and non-void return. Separate meaningful steps and unusual branches with short Chinese comments, without unrelated comment churn. Use field injection for Spring-managed service dependencies, with type-based field names. Vue follows the local formatting.
- Prefer declarative hook operations. Do not add arbitrary code execution, project secrets, automatic retries of remote requests, or public services as test fixtures. Use synthetic loopback services in tests.
- When changing a contract, update docs/api.md and exercise the entry point. Run npm ci and npm run build in frontend, then mvn -f backend/pom.xml verify. Commit no actual database settings, targets, node_modules, or built assets.
