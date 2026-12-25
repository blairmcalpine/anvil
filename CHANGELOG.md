# Changelog

## [0.7.0](https://github.com/blairmcalpine/anvil/compare/v0.6.0...v0.7.0) (2026-12-24)


### Features

* bring agent recovery, undo, sessions, and UI up to par with other harnesses ([#45](https://github.com/blairmcalpine/anvil/issues/45)) ([d4bd63f](https://github.com/blairmcalpine/anvil/commit/d4bd63f2cf44a3a8f70d902fd65a9bc0fdd9560e))


### Bug Fixes

* add en_us translation for key.anvil.open_ui keybind ([#43](https://github.com/blairmcalpine/anvil/issues/43)) ([eb2d836](https://github.com/blairmcalpine/anvil/commit/eb2d83636d6ea83dbd4ef12d6f0fb4ed69c00806))

## [0.6.0](https://github.com/blairmcalpine/anvil/compare/v0.5.2...v0.6.0) (2026-12-23)


### Features

* add built-in model and provider presets ([#41](https://github.com/blairmcalpine/anvil/issues/41)) ([69d1766](https://github.com/blairmcalpine/anvil/commit/69d17661d9a992b0f5f0df8a8bed1e4c8052331a))
* add chat bubble layout in AnvilScreen ([#38](https://github.com/blairmcalpine/anvil/issues/38)) ([325e8c8](https://github.com/blairmcalpine/anvil/commit/325e8c837736d1308abd4747a56325865b217e6b))
* add collapsible tool call dropdowns in AnvilScreen ([#36](https://github.com/blairmcalpine/anvil/issues/36)) ([3b41da9](https://github.com/blairmcalpine/anvil/commit/3b41da9ff758535152ba6f9b12f4c0d07fa45d68))
* add multi-session tabs in AnvilScreen ([#39](https://github.com/blairmcalpine/anvil/issues/39)) ([4bd1dc5](https://github.com/blairmcalpine/anvil/commit/4bd1dc58ed3c3f3d3f94719eef7fb1353009aff6))
* add optional LLM-backed context compaction ([#40](https://github.com/blairmcalpine/anvil/issues/40)) ([14f558b](https://github.com/blairmcalpine/anvil/commit/14f558bb2165544616a4a7497202ceb4dabfad1a))

## [0.5.2](https://github.com/blairmcalpine/anvil/compare/v0.5.1...v0.5.2) (2026-12-23)


### Bug Fixes

* use AtlasIds.BLOCKS in RenderPearl renderer and remove software fallback ([#33](https://github.com/blairmcalpine/anvil/issues/33)) ([15f1530](https://github.com/blairmcalpine/anvil/commit/15f1530bc74132557b43d3dfb439f51278950afc))

## [0.5.1](https://github.com/blairmcalpine/anvil/compare/v0.5.0...v0.5.1) (2026-12-23)


### Bug Fixes

* surface empty model responses, raise output budget, and preserve config defaults ([#31](https://github.com/blairmcalpine/anvil/issues/31)) ([82f465a](https://github.com/blairmcalpine/anvil/commit/82f465ae5de236b52b250fd3cfbb723a2ebae53d))

## [0.5.0](https://github.com/blairmcalpine/anvil/compare/v0.4.0...v0.5.0) (2026-12-23)


### Features

* add check_build structural QA and visual grounding overlays ([#23](https://github.com/blairmcalpine/anvil/issues/23)) ([ddbba6d](https://github.com/blairmcalpine/anvil/commit/ddbba6d6cfc3967f3efddabbac1c3ba6208d69e3))
* add find_ground, render_camera, and terrain skirt grounding ([#25](https://github.com/blairmcalpine/anvil/issues/25)) ([b99741f](https://github.com/blairmcalpine/anvil/commit/b99741fce1a1c50cabb70583f05535d4c4e08933))
* add live-asset RenderPearl offscreen region renderer ([#27](https://github.com/blairmcalpine/anvil/issues/27)) ([5d02fd0](https://github.com/blairmcalpine/anvil/commit/5d02fd0f300f80a39e0abfd3ed3d31c777ab494e))
* add SSRF-safe web_fetch tool and update V2 docs ([#26](https://github.com/blairmcalpine/anvil/issues/26)) ([e9586ac](https://github.com/blairmcalpine/anvil/commit/e9586acb1e8ddbfc8fbe6430786f1d4fb24549bd))
* render inline tool result text and images in AnvilScreen ([#29](https://github.com/blairmcalpine/anvil/issues/29)) ([6f2197e](https://github.com/blairmcalpine/anvil/commit/6f2197e29fc17cae8ff884fd452644d9dda4a83a))


### Performance Improvements

* avoid double region capture and clip GPU highlight wireframes ([#28](https://github.com/blairmcalpine/anvil/issues/28)) ([128e8fb](https://github.com/blairmcalpine/anvil/commit/128e8fbdfe8997af91e90c24475c240aa10a89ea))

## [0.4.0](https://github.com/blairmcalpine/anvil/compare/v0.3.0...v0.4.0) (2026-12-22)


### Features

* add curated build palettes and persistent session snapshots ([#19](https://github.com/blairmcalpine/anvil/issues/19)) ([7bc1e10](https://github.com/blairmcalpine/anvil/commit/7bc1e10a33c8ce926090de075e563f01f5d54ddb))
* add immediate SSE read cancellation, tool duration badges, and V2 README ([#21](https://github.com/blairmcalpine/anvil/issues/21)) ([ef5283f](https://github.com/blairmcalpine/anvil/commit/ef5283f50eda867334b538918e65d2cea795ea51))
* add multi-view isometric render_region and UI-only entrypoint ([#16](https://github.com/blairmcalpine/anvil/issues/16)) ([7ac612b](https://github.com/blairmcalpine/anvil/commit/7ac612be6f3a1a01e02a9603d746f0256f676455))
* add SSE streaming responses across all providers ([#20](https://github.com/blairmcalpine/anvil/issues/20)) ([995adfb](https://github.com/blairmcalpine/anvil/commit/995adfbb4638a4c9bb60bac6c98b8152bb7c441a))
* render stair, slab, door, and fence silhouettes and quiet chat when UI is open ([#18](https://github.com/blairmcalpine/anvil/issues/18)) ([21b3bca](https://github.com/blairmcalpine/anvil/commit/21b3bcad997532fff8a1ef49200e58f181856fb8))

## [0.3.0](https://github.com/blairmcalpine/anvil/compare/v0.2.1...v0.3.0) (2026-12-22)


### Features

* add dedicated AnvilScreen chat UI and inline approvals ([#14](https://github.com/blairmcalpine/anvil/issues/14)) ([3ed62ac](https://github.com/blairmcalpine/anvil/commit/3ed62ac727648f0d35ca0ab8b3256538f5fa2f8f))
* add deterministic builder engine for rooms, gable roofs, and blueprints ([#13](https://github.com/blairmcalpine/anvil/issues/13)) ([0a26759](https://github.com/blairmcalpine/anvil/commit/0a26759ebd7644538252255fc9a9d243345e4c46))
* add in-game settings screen and Always Allow persistence ([#15](https://github.com/blairmcalpine/anvil/issues/15)) ([b6b92fc](https://github.com/blairmcalpine/anvil/commit/b6b92fc07f1dbf0953592659b5e62e41a1e81026))
* add resilient AgentSession with retries, pruning, and resume ([#10](https://github.com/blairmcalpine/anvil/issues/10)) ([1a24bed](https://github.com/blairmcalpine/anvil/commit/1a24bed7f5895bac63fa68bb86a46bae74385305))
* add tick-throttled CommandDispatcher and UndoHistory ([#12](https://github.com/blairmcalpine/anvil/issues/12)) ([edc4a32](https://github.com/blairmcalpine/anvil/commit/edc4a328049bc8e23eb3c4a50236c7a946563866))

## [0.2.1](https://github.com/blairmcalpine/anvil/compare/v0.2.0...v0.2.1) (2026-12-21)


### Bug Fixes

* harden Gemini, Anthropic, and OpenAI provider wire compliance ([#7](https://github.com/blairmcalpine/anvil/issues/7)) ([7731871](https://github.com/blairmcalpine/anvil/commit/77318714e4a59ba3fd6933fcc7a0e5a2ec2890cf))

## [0.2.0](https://github.com/blairmcalpine/anvil/compare/v0.1.0...v0.2.0) (2026-12-21)


### Features

* add non-intrusive world-edit and chat feedback tools ([#4](https://github.com/blairmcalpine/anvil/issues/4)) ([636463b](https://github.com/blairmcalpine/anvil/commit/636463bbd61c2e6f0c13ff689d482463c06ec652))
