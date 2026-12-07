## D1: JQ sandbox approach

**Choice:** Allow-listed builtins + evaluation timeout + output bounds, applied to all 5 JQ evaluation sites
**Alternatives:**
- Blocklist only (remove `env`/`debug`) — fragile, new builtins could bypass
- Timeout-only — doesn't prevent env variable exfiltration
**Rationale:** Allow-list is the only robust approach — new builtins default to blocked, not allowed. Timeout and output bounds prevent resource exhaustion.
**Trade-offs:** May break expressions that use builtins we didn't allow-list; requires testing every existing JQ expression path
**Sources:** JQEvaluator.java:56-57, JqTransformer.java, JqCandidateSetStrategy.java, CorrelationObserver.java, YamlCaseDefinitionConverter.java
**Exploration:** quick
**Status:** captured

## D2: Actor-state auth approach

**Choice:** Replace @PermitAll with @Authenticated + explicit tenant scoping via SecurityIdentity
**Alternatives:**
- @RolesAllowed with specific role — over-constrains, any authenticated user should see their own actor state
- Leave @PermitAll, add tenant filter only — still allows unauthenticated access
**Rationale:** @Authenticated is the minimum bar; tenant scoping prevents cross-tenant data leakage
**Trade-offs:** Tests that call the endpoint will need an authenticated context
**Sources:** ActorStateResource.java:37, ActorStateAggregator.java
**Exploration:** quick
**Status:** captured

## D3: Spring YAML mapper approach

**Choice:** ConditionalOnBean guard + assertion test
**Alternatives:**
- Test-only — catches but doesn't prevent
- Guard-only — prevents but no regression net
**Rationale:** Both layers: guard prevents the bean from existing when JacksonAutoConfiguration is absent; test verifies the default ObjectMapper is JSON
**Trade-offs:** Slightly more defensive than necessary while JacksonAutoConfiguration is always present
**Sources:** RuntimeManualConfig.java:410-423, ExecutionStateSpringBroadcaster.java:56
**Exploration:** quick
**Status:** captured
