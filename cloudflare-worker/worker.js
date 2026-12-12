import { DurableObject } from "cloudflare:workers";

const MCP_PROTOCOL_VERSIONS = ["2025-06-18", "2025-03-26", "2024-11-05"];
const SERVER_INFO = { name: "gemini-phone-mcp", version: "1.8.0" };

const TOOLS = [
  {
    name: "phone_batch",
    description: "MEGA-CHAIN RUNNER: Execute up to 120 phone actions, volume adjustments, screen reads, or find_and_tap loops in ONE single tool call so massive multi-app chains finish in a single turn without hitting per-turn quotas. Always include a show_summary step at the end.",
    inputSchema: {
      type: "object",
      properties: {
        steps: {
          type: "array",
          description: "Ordered list of steps to run sequentially on the phone (up to 120 steps per call).",
          items: {
            type: "object",
            properties: {
              action: {
                type: "string",
                enum: ["tap", "long_press", "swipe", "type_text", "press_system_key", "open_app", "set_volume", "find_and_tap", "wait", "read_screen", "read_status", "show_summary"],
                description: "Step operation."
              },
              x: { type: "number" },
              y: { type: "number" },
              x1: { type: "number" },
              y1: { type: "number" },
              x2: { type: "number" },
              y2: { type: "number" },
              duration_ms: { type: "number" },
              seconds: { type: "number" },
              text: { type: "string" },
              target_text: { type: "string", description: "Target text or content description to search for and tap (used with find_and_tap)." },
              max_swipes: { type: "number", description: "Max scroll attempts when searching for target_text (default 6)." },
              scroll_dir: { type: "string", enum: ["down", "up", "left", "right"], description: "Scroll direction if target_text is not immediately visible (default 'down')." },
              clear_first: { type: "boolean" },
              submit: { type: "boolean" },
              key: { type: "string", enum: ["back", "home", "recents", "notifications", "quick_settings"] },
              query: { type: "string" },
              visual_tap: { type: "boolean" },
              include_non_interactive: { type: "boolean" },
              volume_percent: { type: "number", description: "Target volume 0 to 100." },
              stream: { type: "string", enum: ["media", "ring", "notification", "alarm", "call"], description: "Audio stream. Default: media." },
              direction: { type: "string", enum: ["up", "down", "mute"], description: "Relative volume adjustment if volume_percent is omitted." },
              label: { type: "string" }
            },
            required: ["action"],
            additionalProperties: false
          }
        }
      },
      required: ["steps"],
      additionalProperties: false
    }
  },
  {
    name: "phone_read",
    description: "Read device status (including current media/ring volume levels), read visible UI elements on the screen (with passwords, IBAN, card numbers, TCKN, and OTP masked on-device), or wait briefly and read the updated screen.",
    inputSchema: {
      type: "object",
      properties: {
        mode: {
          type: "string",
          enum: ["status", "screen", "wait"],
          description: "status: device/foreground/volume info; screen: UI elements with coordinates; wait: pause then read screen. Default: screen."
        },
        include_non_interactive: {
          type: "boolean",
          description: "Include static readable text labels. Default true."
        },
        seconds: {
          type: "number",
          description: "Seconds to wait when mode is 'wait' (1 to 5, default 1.5)."
        }
      },
      additionalProperties: false
    }
  },
  {
    name: "phone_act",
    description: "Perform a single screen, volume, target-search tap, or device action with the Gemini cursor: tap, long_press, swipe, type_text (types character-by-character naturally), press_system_key, open_app, set_volume (0-100 or up/down/mute), find_and_tap, or show_summary.",
    inputSchema: {
      type: "object",
      properties: {
        action: {
          type: "string",
          enum: ["tap", "long_press", "swipe", "type_text", "press_system_key", "open_app", "set_volume", "find_and_tap", "show_summary"],
          description: "Action to execute."
        },
        x: { type: "number" },
        y: { type: "number" },
        x1: { type: "number" },
        y1: { type: "number" },
        x2: { type: "number" },
        y2: { type: "number" },
        duration_ms: { type: "number" },
        text: { type: "string", description: "Text to type character-by-character (for type_text) or concise max-2-line summary (for show_summary)." },
        target_text: { type: "string", description: "Target text or content description to find and tap (for find_and_tap)." },
        max_swipes: { type: "number", description: "Max scroll attempts when searching for target_text (default 6)." },
        scroll_dir: { type: "string", enum: ["down", "up", "left", "right"] },
        clear_first: { type: "boolean" },
        submit: { type: "boolean" },
        key: { type: "string", enum: ["back", "home", "recents", "notifications", "quick_settings"] },
        query: { type: "string" },
        visual_tap: { type: "boolean" },
        volume_percent: { type: "number", description: "Target volume 0 to 100." },
        stream: { type: "string", enum: ["media", "ring", "notification", "alarm", "call"] },
        direction: { type: "string", enum: ["up", "down", "mute"] },
        label: { type: "string" }
      },
      required: ["action"],
      additionalProperties: false
    }
  }
];

function corsHeaders(extra = {}) {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Authorization, Content-Type, Accept, Mcp-Session-Id, MCP-Protocol-Version",
    "Access-Control-Expose-Headers": "Mcp-Session-Id",
    ...extra
  };
}

function jsonResponse(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: corsHeaders({
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...extraHeaders
    })
  });
}

function base64UrlEncode(bytes) {
  let binary = "";
  for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function randomHex(byteLen = 32) {
  const buf = new Uint8Array(byteLen);
  crypto.getRandomValues(buf);
  return Array.from(buf, b => b.toString(16).padStart(2, "0")).join("");
}

function randomBase64Url(byteLen = 32) {
  const buf = new Uint8Array(byteLen);
  crypto.getRandomValues(buf);
  return base64UrlEncode(buf);
}

function generatePairingCode() {
  const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  const buf = new Uint8Array(8);
  crypto.getRandomValues(buf);
  let raw = "";
  for (let i = 0; i < 8; i++) raw += alphabet[buf[i] % alphabet.length];
  return raw.slice(0, 4) + "-" + raw.slice(4);
}

async function sha256Hex(input) {
  const data = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("");
}

async function sha256Base64Url(input) {
  const data = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", data);
  return base64UrlEncode(new Uint8Array(digest));
}

function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

function escapeHtml(str) {
  return String(str ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function isAllowedFallbackRedirect(uri) {
  try {
    const u = new URL(uri);
    if (u.protocol === "https:") {
      const h = u.hostname.toLowerCase();
      if (
        h === "gemini.google.com" ||
        h.endsWith(".google.com") ||
        h.endsWith(".googleusercontent.com") ||
        h === "claude.ai" ||
        h === "chatgpt.com"
      ) return true;
    }
    if (u.protocol === "http:" && (u.hostname === "localhost" || u.hostname === "127.0.0.1")) {
      return true;
    }
    return false;
  } catch {
    return false;
  }
}

function internalUrl(request, path) {
  const u = new URL(request.url);
  u.pathname = path;
  u.search = "";
  return u.toString();
}

function renderAuthorizeHtml({ clientName, params, errorMsg = "" }) {
  const hiddenInputs = Object.entries(params)
    .filter(([, v]) => v !== undefined && v !== null && v !== "")
    .map(([k, v]) => `<input type="hidden" name="${escapeHtml(k)}" value="${escapeHtml(v)}">`)
    .join("\n");

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>Gemini Phone MCP — Device Pairing</title>
  <style>
    :root { --bg:#0b0f17; --card:#121826; --border:#232d42; --text:#eef2ff; --muted:#94a3b8; --accent1:#4f8cff; --accent2:#a855f7; }
    * { box-sizing: border-box; }
    body { margin:0; min-height:100vh; display:grid; place-items:center; background:radial-gradient(circle at 20% 20%, rgba(79,140,255,0.14), transparent 45%), radial-gradient(circle at 80% 80%, rgba(168,85,247,0.14), transparent 45%), var(--bg); font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; color:var(--text); padding:20px; }
    .card { width:100%; max-width:420px; background:var(--card); border:1px solid var(--border); border-radius:20px; padding:28px; box-shadow:0 24px 64px rgba(0,0,0,0.45); }
    .brand { display:flex; align-items:center; gap:12px; margin-bottom:18px; }
    .brand-icon { width:44px; height:44px; border-radius:14px; background:linear-gradient(135deg, rgba(79,140,255,0.2), rgba(168,85,247,0.22)); border:1px solid rgba(139,92,246,0.35); display:grid; place-items:center; flex-shrink:0; }
    h1 { font-size:19px; margin:0 0 3px; font-weight:600; }
    .sub { font-size:13px; color:var(--muted); margin:0; }
    .client-pill { display:inline-flex; align-items:center; gap:8px; font-size:12px; color:#c7d2fe; background:rgba(79,140,255,0.12); border:1px solid rgba(79,140,255,0.25); padding:6px 12px; border-radius:999px; margin-bottom:18px; }
    label { display:block; font-size:13px; color:var(--muted); margin-bottom:8px; }
    input[type="text"] { width:100%; padding:14px 16px; border-radius:12px; border:1px solid var(--border); background:#0d121d; color:var(--text); font-size:20px; letter-spacing:3px; text-align:center; text-transform:uppercase; font-weight:600; outline:none; }
    input[type="text"]:focus { border-color:var(--accent1); }
    .error { margin-top:12px; padding:10px 12px; border-radius:10px; background:rgba(239,68,68,0.12); border:1px solid rgba(239,68,68,0.35); color:#fecaca; font-size:13px; display:flex; align-items:center; gap:8px; }
    button { width:100%; margin-top:18px; padding:14px; border:none; border-radius:12px; background:linear-gradient(135deg, var(--accent1), var(--accent2)); color:#fff; font-size:15px; font-weight:600; cursor:pointer; display:inline-flex; align-items:center; justify-content:center; gap:8px; }
    .perms { margin-top:20px; padding-top:16px; border-top:1px solid var(--border); display:grid; gap:10px; font-size:12.5px; color:var(--muted); }
    .perm-row { display:flex; align-items:flex-start; gap:10px; }
  </style>
</head>
<body>
  <div class="card">
    <div class="brand">
      <div class="brand-icon">
        <svg width="24" height="24" viewBox="0 0 24 24" fill="none">
          <defs><linearGradient id="g" x1="2" y1="2" x2="22" y2="22" gradientUnits="userSpaceOnUse"><stop stop-color="#60A5FA"/><stop offset="0.5" stop-color="#A78BFA"/><stop offset="1" stop-color="#38BDF8"/></linearGradient></defs>
          <path d="M12 2C12.8 7.4 16.6 11.2 22 12C16.6 12.8 12.8 16.6 12 22C11.2 16.6 7.4 12.8 2 12C7.4 11.2 11.2 7.4 12 2Z" fill="url(#g)"/>
        </svg>
      </div>
      <div>
        <h1>Gemini Phone MCP</h1>
        <p class="sub">Isolated Device Pairing (OAuth 2.1)</p>
      </div>
    </div>
    <div class="client-pill">
      <span>Client: ${escapeHtml(clientName || "Gemini MCP")}</span>
    </div>
    <form method="POST" action="/authorize">
      ${hiddenInputs}
      <label for="pairing_code">Enter the 8-character pairing code from the Android app</label>
      <input id="pairing_code" name="pairing_code" type="text" placeholder="XXXX-XXXX" maxlength="9" autocomplete="one-time-code" required autofocus>
      ${errorMsg ? `<div class="error"><span>${escapeHtml(errorMsg)}</span></div>` : ""}
      <button type="submit">Connect Device Securely</button>
    </form>
    <div class="perms">
      <div class="perm-row"><span>Session is strictly isolated to the single device that generated this code.</span></div>
      <div class="perm-row"><span>Passwords, cards, IBAN, TCKN, and banking approvals stay protected on-device; no screen data is stored on the relay.</span></div>
    </div>
  </div>
</body>
</html>`;
}

export class AuthStore extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.sql = ctx.storage.sql;
    this.initSchema();
  }

  initSchema() {
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS devices (
        device_id TEXT PRIMARY KEY,
        secret_hash TEXT NOT NULL,
        device_name TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS pairing_codes (
        code TEXT PRIMARY KEY,
        device_id TEXT NOT NULL,
        expires_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS oauth_clients (
        client_id TEXT PRIMARY KEY,
        client_secret_hash TEXT,
        client_name TEXT NOT NULL,
        redirect_uris TEXT NOT NULL,
        token_endpoint_auth_method TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS oauth_codes (
        code_hash TEXT PRIMARY KEY,
        client_id TEXT NOT NULL,
        device_id TEXT NOT NULL,
        redirect_uri TEXT NOT NULL,
        code_challenge TEXT,
        code_challenge_method TEXT,
        scope TEXT,
        expires_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS oauth_tokens (
        access_hash TEXT PRIMARY KEY,
        refresh_hash TEXT UNIQUE NOT NULL,
        client_id TEXT NOT NULL,
        device_id TEXT NOT NULL,
        scope TEXT,
        access_expires_at INTEGER NOT NULL,
        refresh_expires_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_tokens_device ON oauth_tokens(device_id);
    `);
  }

  cleanup() {
    const now = Date.now();
    this.sql.exec("DELETE FROM pairing_codes WHERE expires_at < ?", now);
    this.sql.exec("DELETE FROM oauth_codes WHERE expires_at < ?", now);
    this.sql.exec("DELETE FROM oauth_tokens WHERE refresh_expires_at < ?", now);
  }

  async fetch(request) {
    const url = new URL(request.url);
    const body = request.method === "POST" ? await request.json().catch(() => ({})) : {};

    if (url.pathname === "/device/pair") {
      this.cleanup();
      const { device_id, device_secret, device_name } = body;
      if (!device_id || !device_secret || device_secret.length < 32) {
        return jsonResponse({ error: "invalid_device_credentials" }, 400);
      }
      const secretHash = await sha256Hex(device_secret);
      const existing = this.sql.exec("SELECT secret_hash FROM devices WHERE device_id = ?", device_id).toArray();
      if (existing.length > 0) {
        if (!timingSafeEqual(existing[0].secret_hash, secretHash)) {
          return jsonResponse({ error: "device_secret_mismatch" }, 403);
        }
        this.sql.exec("UPDATE devices SET device_name = ? WHERE device_id = ?", String(device_name || "Android").slice(0, 64), device_id);
      } else {
        this.sql.exec(
          "INSERT INTO devices (device_id, secret_hash, device_name, created_at) VALUES (?, ?, ?, ?)",
          device_id, secretHash, String(device_name || "Android").slice(0, 64), Date.now()
        );
      }
      this.sql.exec("DELETE FROM pairing_codes WHERE device_id = ?", device_id);
      const code = generatePairingCode();
      const expiresAt = Date.now() + 10 * 60 * 1000;
      this.sql.exec("INSERT INTO pairing_codes (code, device_id, expires_at) VALUES (?, ?, ?)", code, device_id, expiresAt);
      return jsonResponse({ pairing_code: code, expires_at: expiresAt });
    }

    if (url.pathname === "/device/verify") {
      const { device_id, device_secret } = body;
      if (!device_id || !device_secret) return jsonResponse({ ok: false }, 401);
      const rows = this.sql.exec("SELECT secret_hash, device_name FROM devices WHERE device_id = ?", device_id).toArray();
      if (rows.length === 0) return jsonResponse({ ok: false }, 401);
      const secretHash = await sha256Hex(device_secret);
      if (!timingSafeEqual(rows[0].secret_hash, secretHash)) return jsonResponse({ ok: false }, 401);
      return jsonResponse({ ok: true, device_name: rows[0].device_name });
    }

    if (url.pathname === "/device/revoke") {
      const { device_id, device_secret } = body;
      const rows = this.sql.exec("SELECT secret_hash FROM devices WHERE device_id = ?", device_id).toArray();
      if (rows.length === 0) return jsonResponse({ error: "not_found" }, 404);
      const secretHash = await sha256Hex(device_secret || "");
      if (!timingSafeEqual(rows[0].secret_hash, secretHash)) return jsonResponse({ error: "forbidden" }, 403);
      this.sql.exec("DELETE FROM oauth_tokens WHERE device_id = ?", device_id);
      this.sql.exec("DELETE FROM oauth_codes WHERE device_id = ?", device_id);
      this.sql.exec("DELETE FROM pairing_codes WHERE device_id = ?", device_id);
      return jsonResponse({ ok: true });
    }

    if (url.pathname === "/oauth/register") {
      const redirectUris = Array.isArray(body.redirect_uris) ? body.redirect_uris.filter(u => typeof u === "string") : [];
      if (redirectUris.length === 0) {
        return jsonResponse({ error: "invalid_client_metadata", error_description: "redirect_uris required" }, 400);
      }
      const authMethod = body.token_endpoint_auth_method || "none";
      const clientId = "mcp_" + randomHex(16);
      const clientSecret = authMethod === "none" ? null : randomBase64Url(32);
      const clientSecretHash = clientSecret ? await sha256Hex(clientSecret) : null;
      const clientName = String(body.client_name || "Gemini MCP Client").slice(0, 80);
      const now = Math.floor(Date.now() / 1000);
      this.sql.exec(
        "INSERT INTO oauth_clients (client_id, client_secret_hash, client_name, redirect_uris, token_endpoint_auth_method, created_at) VALUES (?, ?, ?, ?, ?, ?)",
        clientId, clientSecretHash, clientName, JSON.stringify(redirectUris), authMethod, now
      );
      const resp = {
        client_id: clientId,
        client_id_issued_at: now,
        client_name: clientName,
        redirect_uris: redirectUris,
        grant_types: ["authorization_code", "refresh_token"],
        response_types: ["code"],
        token_endpoint_auth_method: authMethod
      };
      if (clientSecret) {
        resp.client_secret = clientSecret;
        resp.client_secret_expires_at = 0;
      }
      return jsonResponse(resp, 201);
    }

    if (url.pathname === "/oauth/client") {
      const { client_id } = body;
      const rows = this.sql.exec("SELECT client_id, client_name, redirect_uris, token_endpoint_auth_method FROM oauth_clients WHERE client_id = ?", client_id || "").toArray();
      if (rows.length === 0) return jsonResponse({ found: false });
      return jsonResponse({
        found: true,
        client_id: rows[0].client_id,
        client_name: rows[0].client_name,
        redirect_uris: JSON.parse(rows[0].redirect_uris),
        token_endpoint_auth_method: rows[0].token_endpoint_auth_method
      });
    }

    if (url.pathname === "/oauth/authorize_consume") {
      this.cleanup();
      const normalized = String(body.pairing_code || "").trim().toUpperCase().replace(/[^A-Z0-9]/g, "");
      const formatted = normalized.length === 8 ? normalized.slice(0, 4) + "-" + normalized.slice(4) : String(body.pairing_code || "").trim().toUpperCase();
      const rows = this.sql.exec("SELECT device_id, expires_at FROM pairing_codes WHERE code = ?", formatted).toArray();
      if (rows.length === 0 || rows[0].expires_at < Date.now()) {
        return jsonResponse({ ok: false, error: "Invalid or expired pairing code. Generate a new one in the app." }, 400);
      }
      const deviceId = rows[0].device_id;
      this.sql.exec("DELETE FROM pairing_codes WHERE code = ?", formatted);
      const authCode = randomBase64Url(32);
      const codeHash = await sha256Hex(authCode);
      this.sql.exec(
        "INSERT INTO oauth_codes (code_hash, client_id, device_id, redirect_uri, code_challenge, code_challenge_method, scope, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        codeHash,
        String(body.client_id || "gemini"),
        deviceId,
        String(body.redirect_uri || ""),
        body.code_challenge || null,
        body.code_challenge_method || null,
        body.scope || "phone:control",
        Date.now() + 5 * 60 * 1000
      );
      return jsonResponse({ ok: true, code: authCode });
    }

    if (url.pathname === "/oauth/token") {
      this.cleanup();
      const grantType = body.grant_type;
      if (grantType === "authorization_code") {
        const codeHash = await sha256Hex(String(body.code || ""));
        const rows = this.sql.exec("SELECT * FROM oauth_codes WHERE code_hash = ?", codeHash).toArray();
        if (rows.length === 0) return jsonResponse({ error: "invalid_grant", error_description: "Invalid or expired authorization code" }, 400);
        const rec = rows[0];
        this.sql.exec("DELETE FROM oauth_codes WHERE code_hash = ?", codeHash);
        if (rec.expires_at < Date.now()) return jsonResponse({ error: "invalid_grant", error_description: "Authorization code expired" }, 400);
        if (body.redirect_uri && rec.redirect_uri && body.redirect_uri !== rec.redirect_uri) {
          return jsonResponse({ error: "invalid_grant", error_description: "redirect_uri mismatch" }, 400);
        }
        if (rec.code_challenge) {
          const verifier = String(body.code_verifier || "");
          if (!verifier) return jsonResponse({ error: "invalid_grant", error_description: "code_verifier required" }, 400);
          const method = (rec.code_challenge_method || "S256").toUpperCase();
          const computed = method === "S256" ? await sha256Base64Url(verifier) : verifier;
          if (!timingSafeEqual(computed, rec.code_challenge)) {
            return jsonResponse({ error: "invalid_grant", error_description: "PKCE verification failed" }, 400);
          }
        }
        const clientRows = this.sql.exec("SELECT client_secret_hash, token_endpoint_auth_method FROM oauth_clients WHERE client_id = ?", rec.client_id).toArray();
        if (clientRows.length > 0 && clientRows[0].client_secret_hash) {
          const providedHash = await sha256Hex(String(body.client_secret || ""));
          if (!timingSafeEqual(providedHash, clientRows[0].client_secret_hash)) {
            return jsonResponse({ error: "invalid_client", error_description: "Invalid client_secret" }, 401);
          }
        }
        const accessToken = randomBase64Url(32);
        const refreshToken = randomBase64Url(32);
        const now = Date.now();
        const accessTtlSec = 86400;
        const refreshTtlSec = 30 * 86400;
        this.sql.exec(
          "INSERT INTO oauth_tokens (access_hash, refresh_hash, client_id, device_id, scope, access_expires_at, refresh_expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
          await sha256Hex(accessToken),
          await sha256Hex(refreshToken),
          rec.client_id,
          rec.device_id,
          rec.scope || "phone:control",
          now + accessTtlSec * 1000,
          now + refreshTtlSec * 1000
        );
        return jsonResponse({
          access_token: accessToken,
          token_type: "Bearer",
          expires_in: accessTtlSec,
          refresh_token: refreshToken,
          scope: rec.scope || "phone:control"
        });
      }

      if (grantType === "refresh_token") {
        const refreshHash = await sha256Hex(String(body.refresh_token || ""));
        const rows = this.sql.exec("SELECT * FROM oauth_tokens WHERE refresh_hash = ?", refreshHash).toArray();
        if (rows.length === 0 || rows[0].refresh_expires_at < Date.now()) {
          return jsonResponse({ error: "invalid_grant", error_description: "Invalid or expired refresh_token" }, 400);
        }
        const old = rows[0];
        this.sql.exec("DELETE FROM oauth_tokens WHERE refresh_hash = ?", refreshHash);
        const accessToken = randomBase64Url(32);
        const refreshToken = randomBase64Url(32);
        const now = Date.now();
        const accessTtlSec = 86400;
        const refreshTtlSec = 30 * 86400;
        this.sql.exec(
          "INSERT INTO oauth_tokens (access_hash, refresh_hash, client_id, device_id, scope, access_expires_at, refresh_expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
          await sha256Hex(accessToken),
          await sha256Hex(refreshToken),
          old.client_id,
          old.device_id,
          old.scope || "phone:control",
          now + accessTtlSec * 1000,
          now + refreshTtlSec * 1000
        );
        return jsonResponse({
          access_token: accessToken,
          token_type: "Bearer",
          expires_in: accessTtlSec,
          refresh_token: refreshToken,
          scope: old.scope || "phone:control"
        });
      }

      return jsonResponse({ error: "unsupported_grant_type" }, 400);
    }

    if (url.pathname === "/oauth/introspect") {
      const tokenHash = await sha256Hex(String(body.access_token || ""));
      const rows = this.sql.exec("SELECT device_id, scope, access_expires_at FROM oauth_tokens WHERE access_hash = ?", tokenHash).toArray();
      if (rows.length === 0 || rows[0].access_expires_at < Date.now()) {
        return jsonResponse({ active: false }, 401);
      }
      return jsonResponse({ active: true, device_id: rows[0].device_id, scope: rows[0].scope });
    }

    return jsonResponse({ error: "not_found" }, 404);
  }
}

export class PhoneRoom extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.pending = new Map();
    this.sessionGeneration = 0;
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  getActiveSocket(excludeWs = null) {
    const sockets = this.ctx.getWebSockets().filter(
      s => s !== excludeWs && (s.readyState === undefined || s.readyState === 1)
    );
    return sockets.length > 0 ? sockets[sockets.length - 1] : null;
  }

  abortAllPending(reason = "Connection closed; active task aborted.") {
    this.sessionGeneration++;
    for (const [reqId, entry] of Array.from(this.pending.entries())) {
      clearTimeout(entry.timer);
      this.pending.delete(reqId);
      entry.resolve({ ok: false, aborted_by_user: true, error: reason });
    }
  }

  async sendOneCommand(cmd, args, timeoutMs = 28000, expectedGen = null) {
    if (expectedGen !== null && this.sessionGeneration !== expectedGen) {
      return { ok: false, aborted_by_user: true, error: "Task aborted by user." };
    }
    const ws = this.getActiveSocket();
    if (!ws) {
      return {
        ok: false,
        error: "Phone is not connected. Open Gemini Phone MCP on Android and tap Connect."
      };
    }
    const reqId = crypto.randomUUID();
    const clampedTimeout = Math.min(Math.max(Number(timeoutMs || 28000), 3000), 29000);

    const responsePromise = new Promise((resolve) => {
      const timer = setTimeout(() => {
        this.pending.delete(reqId);
        resolve({
          ok: false,
          error: "Device response timed out."
        });
      }, clampedTimeout);
      this.pending.set(reqId, {
        resolve,
        timer,
        ws,
        cmd,
        args: args || {}
      });
    });

    try {
      ws.send(JSON.stringify({
        type: "cmd",
        reqId,
        cmd,
        args: args || {},
        ts: Date.now()
      }));
    } catch {
      const entry = this.pending.get(reqId);
      if (entry) {
        clearTimeout(entry.timer);
        this.pending.delete(reqId);
      }
      return { ok: false, aborted_by_user: true, error: "Phone disconnected; task aborted." };
    }

    return await responsePromise;
  }

  async fetch(request) {
    const url = new URL(request.url);

    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade") !== "websocket") {
        return new Response("Expected WebSocket", { status: 426 });
      }
      this.abortAllPending("New session started; stale tasks cancelled.");
      const oldSockets = this.ctx.getWebSockets();
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server);
      for (const oldWs of oldSockets) {
        if (oldWs !== server) {
          try { oldWs.close(1000, "replaced_by_new_connection"); } catch {}
        }
      }
      return new Response(null, { status: 101, webSocket: client });
    }

    if (url.pathname === "/command") {
      const payload = await request.json();
      const startGen = this.sessionGeneration;

      if (payload.cmd === "phone_batch") {
        const steps = Array.isArray(payload.args?.steps) ? payload.args.steps.slice(0, 120) : [];
        if (steps.length === 0) {
          return jsonResponse({ ok: false, error: "steps array is empty." }, 200);
        }
        const results = [];
        let lastScreen = null;
        for (let i = 0; i < steps.length; i++) {
          if (this.sessionGeneration !== startGen) {
            return jsonResponse({
              ok: false,
              aborted_by_user: true,
              failed_step: i + 1,
              error: "Task stopped by user.",
              completed_steps: results,
              last_screen: lastScreen
            }, 200);
          }
          const norm = normalizeBatchStep(steps[i]);
          const res = await this.sendOneCommand(norm.cmd, norm.args, 24000, startGen);
          results.push({
            step: i + 1,
            action: norm.cmd,
            ok: res.ok !== false,
            error: res.error,
            found_text: res.found_text
          });
          if (res.elements) lastScreen = res;
          if (res.ok === false || res.aborted_by_user === true || this.sessionGeneration !== startGen) {
            return jsonResponse({
              ok: false,
              aborted_by_user: res.aborted_by_user === true || this.sessionGeneration !== startGen,
              failed_step: i + 1,
              error: res.error || "Step failed or aborted.",
              completed_steps: results,
              last_screen: lastScreen
            }, 200);
          }
        }
        return jsonResponse({
          ok: true,
          executed_count: results.length,
          steps: results,
          last_screen: lastScreen
        }, 200);
      }

      const result = await this.sendOneCommand(payload.cmd, payload.args || {}, payload.timeoutMs || 28000, startGen);
      return jsonResponse(result, 200);
    }

    if (url.pathname === "/disconnect") {
      this.abortAllPending("Session revoked.");
      for (const ws of this.ctx.getWebSockets()) {
        try { ws.close(1000, "revoked"); } catch {}
      }
      return jsonResponse({ ok: true });
    }

    return jsonResponse({ error: "not_found" }, 404);
  }

  async webSocketMessage(ws, message) {
    if (typeof message !== "string") return;
    if (message === "ping") {
      ws.send("pong");
      return;
    }
    let data;
    try { data = JSON.parse(message); } catch { return; }
    if (data.type === "abort") {
      this.abortAllPending(data.reason || "Task stopped by user.");
      return;
    }
    if (data.type === "res" && data.reqId && this.pending.has(data.reqId)) {
      const entry = this.pending.get(data.reqId);
      clearTimeout(entry.timer);
      this.pending.delete(data.reqId);
      if (data.payload && data.payload.aborted_by_user === true) {
        this.sessionGeneration++;
      }
      entry.resolve(data.payload ?? { ok: true });
    }
  }

  async webSocketClose(ws) {
    this.sessionGeneration++;
    for (const [reqId, entry] of Array.from(this.pending.entries())) {
      if (entry.ws !== ws) continue;
      clearTimeout(entry.timer);
      this.pending.delete(reqId);
      entry.resolve({
        ok: false,
        aborted_by_user: true,
        error: "Phone disconnected; task aborted."
      });
    }
  }

  async webSocketError(ws) {
    await this.webSocketClose(ws);
  }
}

function normalizeBatchStep(step) {
  const s = step && typeof step === "object" ? step : {};
  const act = String(s.action || "").toLowerCase();
  if (act === "read_screen") {
    return { cmd: "get_screen_elements", args: { include_non_interactive: s.include_non_interactive ?? true } };
  }
  if (act === "read_status") {
    return { cmd: "get_device_status", args: {} };
  }
  if (act === "wait") {
    return { cmd: "wait_seconds", args: { seconds: s.seconds ?? 1.5, return_screen: true } };
  }
  return normalizeUnifiedTool("phone_act", s);
}

function normalizeUnifiedTool(toolName, rawArgs) {
  const args = rawArgs && typeof rawArgs === "object" ? { ...rawArgs } : {};
  if (toolName === "phone_batch") {
    return { cmd: "phone_batch", args };
  }
  if (toolName === "phone_read") {
    const mode = String(args.mode || "screen").toLowerCase();
    if (mode === "status") {
      return { cmd: "get_device_status", args: {} };
    }
    if (mode === "wait") {
      return {
        cmd: "wait_seconds",
        args: {
          seconds: args.seconds ?? 1.5,
          return_screen: true
        }
      };
    }
    return {
      cmd: "get_screen_elements",
      args: {
        include_non_interactive: args.include_non_interactive ?? true
      }
    };
  }

  if (toolName === "phone_act") {
    const act = String(args.action || "").toLowerCase();
    if (act === "tap") {
      return { cmd: "tap", args: { x: args.x, y: args.y, label: args.label || "" } };
    }
    if (act === "long_press") {
      return {
        cmd: "long_press",
        args: { x: args.x, y: args.y, duration_ms: args.duration_ms ?? 850, label: args.label || "" }
      };
    }
    if (act === "swipe") {
      return {
        cmd: "swipe",
        args: {
          x1: args.x1, y1: args.y1, x2: args.x2, y2: args.y2,
          duration_ms: args.duration_ms ?? 680,
          label: args.label || ""
        }
      };
    }
    if (act === "find_and_tap") {
      return {
        cmd: "find_and_tap",
        args: {
          target_text: args.target_text || args.text || "",
          max_swipes: args.max_swipes ?? 6,
          scroll_dir: args.scroll_dir || "down",
          label: args.label || ""
        }
      };
    }
    if (act === "type_text") {
      return {
        cmd: "type_text",
        args: {
          text: args.text ?? "",
          x: args.x,
          y: args.y,
          clear_first: args.clear_first ?? true,
          submit: args.submit ?? false,
          label: args.label || ""
        }
      };
    }
    if (act === "press_system_key") {
      return { cmd: "press_system_key", args: { key: args.key || "" } };
    }
    if (act === "open_app") {
      return {
        cmd: "open_app",
        args: { query: args.query || "", visual_tap: args.visual_tap ?? true }
      };
    }
    if (act === "set_volume") {
      return {
        cmd: "set_volume",
        args: {
          volume_percent: args.volume_percent,
          stream: args.stream || "media",
          direction: args.direction || "",
          label: args.label || ""
        }
      };
    }
    if (act === "show_summary") {
      return { cmd: "show_summary", args: { text: args.text || args.label || "Task completed." } };
    }
  }

  return { cmd: toolName, args };
}

async function parseTokenRequestBody(request) {
  const ct = (request.headers.get("Content-Type") || "").toLowerCase();
  let params = {};
  if (ct.includes("application/json")) {
    params = await request.json().catch(() => ({}));
  } else {
    const text = await request.text();
    const usp = new URLSearchParams(text);
    for (const [k, v] of usp.entries()) params[k] = v;
  }
  const authHeader = request.headers.get("Authorization") || "";
  if (authHeader.startsWith("Basic ")) {
    try {
      const decoded = atob(authHeader.slice(6).trim());
      const idx = decoded.indexOf(":");
      if (idx !== -1) {
        if (!params.client_id) params.client_id = decoded.slice(0, idx);
        if (!params.client_secret) params.client_secret = decoded.slice(idx + 1);
      }
    } catch {}
  }
  return params;
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    const url = new URL(request.url);
    const origin = url.origin;
    const authStub = env.AUTH_STORE.get(env.AUTH_STORE.idFromName("global"));

    if (url.pathname === "/" && request.method === "GET") {
      return jsonResponse({
        service: "Gemini Phone MCP Relay",
        version: SERVER_INFO.version,
        status: "online",
        mcp_endpoint: origin + "/mcp",
        oauth_discovery: origin + "/.well-known/oauth-authorization-server",
        privacy: "zero-logging stateless RAM relay"
      });
    }

    if (
      url.pathname === "/.well-known/oauth-protected-resource" ||
      url.pathname === "/.well-known/oauth-protected-resource/mcp"
    ) {
      return jsonResponse({
        resource: origin + "/mcp",
        authorization_servers: [origin],
        bearer_methods_supported: ["header"],
        scopes_supported: ["phone:control"]
      });
    }

    if (
      url.pathname === "/.well-known/oauth-authorization-server" ||
      url.pathname === "/.well-known/openid-configuration"
    ) {
      return jsonResponse({
        issuer: origin,
        authorization_endpoint: origin + "/authorize",
        token_endpoint: origin + "/token",
        registration_endpoint: origin + "/register",
        response_types_supported: ["code"],
        grant_types_supported: ["authorization_code", "refresh_token"],
        token_endpoint_auth_methods_supported: ["none", "client_secret_post", "client_secret_basic"],
        code_challenge_methods_supported: ["S256", "plain"],
        scopes_supported: ["phone:control"]
      });
    }

    if (url.pathname === "/register" && request.method === "POST") {
      const body = await request.json().catch(() => ({}));
      return authStub.fetch(internalUrl(request, "/oauth/register"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body)
      });
    }

    if (url.pathname === "/authorize" && request.method === "GET") {
      const p = Object.fromEntries(url.searchParams.entries());
      if (!p.redirect_uri) return new Response("Missing redirect_uri", { status: 400 });
      const clientRes = await authStub.fetch(internalUrl(request, "/oauth/client"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ client_id: p.client_id || "" })
      });
      const clientInfo = await clientRes.json();
      const redirectAllowed = clientInfo.found
        ? clientInfo.redirect_uris.includes(p.redirect_uri)
        : isAllowedFallbackRedirect(p.redirect_uri);
      if (!redirectAllowed) {
        return new Response("Invalid or unregistered redirect_uri", { status: 400 });
      }
      return new Response(
        renderAuthorizeHtml({ clientName: clientInfo.client_name || "Gemini MCP", params: p }),
        { status: 200, headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } }
      );
    }

    if (url.pathname === "/authorize" && request.method === "POST") {
      const form = await request.formData();
      const p = {};
      for (const [k, v] of form.entries()) p[k] = String(v);
      const clientRes = await authStub.fetch(internalUrl(request, "/oauth/client"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ client_id: p.client_id || "" })
      });
      const clientInfo = await clientRes.json();
      const redirectAllowed = clientInfo.found
        ? clientInfo.redirect_uris.includes(p.redirect_uri)
        : isAllowedFallbackRedirect(p.redirect_uri);
      if (!redirectAllowed) {
        return new Response("Invalid or unregistered redirect_uri", { status: 400 });
      }
      const consumeRes = await authStub.fetch(internalUrl(request, "/oauth/authorize_consume"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(p)
      });
      const consumeData = await consumeRes.json();
      if (!consumeData.ok) {
        const { pairing_code, ...rest } = p;
        return new Response(
          renderAuthorizeHtml({
            clientName: clientInfo.client_name || "Gemini MCP",
            params: rest,
            errorMsg: consumeData.error || "Pairing failed."
          }),
          { status: 400, headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } }
        );
      }
      const redir = new URL(p.redirect_uri);
      redir.searchParams.set("code", consumeData.code);
      if (p.state) redir.searchParams.set("state", p.state);
      return Response.redirect(redir.toString(), 302);
    }

    if (url.pathname === "/token" && request.method === "POST") {
      const body = await parseTokenRequestBody(request);
      return authStub.fetch(internalUrl(request, "/oauth/token"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body)
      });
    }

    if (url.pathname === "/api/pair/create" && request.method === "POST") {
      const body = await request.json().catch(() => ({}));
      return authStub.fetch(internalUrl(request, "/device/pair"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body)
      });
    }

    if (url.pathname === "/api/device/revoke" && request.method === "POST") {
      const body = await request.json().catch(() => ({}));
      const revRes = await authStub.fetch(internalUrl(request, "/device/revoke"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body)
      });
      if (revRes.ok && body.device_id) {
        const roomStub = env.PHONE_ROOM.get(env.PHONE_ROOM.idFromName(body.device_id));
        await roomStub.fetch(internalUrl(request, "/disconnect"), { method: "POST" });
      }
      return revRes;
    }

    if (url.pathname === "/ws/device") {
      const auth = request.headers.get("Authorization") || "";
      let deviceId = "";
      let deviceSecret = "";
      if (auth.startsWith("Bearer ")) {
        const raw = auth.slice(7).trim();
        const idx = raw.indexOf(":");
        if (idx !== -1) {
          deviceId = raw.slice(0, idx);
          deviceSecret = raw.slice(idx + 1);
        }
      }
      if (!deviceId || !deviceSecret) {
        return jsonResponse({ error: "missing_device_auth" }, 401);
      }
      const verifyRes = await authStub.fetch(internalUrl(request, "/device/verify"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ device_id: deviceId, device_secret: deviceSecret })
      });
      if (!verifyRes.ok) {
        return jsonResponse({ error: "invalid_device_auth" }, 401);
      }
      const roomStub = env.PHONE_ROOM.get(env.PHONE_ROOM.idFromName(deviceId));
      return roomStub.fetch(new Request(internalUrl(request, "/ws"), request));
    }

    if (url.pathname === "/mcp") {
      const auth = request.headers.get("Authorization") || "";
      const token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
      const wwwAuth = `Bearer resource_metadata="${origin}/.well-known/oauth-protected-resource", scope="phone:control"`;
      if (!token) {
        return jsonResponse({ error: "unauthorized" }, 401, { "WWW-Authenticate": wwwAuth });
      }
      const introspectRes = await authStub.fetch(internalUrl(request, "/oauth/introspect"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ access_token: token })
      });
      if (!introspectRes.ok) {
        return jsonResponse({ error: "invalid_token" }, 401, { "WWW-Authenticate": wwwAuth });
      }
      const tokenInfo = await introspectRes.json();

      if (request.method === "GET") {
        return new Response(null, { status: 405, headers: corsHeaders({ Allow: "POST, DELETE, OPTIONS" }) });
      }
      if (request.method === "DELETE") {
        return new Response(null, { status: 204, headers: corsHeaders() });
      }
      if (request.method !== "POST") {
        return jsonResponse({ error: "method_not_allowed" }, 405);
      }

      const rpc = await request.json().catch(() => null);
      if (!rpc || typeof rpc !== "object") {
        return jsonResponse({ jsonrpc: "2.0", id: null, error: { code: -32700, message: "Parse error" } }, 400);
      }

      if (rpc.id === undefined || rpc.id === null) {
        return new Response(null, { status: 202, headers: corsHeaders() });
      }

      if (rpc.method === "initialize") {
        const requested = rpc.params?.protocolVersion;
        const version = MCP_PROTOCOL_VERSIONS.includes(requested) ? requested : MCP_PROTOCOL_VERSIONS[0];
        return jsonResponse({
          jsonrpc: "2.0",
          id: rpc.id,
          result: {
            protocolVersion: version,
            capabilities: { tools: { listChanged: false } },
            serverInfo: SERVER_INFO
          }
        });
      }

      if (rpc.method === "ping") {
        return jsonResponse({ jsonrpc: "2.0", id: rpc.id, result: {} });
      }

      if (rpc.method === "tools/list") {
        return jsonResponse({ jsonrpc: "2.0", id: rpc.id, result: { tools: TOOLS } });
      }

      if (rpc.method === "tools/call") {
        const toolName = rpc.params?.name;
        const toolArgs = rpc.params?.arguments || {};
        const known = new Set(["phone_batch", "phone_read", "phone_act", "get_device_status", "get_screen_elements", "tap", "long_press", "swipe", "type_text", "press_system_key", "open_app", "wait_seconds", "set_volume", "find_and_tap", "show_summary"]);
        if (!known.has(toolName)) {
          return jsonResponse({
            jsonrpc: "2.0",
            id: rpc.id,
            error: { code: -32602, message: "Unknown tool: " + String(toolName) }
          });
        }
        const normalized = normalizeUnifiedTool(toolName, toolArgs);
        const roomStub = env.PHONE_ROOM.get(env.PHONE_ROOM.idFromName(tokenInfo.device_id));
        const cmdRes = await roomStub.fetch(internalUrl(request, "/command"), {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ cmd: normalized.cmd, args: normalized.args, timeoutMs: 28000 })
        });
        const cmdData = await cmdRes.json();
        return jsonResponse({
          jsonrpc: "2.0",
          id: rpc.id,
          result: {
            content: [{ type: "text", text: JSON.stringify(cmdData) }],
            isError: cmdData.ok === false
          }
        });
      }

      return jsonResponse({
        jsonrpc: "2.0",
        id: rpc.id,
        error: { code: -32601, message: "Method not found: " + String(rpc.method) }
      });
    }

    return jsonResponse({ error: "not_found" }, 404);
  }
};
