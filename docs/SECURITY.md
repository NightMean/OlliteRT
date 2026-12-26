# Security

## Table of Contents

- [Bearer Token Authentication](#bearer-token-authentication)
- [Network Exposure](#network-exposure)
- [Client IP Access Rules](#client-ip-access-rules)
- [No HTTPS](#no-https)
- [Server Control Endpoints](#server-control-endpoints)
- [Model Sources](#model-sources)
- [Model Security](#model-security)

---

## Bearer Token Authentication

OlliteRT supports optional bearer token authentication to prevent unauthorized access to your server. This is a basic access control mechanism — the token is sent in plain text over HTTP. It prevents unauthorized access from other devices on your network but does not protect against traffic interception.

### Enabling Authentication

1. Go to **Settings → Server Configuration**
2. Toggle **Require Bearer Token** on — a random token is generated automatically
3. Save

---

### How It Works

When enabled, all API requests must include the token in the `Authorization` header:

```
Authorization: Bearer your-token-here
```

Requests without a valid token receive a `401 Unauthorized` response. See [Troubleshooting → 401 Unauthorized](TROUBLESHOOTING.md#401-unauthorized-error) if you're having auth issues.

> [!NOTE]
> When bearer auth is **disabled** (the default), all endpoints are open — no API key or header is needed. OlliteRT ignores the `Authorization` header entirely. Some clients require an API key field even when auth is disabled — enter any non-empty value (e.g. `unused`).

**Endpoints exempt from auth (even when enabled):**
- `GET /` and `GET /v1` — server info (version, status, endpoints)
- `GET /health` — health check (returns only status, no sensitive data)
- `GET /metrics` — Prometheus metrics
- `GET /ping` — simple liveness check

**Endpoints requiring auth (when enabled):**
- All `/v1/*` inference endpoints (chat completions, completions, responses, audio transcriptions, models)
- All `/v1/server/*` control endpoints (stop, reload, thinking, config)

---

### Credential Storage

OlliteRT stores the server bearer token and the provider tokens in SharedPreferences. Download workers read current provider tokens from Settings when needed. ModelScope downloads use the token for the matching International or China site. New Hugging Face download requests store the access mode in WorkManager. Older requests may retain an unused token copy until WorkManager replaces or prunes them. Android's app sandbox provides isolation for these values.

> [!IMPORTANT]
> The diagnostic settings snapshot in Logcat redacts the server bearer token and all provider tokens.

## Network Exposure

### What's Exposed

By default, OlliteRT listens on `0.0.0.0` on the configured port (`8000` by default), which means:

- **Accessible from any device on the same Wi-Fi network** — any computer, phone, or smart home hub on your LAN can reach the server
- **Not accessible from the internet** — unless you've configured port forwarding on your router

Under **Settings → Server Configuration → Listen on**, you can instead select:

- **This device only (loopback)** — binds to `127.0.0.1`; other devices cannot connect
- **Custom IP address** — binds to a numeric IPv4 or IPv6 address assigned to the phone

Changing the listener or port requires a server restart. The Status screen always shows the endpoint that the running server is actually advertising.

> [!CAUTION]
> **Never** expose OlliteRT directly to the internet. There is no HTTPS and bearer token auth is not designed for public-facing use. Use a VPN ([WireGuard](https://wireguard.com/), [Tailscale](https://tailscale.com/)) for remote access.

### Recommendations

With bearer authentication disabled, inference and audio requests from a browser
must originate from this server or a specifically configured CORS origin. The
wildcard CORS setting does not authorize anonymous browser writes. This is not
authentication: native clients can omit or forge browser headers, so enable a
bearer token to restrict LAN access. Server-control endpoints have a separate
policy and still require bearer authentication for protection against untrusted
browser origins.

| Risk | Mitigation |
|:-----|:-----------|
| Unauthorized LAN access | Enable bearer token authentication |
| Eavesdropping on LAN | Use a trusted home network; OlliteRT uses HTTP (not HTTPS) — traffic is unencrypted on the local network |
| Internet exposure | **Never** expose OlliteRT directly to the internet. If you need remote access, use a VPN ([WireGuard](https://wireguard.com/), [Tailscale](https://tailscale.com/)) to your home network |
| Port scanning | Change the default port from `8000` to a non-standard port in Settings |
| Shared/public Wi-Fi | Do not run OlliteRT on public or untrusted networks |

---

## Client IP Access Rules

The **Client IP access** setting can use an allowlist or blocklist. Rules accept numeric IPv4/IPv6 addresses and CIDR networks (for example, `192.168.1.25`, `192.168.1.0/24`, or `2001:db8::/64`). Hostnames are not accepted, so request admission never depends on DNS.

The policy checks the direct socket peer before CORS, authentication, request-body parsing, or inference. A rejected client receives `403 Forbidden`. Policy edits apply immediately without restarting the server. Behind a reverse proxy, the direct peer is the proxy unless the network design preserves the original source address; OlliteRT does not trust forwarded-IP headers for access decisions.

---

## No HTTPS

OlliteRT serves HTTP only — there is no TLS/SSL support. This is a deliberate choice:

- **Certificate management on Android is impractical** — no Let's Encrypt, no certificate renewal, no domain pointing to a phone's LAN IP
- **LAN traffic is typically trusted** — Home Assistant, Prometheus, and other local tools commonly communicate over HTTP on the LAN
- **Performance** — TLS adds overhead that is unnecessary for local-only communication

If you need encrypted communication, place OlliteRT behind a reverse proxy (e.g. Caddy, nginx) that terminates TLS, or use a VPN tunnel.

## Server Control Endpoints

The `/v1/server/*` endpoints allow remote control of the server:

| Endpoint | Action | Risk |
|:---------|:-------|:-----|
| `/v1/server/stop` | Stops the server | Denial of service |
| `/v1/server/reload` | Reloads the current model | Brief downtime during reload |
| `/v1/server/thinking` | Toggles thinking mode | Changes model behavior |
| `/v1/server/config` (`GET`, `POST`) | Reads or updates model and server settings | Exposes or changes inference, sampler, and lifecycle configuration |

> [!IMPORTANT]
> Without bearer token authentication enabled, anyone on your network can access these endpoints — including stopping your server or changing its settings. Enable auth in Settings to restrict access.

## Model Sources

OlliteRT supports custom model sources — JSON-based model lists fetched from a URL you configure. The built-in Official source points to a JSON file hosted on GitHub.

### Security Considerations

- **HTTP works only in your own network** — OlliteRT accepts `http://` for model lists and model files only when the address is private (for example `192.168.x.x`, `10.x.x.x`, a Tailscale address, or a name that resolves only to such addresses). Everything else needs `https://`. On HTTP, other devices in the same network can read or change the data, so use it only in a network you trust
- **Access tokens are never sent over HTTP** — Hugging Face and ModelScope tokens go only to the HTTPS addresses of these sites
- **Only add sources you trust** — a model source controls which models appear in your model list and where they are downloaded from
- **Fetching is periodic** — each enabled model source is fetched approximately every 24 hours to check for model updates. Only the HTTP request is sent; no device data, usage metrics, or personal information is included
- **Per-source isolation** — a failure or timeout fetching one model source does not affect others

## Model Security

- Models are downloaded from [HuggingFace](https://huggingface.co/litert-community) (for the built-in Official source) or from URLs specified by custom model sources
- Downloads use HTTPS, except for files that a custom source hosts in your own network over HTTP. Downloads from Hugging Face are pinned to a specific commit hash, but there is no post-download checksum verification
- Models are stored in the app's private storage directory — not accessible to other apps
- Imported models from local storage are copied to app-private storage
