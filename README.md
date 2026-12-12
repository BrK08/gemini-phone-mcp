# Gemini Phone MCP

An experimental **Model Context Protocol (MCP)** bridge that connects **Gemini** to an Android device using a **Cloudflare Workers** relay (OAuth 2.1 + Durable Objects WebSockets) and a native Android **AccessibilityService** with a custom animated cursor overlay.

## Highlights

- **Turn-Efficient Batching (`phone_batch` & `find_and_tap`):** Execute up to 120 sequential actions (app launch, wait, scroll-to-find, tap, character-by-character typing, volume adjustments, screen reads, and completion summary) in a single MCP tool call.
- **Custom Cursor & Non-Intrusive UX:** Minimal edge dock handle, animated sparkle cursor with scan/scroll/hold/typing states, completion checkmark morph, and an auto-hiding 2-line summary card.
- **Instant Kill Switch & Clean Abort:** Stopping or disconnecting immediately cancels in-flight Android coroutines, suppresses stale overlay re-attachments, and aborts pending batch loops on the relay so reconnecting always starts fresh.
- **On-Device Privacy Shield & Approvals:** Masks passwords, card numbers, IBANs, TCKN, and OTPs locally before leaving the device, with configurable permission modes (`Full Auto`, `Semi Auto`, `Restrictive`) and on-cursor approval cards for banking/finance apps and system settings.
- **Bilingual UI:** Built-in Turkish (`TR`) and English (`EN`) interface and cursor status labels.

## Architecture

1. **Android App (`app/`):** Kotlin `AccessibilityService` + `WindowManager` overlay + OkHttp WebSocket client.
2. **Cloudflare Worker Relay (`cloudflare-worker/`):** Stateless RAM-only relay using Durable Objects (`AuthStore` for OAuth 2.1 PKCE / device pairing, `PhoneRoom` for isolated per-device WebSocket routing).

## Building

### Android APK
```bash
./gradlew assembleDebug
```
Optional signing via environment variables (`SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`).

### Cloudflare Worker
```bash
cd cloudflare-worker
npx wrangler deploy
```

## Author

Built by **Hüseyin Berk Balcı** — [berk.contact](https://www.berk.contact)
