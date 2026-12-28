# Backlog

Legend: `[ ]` todo · `[~] (branch)` in progress · `[x]` done. Work top-down within your area. Acceptance criteria (AC) define "done".

## API (`services/api`) — owner: api agent
- [x] A-01 Core annotate pipeline: tokenize, pinyin, lexicon detection, LLM (fake/gemini/openai_compat), cache, `/v1/annotate`, `/v1/annotate/lines`, health, auth(dev), problem+json. AC: pytest green, contract conformance test.
- [x] A-02 `scripts/fetch_data.py`: download chinese-xinhua idioms → `data/generated/chengyu.json`. AC: ≥30k entries, loader test.
- [x] A-03 Dev playground `/playground` (dev only): textarea, langs, renders annotation. AC: manual check via screenshot.
- [x] A-04 Documents: upload (magic-byte validation), PDF (PyMuPDF blocks+bbox) / DOCX / TXT extraction, in-process job runner, pages endpoint. AC: tests with generated PDF incl. Chinese.
- [x] A-05 Postgres repo (SQLAlchemy async) + docker-compose `db` on 54329 + Alembic. AC: `-m db` tests pass against monet-db.
- [x] A-06 Postgres job queue (SKIP LOCKED, retries/backoff). AC: concurrency test.
- [x] A-07 Golden set (`tests/golden/*.yaml`) + live eval script with score report. AC: report in docs.
- [x] A-08 Supabase JWT auth + per-user rate limit. AC: tests with signed tokens.
- [x] A-09 Dockerfile + Cloud Run deploy notes. AC: image builds.

### API round 2 (after the Android Lens works end to end)
- [x] A-10 Supabase Storage `BlobStore` (blobs must survive Cloud Run restarts). AC: same interface as `LocalBlobStore`, contract test with a fake HTTP server.
- [ ] A-11 Scanned PDFs and images: server-side OCR (RapidOCR) feeding the same page/line model, with bboxes. AC: golden scanned fixture; clear error when OCR is unavailable.
- [~] (main) A-12 Lexicon growth: +300 memes/slang/idioms (zh priority: 2023-2026 slang, 谐音梗, 歇后语), each with origin and equivalents; a `scripts/lint_lexicon.py` that checks schema, duplicates and ambiguous-term flags. AC: lint in CI, golden cases added for new terms.
- [x] A-13 Feedback persistence (`feedback` table, migration 0003) + `scripts/feedback_report.py` listing the most reported terms. AC: tests on Postgres.
- [x] A-14 Redis-backed rate limit (the Redis cache tier already exists in `cache.py`). Spec: `docs/tasks/A-14.md`. AC: fake-client tests plus one real-container test (skipped when Redis is down).
- [ ] A-15 Semantic cache with pgvector for near-duplicate screen lines (OCR noise). AC: measurable hit-rate test on perturbed inputs.
- [x] A-16 Observability: structured JSON logs, request ids, per-endpoint latency and LLM-failure counters at `/v1/metrics` (dev) . AC: tests.
- [x] A-17 Fix `SupabaseBlobStore` missing-object handling (found against the real Supabase project, 2026-11-18): Storage answers a missing object with HTTP **400** and body `{"statusCode":"404","error":"not_found","code":"NoSuchKey"}`, not a real 404. `get` of a missing key raises `RuntimeError` instead of `FileNotFoundError`, and `delete` of an already-deleted key raises instead of being a no-op. Fix in `documents/store.py`: treat HTTP 404 OR body `statusCode == "404"` as not found. AC: the fake-server test returns Supabase's real 400+body for get and delete; `get` raises `FileNotFoundError`, `delete` is idempotent. Same 400 shape is returned for a missing bucket (`NoSuchBucket`); keep that as an error, not "not found".
- [ ] A-18 Move the Cloud Run deploy recipe from the inline Cloud Build trigger (console-only, not in git) to a versioned `cloudbuild.yaml` in the repo (touches the repo root, so needs its own branch and the user's OK). Steps: build with context `services/api` and `-f services/api/Dockerfile`, push to Artifact Registry, deploy to Cloud Run `monet` in `europe-west1`; env vars and Secret Manager refs (`MONET_LLM_API_KEY`, `MONET_SUPABASE_SERVICE_KEY`, `MONET_DATABASE_URL`) set explicitly so a recreated service is reproducible. Then switch the trigger to "Repository" location. AC: push to `main` builds and deploys; `/v1/health` returns 200 on the live URL; no secret values in the file.

## Android (`apps/android`) — owner: android agent
- [x] F-01 Project scaffold: Gradle KTS + version catalog, minSdk 26, target/compile 35, Compose, theme from DESIGN_SYSTEM (tokens, fonts via downloadable fonts), light/dark. AC: `assembleDebug` green, screenshot of theme preview on emulator.
- [x] F-02 Network layer: kotlinx.serialization DTOs mirroring `contracts/openapi.yaml`, Retrofit `MonetApi`, `FakeMonetApi` with realistic sample data (memes, 成语), `AppContainer` DI, settings (DataStore). AC: unit tests for DTO parsing of contract examples.
- [x] F-03 Detail sheet: Meaning / Breakdown (ruby pinyin, tone colors, IPA) / Why-it-says-that cards; TTS play + slow; save/copy. AC: works with FakeMonetApi; screenshots light+dark.
- [x] F-04 Home: paste/type text + receive `ACTION_SEND`/`PROCESS_TEXT` from other apps → Detail sheet. AC: `adb shell am start` share intent test.
- [x] F-05 Settings screen (target lang, pinyin style, lines per step, theme). AC: persisted, unit tests.
- [x] F-06 Lens permissions + bubble overlay (foreground service, SYSTEM_ALERT_WINDOW), mode pill. AC: bubble shows over launcher on emulator.
- [x] F-07 Screen capture (MediaProjection) + ML Kit OCR (zh+latin) + line grouping. AC: unit tests on grouping, OCR test on a fixture bitmap.
- [x] F-08 Select mode: freeze frame, drag selection, translate selection card. AC: works end-to-end against local API.
- [x] F-09 Auto mode + reading band (N lines per step, next/prev, dim read lines). AC: logic unit-tested; screenshot.
- [x] F-10 Library + Reader (PdfRenderer + overlay from pages endpoint, reflow reader for docx/txt).
- [x] F-11 Onboarding.


### Android round 2 (hardening, missing spec features, release)
- [x] F-12 (done in "lens round 2", e7738af; emulator pass for rotation and lock-screen stop still to do) Lens robustness: latest-frame cache (no "could not capture" on a static screen), stop cleanly when Android ends the projection (lock screen, system chip), rotation, pill kept on screen, no bubble flicker on capture. AC: unit tests for the pure parts; emulator check incl. rotation and projection stop.
- [x] F-13 (done in "lens round 2"; open: swipe handle on the band) Auto mode follows the screen: `FrameGate` (frame diff + ~300 ms settle) re-reads after a scroll and re-anchors on the first unread unit; chips are tappable (open the Detail sheet); a ⌄ handle advances the band. AC: `FrameGate` and re-anchor logic unit-tested; emulator scroll test.
- [x] F-14a Install the on-device annotation cache (`CachingMonetApi` around the real API only) + unit tests. Spec `docs/tasks/F-14a.md`.
- [x] F-14b Detail sheet actions: Save to Notebook (needs F-15a), Report a bad translation via `sendFeedback` (API exists, unused), tap a token to hear it alone, second tap on the play button plays slow. AC: unit tests for the view-model logic; emulator check.
- [x] F-15a Wire `NotebookRepository` (exists, never constructed) into `AppContainer`; unit tests for the SM-2 scheduler, `searchNotebook` and the persistence round trip.
- [x] F-15b Notebook screen (list, search, delete) and a Home entry. AC: emulator check.
- [x] F-15c Daily review (5-10 cards) over `dueEntries`/`review`. AC: emulator check.
- [x] F-16 Settings from PRODUCT §2.5: source language, lines per step 1/2/3/5/10/All, overlay opacity, chip text size, speech speed (Sonnet agent; unit-tested, not yet checked visually on the emulator).
- [x] F-17 Typography: downloadable fonts (IBM Plex Sans, Source Serif 4, Noto Serif SC) with system fallback. AC: screenshot showing the real faces.
- [x] F-18 Reader round 2 (Sonnet agent): reading position saved per document, long-press opens the Detail sheet, share-sheet upload of PDF/DOCX/TXT, Retry for FAILED documents (download + re-upload + delete, since the contract has no reprocess endpoint). Not exercised on a device yet.
- [x] F-19a APK versioning: `versionName` from the latest `v*` git tag (`git describe`), `versionCode` = commit count, both overridable with `-Pmonet.versionName/-Pmonet.versionCode`, `printVersion` task. AC: spec checks in `docs/tasks/F-19a.md`; debug build green.
- [x] F-19b Per-ABI release APKs named `monet-<versionName>-<abi>.apk` (plus universal) and Settings shows "Monet x (code)". AC: spec checks in `docs/tasks/F-19b.md`.
- [x] F-19d R8 + resource shrinking for release (keep rules for kotlinx.serialization, Retrofit, ML Kit). AC: release APK installs and runs the Lens on the emulator; size reported per ABI.
- [x] F-19c Release signing: signing config from a local keystore via `local.properties` (never committed), `scripts/release_android.ps1` (clean-tree guard, build, `apksigner verify`, `SHA256SUMS.txt`). Done; publishing is F-19e.
- [x] F-19e Publish: v0.1.0 and v0.2.0 are GitHub pre-releases with signed APKs and `SHA256SUMS.txt`. Still open: install on a real phone, sign in and translate once (R8 success path), then promote to a normal release (`gh release edit vX --prerelease=false`).
- [x] F-20 Accounts: Supabase Auth email+password sign-in with a persistent session (refresh token renewed in the background). Supabase project now exists. Sign-out is in Settings (ACCOUNT group, shown when signed in).

- [x] F-21 Fix the timing race in `SettingsRepositoryTest` (fails on a fresh checkout: two DataStores on one file). AC: green on 4 runs in a row. Spec: `docs/tasks/F-21.md`.

### Round 3: user feedback after v0.2.0
- [x] F-22 Home: the screen scrolls (Lens section was unreachable on a phone) and a "Last result" card keeps the latest explanation; tap reopens it without a new request. AC: ViewModel unit tests; emulator check.
- [x] F-23 Lens performance: the phone slows down a lot while the Lens runs. Audit first, then fix the hot spots (capture size, frame diff, OCR frequency, duplicate requests, overlay redraws). AC: measured before/after on the emulator (CPU %, frame time).
- [x] F-24 Lens overlay redesign: highlight the original text in place and show the translation/explanation in a short, semi-transparent, high-contrast card at the bottom of the screen (replaces the opaque white boxes over each line). AC: emulator screenshots light/dark; touches pass through except on the card.
- [ ] F-25 Explain latency (client + API): audit first, then fast-first-response, caching and request fixes. AC: measured latency before/after.
- [x] F-26 UX/UI polish pass over Home, Detail sheet, Notebook, Library, Settings against DESIGN_SYSTEM.
- [x] A-18 LLM routing latency: no backoff retries on overloaded (503) models, per-model cool-down, fast model first for `fast` depth, earlier hedging, per-call deadline, concurrent line chunks, output caps, per-attempt logs, `scripts/bench_annotate.py`. AC: routing tests; bench before/after.
- [x] F-27 i18n: move user-facing strings to `strings.xml` with zh/es/en (CodeRabbit flags every new literal). AC: lint check for hard-coded strings; app switches language.
- [x] F-28 Lens: ignore browser/system chrome (URL bar, toolbars) as reading units. AC: unit test on grouping with a toolbar line; emulator check in Chrome.
- [x] F-29 Degraded answers (blank translation when every LLM fails): "Translation unavailable right now" + Try again in Detail, Lens card and Select; never replaces the Home last result; server prewarm at app/Lens start.
- [x] A-20 Mixed-vendor LLM chain: `openai_compat:<model>` entries in the fallback lists, compat settings (https only), breaker per provider/model. Inactive until a second provider key is configured (docs/DEPLOY.md).
- [ ] A-19 Explain quality/speed: trim the `full` output (glosses only for non-trivial words), measured with the golden set; needs a `PROMPT_VERSION` bump.

### Round 4: speed (user feedback after v0.3.2)
- [x] F-30 Lens: translate the active lines first (PR #9).
- [x] F-31 Lens reading cost: after a scroll reuse the lines already read and run OCR only on the new strips; boxes stay on their text after quick scrolls. AC: real-frame fixtures; before/after on the emulator (card time, CPU per scroll, 28 quick swipes).
- [x] F-32 Lens starts on content, not on interface text.
- [x] F-34 Line index (memory LRU ~1 MB with pinned on-screen lines, SQLite in the cache folder, 20,000 rows / 10 MB, hashed keys, cleared on sign-out) and one streamed request per screen, with a fallback to `annotateLines` on 404/405.
- [x] F-35 Token errors inside the network layer surface as `IOException` instead of crashing.
- [x] A-22 Ask the model once per line: tolerant line keys, shared in-flight calls (PR #11, merged with #13).
- [x] A-23 `POST /v1/annotate/lines/stream`: whole screen in one request, NDJSON, contract 0.2.0 (PRs #12, #13).
- [~] (perf/a21-fast-hedge) A-21 Same-model hedge for `annotateLines` (PR #10, draft): two live tests disagreed, so it is not merged.
- [ ] F-36 Lens OCR: give ML Kit pictures of one constant size. Each strip size makes it rebuild its worker threads. AC: stable `Thread-N` names over 10 scrolls; CPU per scroll before/after.
- [ ] F-37 Lens: skip a first line that is half covered by a toolbar or popup; OCR reads nonsense there and it gets translated. AC: unit test; emulator check with Chrome's "Translate page?" popup.
- [ ] A-24 A cached translation is shared between users, so page text written to mislead the model could affect others. Decide: check the answer, or limit who shares it.
- [ ] A-25 Exception text can still reach the logs through uvicorn before the first stream event, and in `jobs.py`.

### Round 5: learning in the Lens (user feedback after v0.4.0)
- [x] A-26 Word meanings and expression explanations in the line stream (`glosses: true`, contract 0.3.0), in the target language, written after the translations and cached apart from them.
- [x] F-38 Lens card: optional details (pinyin, word meanings, expressions), preloaded with the translation; opening them asks for nothing.
- [x] F-39 The bubble follows the finger; Settings and the Lens pill redesigned with compact controls.
- [ ] F-40 Lens: the last word of a paragraph is sometimes left out of its box and its translation. AC: a real frame as fixture.
- [ ] F-41 Lens select mode still waits a fixed 250 ms after hiding the pill, so a slow phone could capture it (reading was fixed in F-38). AC: same wait as `awaitCleanFrame`.
- [ ] F-42 Lens details: long meanings break inside a word or are cut ("directament/e"). AC: previews with long Spanish meanings.
- [ ] F-43 Lens: ask once more by itself when the active lines come back empty after a model stall, instead of only showing Try again. AC: unit test; no loop.
- [x] F-44 Lens: every start read the page twice (the card blinked) and could keep only the lines above the open card. AC: one read per start on the emulator; no line lost.

## Later
- Notebook + spaced repetition, accounts sync, offline pinyin, EPUB/images, scanned-PDF OCR.
