# Baritone 26.3 Speedrun Rules

- Read `baritone-speedrun/docs/MC26_3_API_CHEATSHEET.md` before touching Java code instead of running `javap` on jars.
- `baritone-speedrun/docs/STRATEGIES.md` is the canonical 26.3 strategy reference (movement tuning, radar, stage blueprints, exclusions): follow it for any gameplay change.

## Workflow Guardrails (strict)
- **You write code and build; the user runs Minecraft.** Do NOT launch PrismLauncher, run `tools/grind.sh` / `tools/kit-test.sh`, run `sleep` polling loops, or run `pkill` unless the user explicitly asks for a specific test. Stop after `JAVA_HOME=~/.local/share/PrismLauncher/java/java-runtime-epsilon ./gradlew jar --offline && tools/install.sh`, then tell the user the exact command to run and which log lines to paste back.
- **Use proper file-edit tools** (Edit/Write). No inline `sed` or ad-hoc `python3` string-replace one-liners.
- **2-strike rule:** If two consecutive attempts on the same bug fail, stop and ask the user with a short diagnosis instead of retrying blind.
- **Dragon-first freeze:** No new Overworld openings, portal variants, Desert Temples, or Overworld micro-optimizations until a full Ender Dragon kill is completed (even a 25–30 min run). Work only on Nether (C4) and Stronghold/End (C5) until then.
- **No curriculum/test branching:** Never alter gameplay targets, routes, or logic based on `AutoTest`, `stopAfter`, `curriculumStop`, or test seeds. Every optimization must apply identically to a full speedrun.

## Monitoring & Usage Limits (only when explicitly asked to run tests)
- Never attach a Monitor to `sample`, `split`, `note`, scout progress, or individual `run X ended` lines.
- Maximum one Monitor at a time. Always stop an existing Monitor before starting another.
- When monitoring `autotest.log`, filter ONLY for batch completion (`all [0-9]+ run\(s\) finished`) or a crash/exception.
- Never send status-only updates (like "Lava bucket at 0:16" or "Scanning continues").
- Let a full batch finish before rebuilding, unless the mod crashes on launch.

## Curriculum Workflow
- Work forward stage by stage (C1 to C5) as documented in `baritone-speedrun/docs/CURRICULUM.md`.
- When a curriculum step passes, update `docs/CURRICULUM.md` and `docs/DECISIONS.md`, then tell me to run `/clear` before starting the next step.

## Speedrun Tech & Progressive Movement
- **Movement (active from C1 onward):** Keep movement continuous—avoid unnecessary path cancellations, idle wait ticks between craft/mine transitions, and slow detours. Tune Baritone movement settings via `tools/autotune.py` alongside stage fixes.
- **On-demand reference (`baritone-speedrun/docs/NETHERITE_TECH.md`):**
  - During C1–C5 (Gold): read ONLY **Tier 1** if working on `Movement.java`, bastion routing, or pearl/eye logic. Ignore Tiers 2–3.
  - Once C1–C5 pass Gold: automatically read **Tier 1 & Tier 2** when advancing into Stronghold/End or Emerald/Diamond optimization.
  - Once Emerald/Diamond splits pass: read **Tier 3** (Zero-Cycle & micro compression).

## Auto-Invoke Skills
- **`diagnosing-bugs`**: Invoke automatically when a curriculum stage (C1–C5) fails repeatedly, regresses after a fix, or fails for an unclear reason—diagnose root cause from logs before editing Java.
- **`grill-me`**: Invoke automatically in interactive sessions before designing a major new system (C5 Bastion routing, Stronghold triangulation, Dragon One-Cycle/Zero-Cycle). Do NOT invoke during headless `claude -p` runs.
- **`handoff`**: Invoke automatically when wrapping up a curriculum stage or right before a `/clear` so the next session has a clean state summary. Do NOT invoke during headless `claude -p` runs.

## Gemini API CLI (`gemini-api`)
Google's `gemini-api` CLI is installed and authenticated via the OS keychain. Use it when a second opinion, screenshot/recording inspection (`gemini-api analyze -i <path> "<prompt>"`), or long-log triage helps without bloating Claude context.
- Check flags with `gemini-api --help` or `gemini-api <subcommand> --help` (do NOT dump `--usage` (~45–49 KB) or `--schema` (~92–102 KB) directly into context; redirect to a file or filter with `jq` if needed).
- `analyze` defaults to `gemini-4-hydrogen`; pass `-m gemini-4-hydrogen` on `generate` when using a Free Tier key (omit `-m` if billing is enabled).
- Prefer `--agent-mode` or `--no-interactive` in shell calls, pass `--stream=false -o json` when parsing JSON from `generate`, and preview unfamiliar requests with `--dry-run -o json`.

## State-Machine & Sandbox Rules
- **One subsystem per batch:** Never bundle Brute defense, gold mining, and bartering edits in the same test.
- **Sandbox first:** Verify new mechanics (boat/lava placement, pit aggro) in a 1-worker sandbox kit before running 4-seed Bastion batches.
- **Invariants:**
  1. Stage time budgets always run before combat, evasion, or pillaring returns.
  2. Every new flag/timer must be reset on both stage entry and abort/fallback.
  3. Never mark `lootDone` or `harvestDone` in the first 5 seconds of a stage before chunks load.
  4. Always log rejection reasons (like `logGoldRejects`) whenever a scan returns 0 candidates.
  5. Never melee-kill regular (non-Brute) Piglins while wearing gold armor.
- Bastion design lives in `baritone-speedrun/docs/BASTION_SPEC.md`.