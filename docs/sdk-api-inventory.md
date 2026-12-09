# sophi-sdk public surface inventory

Temporary (Task 6, decision gate D1; deleted in Task 7). Source: `-Xexplicit-api=warning` on sophi-sdk, top-level declarations with no visibility modifier (already `internal`/`private` ones are left out).

Totals: 99 declarations. Proposed: public 3, public+@ExperimentalSophiApi 20, internal 76.
36 of the internal proposals are used by sophi-cli (a separate module, so `internal` breaks it): Task 7 moves that code into the SDK or keeps the symbol public.

Rule: public if docs/sdk.md, docs/extending.md or sophi-companion (src/main) uses it; internal otherwise; experimental if public but added recently or likely to change. Types forced public because a public signature exposes them say so. "Used by" = an import or fully qualified reference to `dev.sophi.sdk...` in that tree.

## dev.sophi.sdk

| declaration | kind | sophi-cli | companion | docs | proposed | reason | where |
|---|---|---|---|---|---|---|---|
| `activateConfigVersion` | fun | yes |  |  | internal | CLI tournament; CLI uses it: move into SDK or keep public | Tournament.kt:165 |
| `AUTO_LEARNED_TAG` | const val |  | yes |  | public+@ExperimentalSophiApi | Companion reads the tag | AutoSkillStore.kt:21 |
| `autoSkillId` | fun |  |  |  | internal | Id normaliser, SDK-only | AutoSkillStore.kt:42 |
| `AutoSkillLearner` | class |  | yes |  | public+@ExperimentalSophiApi | Companion skill learning; added Oct 2026 | AutoSkillLearner.kt:24 |
| `AutoSkillStore` | class |  | yes |  | public+@ExperimentalSophiApi | Companion lists/removes learned skills | AutoSkillStore.kt:73 |
| `AutoSkillWrite` | sealed class |  | yes |  | public+@ExperimentalSophiApi | Companion matches on it | AutoSkillStore.kt:67 |
| `briefing` | suspend fun | yes |  |  | internal | CLI `sophi brief`; host-useful but undocumented; CLI uses it: move into SDK or keep public | Briefing.kt:146 |
| `briefingWindowStart` | fun | yes |  |  | internal | CLI `sophi brief` glue; CLI uses it: move into SDK or keep public | Briefing.kt:130 |
| `buildBuiltinTools` | fun | yes |  |  | internal | `RuntimeBuilder.builtinTools()` covers it; CLI use goes away in Task 1; CLI uses it: move into SDK or keep public | BuiltinTools.kt:44 |
| `builtinMcpServer` | fun | yes |  |  | internal | CLI `sophi mcp serve` glue; CLI uses it: move into SDK or keep public | BuiltinTools.kt:66 |
| `checkCommand` | fun | yes |  |  | internal | CLI `sophi doctor`; CLI uses it: move into SDK or keep public | Doctor.kt:91 |
| `checkInstalledSkillContent` | fun |  |  |  | internal | Skill-write validation | SkillContentChecks.kt:28 |
| `checkMcpServers` | suspend fun | yes |  |  | internal | CLI `sophi doctor`; CLI uses it: move into SDK or keep public | Doctor.kt:35 |
| `checkSiteSkillStructure` | fun |  |  |  | internal | Site-skill internals | SiteSkillStructure.kt:47 |
| `checkSkillContent` | fun |  |  |  | internal | Skill-write validation | SkillContentChecks.kt:18 |
| `checkSkillPins` | fun | yes |  |  | internal | CLI `sophi doctor`; CLI uses it: move into SDK or keep public | Doctor.kt:25 |
| `computeSkillAttribution` | fun | yes |  |  | internal | CLI skill stats; CLI uses it: move into SDK or keep public | SkillAttribution.kt:25 |
| `computeUnattributedInvocationCounts` | fun | yes |  |  | internal | CLI skill stats; CLI uses it: move into SDK or keep public | SkillAttribution.kt:55 |
| `CostMeter` | class | yes |  |  | public+@ExperimentalSophiApi | Exposed by `SophiRuntime.costMeter` | CostMeter.kt:28 |
| `DefaultPrompt` | object |  |  |  | internal | Only its String value leaks via `basePrompt` | DefaultPrompt.kt:3 |
| `defaultSessionHtmlPath` | fun |  |  |  | internal | Export internals | SessionHtml.kt:82 |
| `deriveSiteId` | fun |  |  |  | internal | Site-skill internals | SiteSkillMatching.kt:22 |
| `DoctorCheck` | data class | yes |  |  | internal | CLI `sophi doctor`; CLI uses it: move into SDK or keep public | Doctor.kt:22 |
| `evaluateAcceptance` | fun | yes |  |  | internal | CLI tournament; CLI uses it: move into SDK or keep public | Tournament.kt:58 |
| `exportSessionHtml` | fun | yes |  |  | internal | CLI `/export`; CLI uses it: move into SDK or keep public | SessionHtml.kt:85 |
| `FallbackModel` | data class | yes |  |  | public+@ExperimentalSophiApi | Exposed by `RuntimeBuilder.fallback()` | CostMeter.kt:73 |
| `FinishedTurn` | data class |  | yes |  | public+@ExperimentalSophiApi | Companion feeds AutoSkillLearner | WorkflowReflector.kt:16 |
| `format` | fun | yes |  |  | internal | CLI tournament; a top-level `format` should not be public API anyway; CLI uses it: move into SDK or keep public | Tournament.kt:94 |
| `FROM_WEB_TAG` | const val |  | yes |  | public+@ExperimentalSophiApi | Companion reads the tag | AutoSkillStore.kt:22 |
| `GoalResult` | data class | yes |  |  | internal | CLI `/goal`; see runGoal; CLI uses it: move into SDK or keep public | GoalRun.kt:24 |
| `GoalStatus` | enum class | yes |  |  | internal | CLI `/goal`; see runGoal; CLI uses it: move into SDK or keep public | GoalRun.kt:21 |
| `HarnessConfig` | data class | yes |  |  | internal | CLI tournament; not in any public signature; CLI uses it: move into SDK or keep public | HarnessConfig.kt:17 |
| `InstalledPlugins` | object | yes |  |  | internal | CLI `sophi install`; only DEFAULT_DIR value leaks; CLI uses it: move into SDK or keep public | InstalledPlugins.kt:29 |
| `InstallSkillTool` | class |  |  |  | internal | Registered by the builder | InstallSkillTool.kt:23 |
| `isAutoSkillId` | fun |  | yes |  | public+@ExperimentalSophiApi | Companion uses it | AutoSkillStore.kt:39 |
| `knownUnknownCount` | fun |  |  |  | internal | Site-skill internals | SiteSkillStructure.kt:87 |
| `LearnResult` | sealed class |  | yes |  | public+@ExperimentalSophiApi | Companion skill learning; added Oct 2026, still moving | AutoSkillLearner.kt:12 |
| `loadAndVersionAgentDefinitions` | fun |  |  |  | internal | SDK-only | AgentDefinitionVersioning.kt:40 |
| `loadPermissionRules` | fun | yes |  |  | internal | CLI glue; builder loads rules itself; CLI uses it: move into SDK or keep public | BuiltinTools.kt:76 |
| `markBriefed` | fun | yes |  |  | internal | CLI `sophi brief` glue; CLI uses it: move into SDK or keep public | Briefing.kt:136 |
| `matchSiteSkill` | fun |  |  |  | internal | Site-skill internals | SiteSkillMatching.kt:32 |
| `mcpToolCounter` | fun | yes |  |  | internal | CLI `sophi doctor`; CLI uses it: move into SDK or keep public | Doctor.kt:68 |
| `MeteredProvider` | class | yes |  |  | public+@ExperimentalSophiApi | Exposed by `RuntimeBuilder.metered` | CostMeter.kt:92 |
| `ModelCatalog` | class | yes | yes |  | public+@ExperimentalSophiApi | Companion (`bundled()`), `RuntimeBuilder.modelCatalog` | ModelCatalog.kt:46 |
| `ModelInfo` | data class | yes |  |  | public+@ExperimentalSophiApi | Exposed by ModelCatalog/CostMeter | ModelCatalog.kt:24 |
| `Outcome` | data class |  |  |  | internal | Briefing internals (companion hit is an unrelated name) | Briefing.kt:34 |
| `outcomes` | fun |  |  |  | internal | Briefing internals | Briefing.kt:43 |
| `OutcomeStatus` | enum class |  |  |  | internal | Briefing internals | Briefing.kt:27 |
| `PlanFirstSettings` | class |  |  |  | public+@ExperimentalSophiApi | Exposed by `SophiRuntime.planFirst` | PlanFirstSettings.kt:7 |
| `procedureNames` | fun |  |  |  | internal | Site-skill internals | SiteSkillStructure.kt:83 |
| `proposeMutation` | suspend fun |  |  |  | internal | Tournament internals | MutationProposer.kt:23 |
| `recommendFromScores` | fun |  |  |  | internal | Verification internals | SkillVerification.kt:29 |
| `Reflection` | data class |  |  |  | internal | Reflector internals | WorkflowReflector.kt:19 |
| `regressedCategories` | fun |  |  |  | internal | Tournament internals | Tournament.kt:44 |
| `RemovedSkill` | data class |  |  |  | public+@ExperimentalSophiApi | Exposed by `AutoSkillStore.removed()` | AutoSkillStore.kt:62 |
| `renderBriefing` | fun |  |  |  | internal | Briefing internals | Briefing.kt:73 |
| `renderSessionHtml` | fun |  |  |  | internal | Export internals | SessionHtml.kt:49 |
| `renderSitePointer` | fun |  |  |  | internal | Site-skill internals | SiteSkillMatching.kt:58 |
| `ReviewVerdict` | data class |  | yes |  | public+@ExperimentalSophiApi | Returned by SkillSecurityReview | SkillSecurityReview.kt:8 |
| `runGoal` | suspend fun | yes |  |  | internal | CLI + RPC `/goal`; no docs/companion use; CLI uses it: move into SDK or keep public | GoalRun.kt:32 |
| `runSuite` | suspend fun | yes |  |  | internal | CLI eval command; CLI uses it: move into SDK or keep public | EvalSuiteRunner.kt:40 |
| `RuntimeBuilder` | class |  |  | yes | public | The `Sophi.runtime {}` DSL receiver; docs | RuntimeBuilder.kt:64 |
| `SophiJava` | class |  |  | yes | public | Java callers' facade (Task 8, D2); docs "From Java" | SophiJava.kt:1 |
| `runTournament` | suspend fun | yes |  |  | internal | CLI tournament; CLI uses it: move into SDK or keep public | Tournament.kt:113 |
| `SiteSkillMode` | enum class |  |  |  | internal | Site-skill internals | SiteSkillStructure.kt:11 |
| `siteSkillModeOf` | fun |  |  |  | internal | Site-skill internals | SiteSkillStructure.kt:30 |
| `SiteSkillRecallPlugin` | class |  |  |  | internal | Registered by the builder | SiteSkillRecallPlugin.kt:18 |
| `SkillDraft` | data class |  | yes |  | public+@ExperimentalSophiApi | Companion builds drafts | AutoSkillStore.kt:51 |
| `SkillInvocationPlugin` | class |  |  |  | internal | Registered by the builder | SkillInvocationPlugin.kt:20 |
| `SkillParam` | data class |  |  |  | public+@ExperimentalSophiApi | Exposed by `SkillDraft.params` | AutoSkillStore.kt:49 |
| `SkillSecurityJudgment` | object | yes |  |  | internal | CLI judge; added 2026-12-09; CLI uses it: move into SDK or keep public | SkillSecurityJudgment.kt:71 |
| `SkillSecurityReview` | class |  | yes |  | public+@ExperimentalSophiApi | Companion reviews skills; added Oct 2026 | SkillSecurityReview.kt:27 |
| `SkillTool` | class |  |  |  | internal | Registered by the builder | SkillTool.kt:15 |
| `SkillVerificationOutcome` | data class |  |  |  | internal | Returned by verifySkill | SkillVerification.kt:48 |
| `SkillVerificationRecommendation` | enum class | yes |  |  | internal | CLI skill verify; CLI uses it: move into SDK or keep public | SkillVerification.kt:18 |
| `SkillVerificationResult` | data class |  |  |  | internal | Verification internals | SkillVerification.kt:20 |
| `SkillVersionAttribution` | data class |  |  |  | internal | Returned by computeSkillAttribution | SkillAttribution.kt:9 |
| `snapshotIfChanged` | fun |  |  |  | internal | SDK-only | AgentDefinitionVersioning.kt:22 |
| `Sophi` | object | yes | yes | yes | public | Entry point; docs/sdk.md, companion | Sophi.kt:3 |
| `SophiRuntime` | class | yes | yes | yes | public | The runtime every host holds; docs, companion | SophiRuntime.kt:66 |
| `ToolCallRecord` | data class |  | yes |  | public+@ExperimentalSophiApi | Companion builds FinishedTurn | WorkflowReflector.kt:13 |
| `TOURNAMENT_ENABLED_ENV` | const val |  |  |  | internal | Tournament internals | Tournament.kt:23 |
| `TournamentResult` | data class | yes |  |  | internal | CLI tournament; CLI uses it: move into SDK or keep public | Tournament.kt:29 |
| `TournamentRunResult` | data class |  |  |  | internal | Tournament internals | Tournament.kt:90 |
| `TournamentStatus` | data class |  |  |  | internal | Tournament internals | Tournament.kt:170 |
| `tournamentStatus` | fun | yes |  |  | internal | CLI tournament; CLI uses it: move into SDK or keep public | Tournament.kt:175 |
| `TournamentTool` | class | yes |  |  | internal | CLI registers it; CLI uses it: move into SDK or keep public | TournamentTool.kt:26 |
| `verifySkill` | suspend fun | yes |  |  | internal | CLI skill verify; CLI uses it: move into SDK or keep public | SkillVerification.kt:86 |
| `WorkflowReflector` | class |  |  |  | internal | Used only inside AutoSkillLearner | WorkflowReflector.kt:30 |
| `WriteSkillTool` | class |  |  |  | internal | Registered by the builder | WriteSkillTool.kt:48 |

## dev.sophi.sdk.rpc

| declaration | kind | sophi-cli | companion | docs | proposed | reason | where |
|---|---|---|---|---|---|---|---|
| `decodeRpcCommand` | fun |  |  |  | internal | RPC internals | rpc/RpcProtocol.kt:68 |
| `decodeRpcEvent` | fun |  |  |  | internal | RPC internals | rpc/RpcProtocol.kt:71 |
| `encodeRpcEvent` | fun | yes |  |  | internal | CLI `sophi rpc` glue; CLI uses it: move into SDK or keep public | rpc/RpcProtocol.kt:74 |
| `MemoryStatus` | data class | yes |  |  | internal | CLI `sophi rpc` glue; CLI uses it: move into SDK or keep public | rpc/RpcProtocol.kt:36 |
| `RpcCommand` | sealed class |  |  |  | internal | Wire protocol type; clients speak JSON | rpc/RpcProtocol.kt:11 |
| `RpcConfirmations` | class | yes |  |  | internal | CLI `sophi rpc` glue; CLI uses it: move into SDK or keep public | rpc/RpcServer.kt:38 |
| `RpcEvent` | sealed class | yes |  |  | internal | Wire protocol type; clients speak JSON; CLI uses it: move into SDK or keep public | rpc/RpcProtocol.kt:40 |
| `RpcServer` | class | yes |  |  | internal | CLI `sophi rpc` glue; CLI uses it: move into SDK or keep public | rpc/RpcServer.kt:75 |
| `toRpcEvent` | fun |  |  |  | internal | RPC internals | rpc/RpcProtocol.kt:80 |

## dev.sophi.sdk.acp

| declaration | kind | sophi-cli | companion | docs | proposed | reason | where |
|---|---|---|---|---|---|---|---|
| `AcpServer` | class | yes |  |  | internal | CLI `sophi acp`; protocol is JSON, documented in editors-and-rpc.md; CLI uses it: move into SDK or keep public | acp/AcpServer.kt:36 |
