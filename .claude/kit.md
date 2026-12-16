# Build kit

Items added by the build setup for briefs H-012, H-016, H-017, H-031, H-033, H-035, H-036, H-037, H-038, H-039, H-040, H-041 and H-042. A later setup overwrites an item only if it has the same source.

| Name | Type | Source | Ref | Brief |
|---|---|---|---|---|
| backend-developer | agent | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| build-endpoint | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| harden-service | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| test-automator | agent | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| documentation-engineer | agent | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| coverage-gaps | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| fix-flaky-tests | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| write-tests | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| sync-docs | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| write-docs | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-012 |
| code-reviewer | agent | anthropics/claude-plugins-official | fa4eb54 | H-012 |
| code-simplifier | agent | anthropics/claude-plugins-official | fa4eb54 | H-012 |
| comment-analyzer | agent | anthropics/claude-plugins-official | fa4eb54 | H-012 |
| pr-test-analyzer | agent | anthropics/claude-plugins-official | fa4eb54 | H-012 |
| silent-failure-hunter | agent | anthropics/claude-plugins-official | fa4eb54 | H-012 |
| type-design-analyzer | agent | anthropics/claude-plugins-official | fa4eb54 | H-012 |
| webapp-testing | skill | anthropics/skills | ca45fc4 | H-012 |
| mcp-builder | skill | anthropics/skills | ca45fc4 | H-012 |
| frontend-design | skill | anthropics/skills | ca45fc4 | H-012 |
| router-tiers | skill | written for H-012 | - | H-012 |
| search-corpus | skill | written for H-012 | - | H-012 |
| chat-clients | skill | written for H-016 | - | H-016 |
| discord-bridge | skill | written for H-016 | - | H-016 |
| job-delivery | skill | written for H-017 | - | H-017 |
| research-reports | skill | written for H-017 | - | H-017 |
| home-actions | skill | written for H-019 | - | H-019 |
| home-chat-intent | skill | written for H-019 | - | H-019 |
| frontend-developer | agent | written for the inbox split | - | task 167 |
| architect | agent | written for the inbox split | - | task 167 |
| api-database-engineer | agent | written for the inbox split | - | task 167 |
| live-updates | skill | written for H-031 | - | H-031 |
| frontend-tester | agent | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| setup | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| write-test | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| run-tests | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| debug-test | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| devops-engineer | agent | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| ci-pipeline | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| containerize | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-033 |
| voice-intents | skill | written for H-033 | - | H-033 |
| voice-audio | skill | written for H-033 | - | H-033 |
| kitt-persona | skill | written for H-035 | - | H-035 |
| proactive-speech | skill | written for H-035 | - | H-035 |
| standing-permissions | skill | written for H-036 | - | H-036 |
| habit-patterns | skill | written for H-036 | - | H-036 |
| standing-orders | skill | written for H-036 | - | H-036 |
| conversation-sessions | skill | written for H-037 | - | H-037 |
| voice-latency | skill | written for H-037 | - | H-037 |
| idea-runs | skill | written for H-038 | - | H-038 |
| intent-routing | skill | written for H-038 | - | H-038 |
| api-designer | agent | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-039 |
| design-api | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-039 |
| review-api-change | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-039 |
| write-openapi | skill | chrisfaber95/claude-agent-skill-builder | 8c81dbe | H-039 |
| meal-plan-rules | skill | written for H-039 | - | H-039 |
| pantry-stock | skill | written for H-039 | - | H-039 |
| architect-reviewer | agent | chrisfaber95/claude-agent-skill-builder (plugin architecture) | 8c81dbe | H-040 |
| decision-record | skill | chrisfaber95/claude-agent-skill-builder (plugin architecture) | 8c81dbe | H-040 |
| review-design | skill | chrisfaber95/claude-agent-skill-builder (plugin architecture) | 8c81dbe | H-040 |
| session-control | skill | written for H-040 | - | H-040 |
| box-sessions | skill | written for H-040 | - | H-040 |
| working-session | skill | written for H-041 | - | H-041 |
| result-followups | skill | written for H-041 | - | H-041 |
| task-contracts | skill | written for H-042 | - | H-042 |

Not copied for H-033 (plugins playwright and devops): `.claude-plugin/plugin.json`, `params.md` and
`CLAUDE.snippet.md` (its text is in `CLAUDE.md`); from playwright also `.mcp.json`, which would start the Playwright MCP
server with an unpinned `npx -y @playwright/mcp@latest` and is not an allowed setup path. Without it, `frontend-tester`'s
`mcp__plugin_playwright_playwright__*` tools are absent and it falls back to reading the code.

Not copied for H-039 (plugin api): `.claude-plugin/plugin.json` and `params.md`; `CLAUDE.snippet.md`'s text is in `CLAUDE.md`.

Not copied for H-040 (plugin architecture): `.claude-plugin/plugin.json` and `params.md`; `CLAUDE.snippet.md`'s text is in `CLAUDE.md`.

Not copied for H-042 (plugin docs): `.claude-plugin/plugin.json` and `params.md`; `CLAUDE.snippet.md` is summarised in `CLAUDE.md`. In homelab the docs plugin items were already present from the same source and ref and are unchanged.
