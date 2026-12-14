"use strict";
/*
 * simply — signalling relay + static host.
 *
 * Zero dependencies (Node built-ins only) so it runs anywhere with:
 *   npm start
 *
 * Roles:
 *   - Hosts the PC dashboard (/) and the phone web app (/phone.html)
 *   - Pairs a PC and a phone with a 6-digit code
 *   - Relays WebRTC signalling (offer/answer/ICE) and small control
 *     messages between the two via SSE + POST. Media and files are
 *     peer-to-peer over WebRTC — they never go through this server.
 */
const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const os = require("os");

/** LAN IPv4 URLs for this machine — a phone on the same Wi-Fi can reach these
 *  (a QR encoding "localhost" from the PC would point the phone at itself). */
function lanUrls(port) {
  const urls = [];
  for (const addrs of Object.values(os.networkInterfaces())) {
    for (const a of addrs || []) {
      if (a.family === "IPv4" && !a.internal) urls.push(`http://${a.address}:${port}`);
    }
  }
  return urls;
}

const PORT = process.env.PORT || 3000;
const HOST = process.env.HOST || "0.0.0.0";
const PUBLIC_DIR = path.join(__dirname, "public");
const MAX_BODY = 1024 * 1024; // 1 MB — control messages only, never files
const ROOM_TTL_MS = 2 * 60 * 60 * 1000; // rooms expire after 2 hours

const rooms = new Map(); // roomId -> room
const uploads = new Map(); // uploadId -> {room, name, mime, data: Buffer, createdAt}
const MAX_UPLOAD = 256 * 1024 * 1024; // 256 MB

const MIME = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".webmanifest": "application/manifest+json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".ico": "image/x-icon",
};

function newRoom() {
  let room, code;
  do {
    room = crypto.randomBytes(6).toString("hex");
    code = String(crypto.randomInt(0, 1000000)).padStart(6, "0");
  } while (rooms.has(room) || [...rooms.values()].some((r) => r.code === code));
  const r = {
    room,
    code,
    createdAt: Date.now(),
    clients: { pc: new Set(), phone: new Set() },
    pending: { pc: [], phone: [] },
  };
  rooms.set(room, r);
  return r;
}

function roomByCode(code) {
  for (const r of rooms.values()) if (r.code === code) return r;
  return null;
}

setInterval(() => {
  const now = Date.now();
  for (const [id, r] of rooms) {
    if (now - r.createdAt > ROOM_TTL_MS) {
      for (const set of [r.clients.pc, r.clients.phone])
        for (const res of set) res.end();
      rooms.delete(id);
    }
  }
  for (const [id, u] of uploads) {
    if (now - u.createdAt > ROOM_TTL_MS) uploads.delete(id);
  }
}, 60 * 1000).unref();

function sendSse(res, obj) {
  res.write(`data: ${JSON.stringify(obj)}\n\n`);
}

function relay(roomObj, toRole, msg) {
  const set = roomObj.clients[toRole];
  if (!set || set.size === 0) {
    // Peer not connected yet — queue it (small, bounded).
    roomObj.pending[toRole].push(msg);
    if (roomObj.pending[toRole].length > 200) roomObj.pending[toRole].shift();
    return;
  }
  for (const res of set) sendSse(res, msg);
}

function json(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
  });
  res.end(body);
}

function readJson(req, cb) {
  let size = 0;
  const chunks = [];
  req.on("data", (c) => {
    size += c.length;
    if (size > MAX_BODY) {
      req.destroy();
      return cb(new Error("body too large"));
    }
    chunks.push(c);
  });
  req.on("end", () => {
    try {
      cb(null, JSON.parse(Buffer.concat(chunks).toString("utf8") || "{}"));
    } catch (e) {
      cb(e);
    }
  });
  req.on("error", cb);
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url, "http://localhost");

  // --- Health -------------------------------------------------------------
  if (url.pathname === "/api/health" && req.method === "GET") {
    return json(res, 200, { ok: true, rooms: rooms.size, time: Date.now(), lan: lanUrls(PORT) });
  }

  // --- Create a pairing room (PC) -----------------------------------------
  if (url.pathname === "/api/create" && req.method === "POST") {
    const r = newRoom();
    return json(res, 200, { room: r.room, code: r.code });
  }

  // --- Join with a pairing code (phone) -----------------------------------
  if (url.pathname === "/api/join" && req.method === "POST") {
    return readJson(req, (err, body) => {
      if (err) return json(res, 400, { error: "bad request" });
      const code = String(body.code || "").replace(/\D/g, "").padStart(6, "0");
      const r = roomByCode(code);
      if (!r) return json(res, 404, { error: "No room with that code. Check the code on your PC and try again." });
      return json(res, 200, { room: r.room, code: r.code });
    });
  }

  // --- SSE stream (signalling comes in here) ------------------------------
  if (url.pathname === "/api/sse" && req.method === "GET") {
    const roomId = url.searchParams.get("room");
    const role = url.searchParams.get("role");
    const r = rooms.get(roomId);
    if (!r || !["pc", "phone"].includes(role)) return json(res, 404, { error: "room not found" });

    res.writeHead(200, {
      "Content-Type": "text/event-stream; charset=utf-8",
      "Cache-Control": "no-cache, no-transform",
      Connection: "keep-alive",
    });
    res.write(": connected\n\n");
    r.clients[role].add(res);
    sendSse(res, { type: "hello", role });
    // Flush anything queued while this peer was away.
    for (const m of r.pending[role]) sendSse(res, m);
    r.pending[role] = [];
    // Tell the other side we are here.
    relay(r, role === "pc" ? "phone" : "pc", { type: "peer", role, online: true });

    const heartbeat = setInterval(() => res.write(": ping\n\n"), 25000);
    req.on("close", () => {
      clearInterval(heartbeat);
      r.clients[role].delete(res);
      relay(r, role === "pc" ? "phone" : "pc", { type: "peer", role, online: false });
    });
    return;
  }

  // --- Relay a message to the peer ----------------------------------------
  if (url.pathname === "/api/msg" && req.method === "POST") {
    return readJson(req, (err, body) => {
      if (err) return json(res, 400, { error: "bad request" });
      const r = rooms.get(body.room);
      if (!r || !["pc", "phone"].includes(body.role) || !body.msg) {
        return json(res, 404, { error: "room not found" });
      }
      const toRole = body.role === "pc" ? "phone" : "pc";
      relay(r, toRole, body.msg);
      return json(res, 200, { ok: true });
    });
  }

  // --- File upload (Android companion sends raw bytes; PC downloads) -------
  // POST /api/upload?room=<roomId>  header: x-filename (URI-encoded), body: raw bytes
  if (url.pathname === "/api/upload" && req.method === "POST") {
    const r = rooms.get(url.searchParams.get("room"));
    if (!r) return json(res, 404, { error: "room not found" });
    let name = "file";
    try { name = decodeURIComponent(req.headers["x-filename"] || "file") || "file"; } catch (e) { /* keep default */ }
    name = name.replace(/[\\/:*?"<>|]/g, "_").slice(0, 200);
    const chunks = [];
    let size = 0;
    let tooBig = false;
    req.on("data", (c) => {
      size += c.length;
      if (size > MAX_UPLOAD) { tooBig = true; req.destroy(); return; }
      chunks.push(c);
    });
    req.on("end", () => {
      if (tooBig) return;
      const id = crypto.randomBytes(8).toString("hex");
      const buf = Buffer.concat(chunks);
      const EXT_MIME = {
        ".m4a": "audio/mp4", ".mp3": "audio/mpeg", ".wav": "audio/wav",
        ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png",
        ".mp4": "video/mp4", ".txt": "text/plain",
      };
      const ext = (name.match(/\.[a-z0-9]+$/i) || [""])[0].toLowerCase();
      uploads.set(id, {
        room: r.room, name,
        mime: (req.headers["content-type"] && req.headers["content-type"] !== "application/octet-stream")
          ? req.headers["content-type"] : (EXT_MIME[ext] || "application/octet-stream"),
        data: buf, createdAt: Date.now(),
      });
      relay(r, "pc", { type: "file-uploaded", id, name, size: buf.length });
      return json(res, 201, { id, name, size: buf.length });
    });
    req.on("error", () => { if (!res.headersSent) json(res, 400, { error: "upload failed" }); });
    return;
  }

  // GET /api/download/<id> — PC fetches a file the phone/companion uploaded.
  const dl = url.pathname.match(/^\/api\/download\/([0-9a-f]+)$/);
  if (dl && req.method === "GET") {
    const u = uploads.get(dl[1]);
    if (!u) return json(res, 404, { error: "file not found (expired?)" });
    res.writeHead(200, {
      "Content-Type": u.mime,
      "Content-Length": u.data.length,
      "Content-Disposition": `attachment; filename="${encodeURIComponent(u.name)}"`,
    });
    return res.end(req.method === "HEAD" ? undefined : u.data);
  }

  // --- Static files ---------------------------------------------------------
  if (req.method === "GET" || req.method === "HEAD") {
    let pathname = decodeURIComponent(url.pathname);
    if (pathname === "/") pathname = "/index.html";
    if (pathname === "/pc") pathname = "/pc.html";
    if (pathname === "/phone") pathname = "/phone.html";
    const filePath = path.join(PUBLIC_DIR, pathname);
    if (!filePath.startsWith(PUBLIC_DIR)) {
      res.writeHead(403); return res.end("forbidden");
    }
    fs.readFile(filePath, (err, data) => {
      if (err) {
        res.writeHead(404, { "Content-Type": "text/plain" });
        return res.end("not found");
      }
      res.writeHead(200, {
        "Content-Type": MIME[path.extname(filePath)] || "application/octet-stream",
        "Cache-Control": "no-cache",
      });
      res.end(req.method === "HEAD" ? undefined : data);
    });
    return;
  }

  res.writeHead(405);
  res.end("method not allowed");
});

server.listen(PORT, HOST, () => {
  console.log(`\nsimply is running:`);
  console.log(`  PC dashboard : http://localhost:${PORT}/`);
  for (const u of lanUrls(PORT)) {
    console.log(`  Same Wi-Fi   : ${u}/  (open THIS on your PC so the phone QR works)`);
  }
  console.log(`  On your phone: scan the QR on the PC dashboard,`);
  console.log(`                 or deploy this server to a free HTTPS host`);
  console.log(`                 (see README) for access from anywhere.\n`);
});
