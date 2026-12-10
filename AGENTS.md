# AGENTS.md

## What this is
iLabs: small, reusable AI modules, each written twice (Kotlin Multiplatform and TypeScript), with web and Android demos and an optional Gemini gateway Worker. **Public repo, MIT.**

## Layout
- `modules/<name>/{kotlin,ts,README.md}`: providers, structured, context, evals, rag, guardrails, vision, npc
- `contracts/<name>/`: README (the rules) and JSON fixtures that both languages must pass
- `demos/web` (Vite + React), `demos/android` (Compose), `demos/gateway-worker` (Cloudflare Worker)
- `demos/vision-assets`, `demos/npc-scene`: data shared by the demos
- `scripts/`: Node tools and their tests; `docs/`: ADRs, specs, plans
- Gradle projects are `:modules:<name>-kotlin` and `:demos:android` (see `settings.gradle.kts`)

## Setup
- Node LTS with Corepack (pnpm pinned in `package.json`; Node 25+: `npm install -g corepack`)
- JDK 21 and the Android SDK (`ANDROID_HOME`, or `sdk.dir` in the git-ignored `local.properties`)
- `corepack pnpm install --frozen-lockfile`

## Build and test (from the repo root)
CI (`.github/workflows/ci.yml`, JDK 21) runs the following; it calls `pnpm` without `corepack`:
- `corepack pnpm -r typecheck`
- `corepack pnpm -r test`
- `corepack pnpm run test:scripts`
- `corepack pnpm --filter @ilabs/demo-web build`
- `./gradlew jvmContractTests :demos:android:testDebugUnitTest :demos:android:assembleDebug`

Narrower or extra:
- One module: `./gradlew :modules:<name>-kotlin:jvmTest`, or `corepack pnpm --filter @ilabs/<name> test`
- Web demo dev server (port 5173): `corepack pnpm --filter @ilabs/demo-web dev`
- Worker against a fake Gemini, no key: `corepack pnpm --filter @ilabs/gateway-worker smoke`
- Android demo on a device or emulator: `./gradlew :demos:android:installDebug`

There is **no lint or format step**: no linter script, config or CI job. Do not add one unasked.

## Conventions
- Contracts first (`docs/adr/0001-contracts-first.md`): a behavior change updates the contract README, the fixtures, Kotlin **and** TypeScript together.
- Contracts cover deterministic logic only. Tests need no network or API key; never assert real model output.
- `contracts/gateway` has three implementations: the Worker and the TypeScript and Kotlin `HttpProvider`.
- Some modules have source-rule tests (`hygiene.test.ts`, `SourceRulesTest.kt`) that ban regex, locale-aware helpers and other calls, and `WildcardImportsTest.kt` for name clashes. Fix the code; do not weaken the test.
- Everything in the repo is in English; demo UI text is Spanish and English.
- Kotlin packages are `es.sebas1705.ilabs.*`; versions live in `gradle/libs.versions.toml` (npm ones are pinned exactly).
- `contracts/**` and shared demo data use LF line endings (`.gitattributes`).
- Commits: conventional style (`feat:`, `fix:`, `docs:`...), short imperative subject, the configured git identity, no `Co-Authored-By` or other trailers.

## Do not
- Do not commit secrets, keys, tokens, `.env*`, `local.properties`, or personal data or local paths: everything is public.
- Do not commit downloaded models (`demos/vision-assets/models/`). `node scripts/vision-models.mjs` downloads them: ask first.
- Do not commit, push, open or merge PRs, tag or release unless the owner asks. Never force-push `main`, never use `--no-verify`.
- **Owner only:** deploying the Worker, `wrangler login`, Cloudflare setup, Doppler project and secrets (`GEMINI_API_KEY`), real Gemini calls. Steps are in `demos/gateway-worker/README.md`; do not run them.
- Do not publish packages or deploy the web demo; nothing here automates either.
- Do not put the key in `wrangler.jsonc` or any file, URL or log, and do not widen `ALLOWED_ORIGINS` to wildcards.
- Another session may share this working tree: do not switch branches, stash, reset or discard changes you did not make.
