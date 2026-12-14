# AGENTS.md

## Architecture & Engineering Principles

### Language-Agnostic Design (App-Wide)

- **Default to language-agnostic implementations across the entire app** (voice recognition, app matching, screen agent, accessibility actions, safety guards, and UI). Do not introduce core logic that only works for Japanese and/or English.
- **Avoid hardcoded per-language keyword/substring lists** for semantic decisions (e.g., destructive-action safety guards, search vs. message-input detection, IME submit-button matching, phrase splitting). Hardcoded JP/EN dictionaries silently fail on other locales and cause context-blind false positives.
- **Prefer universal, structural, or model-native mechanisms**:
  - **Android UI / Accessibility**: Prefer platform/structural signals (`AccessibilityNodeInfo` properties, action IDs, `inputType`, `imeOptions`, view/window geometry, package/component semantics) over matching localized text or `contentDescription`.
  - **Screen Agent / LLM logic**: Leverage the VLM/LLM's native multilingual and visual-context understanding (e.g., semantic safety rules and user confirmation flows via `ask_user`, and prompting the model to respond in the user's language rather than hardcoding a single output language).
  - **ASR / App Matching**: Keep the core pipeline universal (multilingual ASR, Unicode normalization, eSpeak-NG IPA / ICU phonetic matching). Any strictly necessary, optional per-language enhancement must be isolated behind `LanguageProfile` (`dev.voicelauncher.lang`) with a fully functional language-agnostic fallback (`UniversalLanguageProfile`), never hardcoded into shared core logic.
  - **User-facing text**: Avoid hardcoding single-language strings in core logic where localization applies; follow Android resource conventions (`strings.xml`) or match the user's/system language.

### Borderless UI & Visual Hierarchy (App-Wide)

- **Never enclose components with lines or borders** (`GradientDrawable.setStroke`, XML `<stroke>`, Compose `border`/`BorderStroke`/`Outlined*`, custom canvas outlines, hairline divider lines, text-field underlines, or bracket framing) to emphasize a component, distinguish states, or separate screen regions.
- **Express emphasis, state, and screen regions through margins (spacing differences) and shadows (elevation)**:
  - **Margins & spacing hierarchy**: Separate logical sections, headers, inputs, and secondary actions with clear spacing contrast (tighter gaps between sibling items in the same group, noticeably wider margins between distinct regions) instead of divider lines or enclosing boxes.
  - **Shadows & elevation**: Lift cards, popups, dropdowns, floating overlays, and interactive controls with real drop shadows (`elevation` + `ViewOutlineProvider.BACKGROUND` and tuned shadow alphas). Ensure shadows are never clipped: attach non-transparent rounded background drawables directly to `PopupWindow` when using `PopupWindow.elevation`, and wrap `WindowManager` overlays (and elevated child containers) in transparent containers with shadow padding and `clipChildren = false` / `clipToPadding = false`.
  - **Tonal surface separation**: Combine margins and shadows with subtle neutral surface-color contrast (e.g., lifted dark surfaces over OLED black, borderless filled inputs instead of underlined/stroked `EditText`s, and neutral elevation/dot/typography changes instead of colored border strokes for focus or attention states).

### No Same-Hue Tinted Backgrounds Behind Colored Text (App-Wide)

- **Never pair colored semantic text (warning, danger, error, status, accent) with a translucent or tinted background of the same hue** (e.g., red text on a translucent red pill/background, yellow/amber text or status on a translucent yellow/amber background, or same-hue translucent tint ripples).
- **Let the text color and typography carry the emphasis on a clean neutral surface**: Omit the colored background fill altogether (keep the background transparent or use the standard neutral surface) and emphasize important warning/destructive actions with **bold weight** and clear **margins** instead of same-color background washes.

### Minimal, Essential UI Copy (App-Wide)

- **Avoid parenthetical annotations unless strictly necessary**: Do not add explanatory parentheticals (`(...)` / `（...）`) to titles, field labels, options, status lines, or toasts (e.g., avoid `（任意）`, `(optional)`, `（指定なし）`, `（OpenAI互換）`, `（推論の深さ・任意）`, or raw coordinates in parentheses). Only use parentheses when the parenthetical itself is indispensable to avoid real ambiguity or loss of meaning.
- **Display only truly essential information**: Omit redundant dialog subtitle paragraphs, boilerplate explanations, verbose placeholder prefixes (`例: ... / ...`), internal model/implementation details, and debug coordinates from user-facing UI. Keep every label, hint, status indicator, and toast crisp and self-explanatory.

## Build & Deploy Workflow

- This repository uses a Nix flake (`flake.nix`) for Android SDK, NDK, JDK 17, Gradle, and `adb`. Run `gradle` and `adb` through `nix develop --command ...`.
- **Always deploy after building**: Whenever you make changes and build the Android app, do not stop at building—deploy (install) the APK onto the connected Android device via `adb` before finishing.

### Standard Commands

1. Build debug APK:
   ```bash
   nix develop --command gradle :app:assembleDebug
   ```
2. Verify device connection:
   ```bash
   nix develop --command adb devices -l
   ```
3. Deploy (install replacing existing app while preserving data/permissions):
   ```bash
   nix develop --command adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

If no ADB device is attached or installation fails, report the status clearly to the user.

## E2E Testing

- Debug E2E screen-agent runs can be triggered with `scripts/e2e_agent_test.sh '<prompt>' [model_id] [timeout_sec] [screenshot_out]`.
- After reinstalling, allow a couple of seconds for `ScreenAgentAccessibilityService` (`dev.voicelauncher/.agent.ScreenAgentAccessibilityService`) to rebind before running UI automation tests.
