"use strict";
/* Shared helpers for the PC dashboard and the phone app. */

function $(sel, root) { return (root || document).querySelector(sel); }
function $all(sel, root) { return Array.from((root || document).querySelectorAll(sel)); }

function fmtBytes(n) {
  if (!n && n !== 0) return "-";
  const units = ["B", "KB", "MB", "GB"];
  let i = 0;
  while (n >= 1024 && i < units.length - 1) { n /= 1024; i++; }
  return `${n.toFixed(n >= 100 || i === 0 ? 0 : 1)} ${units[i]}`;
}

function now() {
  return new Date().toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
}

/** Relay client: talks to server.js over SSE (in) + POST (out). */
class Relay {
  constructor(room, role, onMessage, onStatus) {
    this.room = room;
    this.role = role;
    this.onMessage = onMessage || (() => {});
    this.onStatus = onStatus || (() => {});
    const qs = `room=${encodeURIComponent(room)}&role=${encodeURIComponent(role)}`;
    this.es = new EventSource(`/api/sse?${qs}`);
    this.es.onopen = () => this.onStatus(true);
    this.es.onerror = () => this.onStatus(false);
    this.es.onmessage = (ev) => {
      try { this.onMessage(JSON.parse(ev.data)); } catch (e) { /* ignore */ }
    };
  }
  send(msg) {
    return fetch("/api/msg", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ room: this.room, role: this.role, msg }),
    }).catch(() => {});
  }
  close() { try { this.es.close(); } catch (e) {} }
}

const RTC_CONFIG = {
  iceServers: [
    { urls: "stun:stun.l.google.com:19302" },
    { urls: "stun:stun1.l.google.com:19302" },
  ],
};

/** True when camera/mic/location APIs are available (HTTPS or localhost). */
function isSecureContext_() {
  return window.isSecureContext === true;
}

async function apiPost(path, body) {
  const r = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || `HTTP ${r.status}`);
  return data;
}
