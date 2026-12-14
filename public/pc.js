"use strict";
(function () {
  const logEl = $("#log");
  function log(msg, cls) {
    const line = document.createElement("div");
    line.innerHTML = `<span class="t">${now()}</span> `;
    const span = document.createElement("span");
    if (cls) span.className = cls;
    span.textContent = msg;
    line.appendChild(span);
    logEl.appendChild(line);
    logEl.scrollTop = logEl.scrollHeight;
  }

  let relay = null;
  let pc = null;
  let dc = null;
  let room = null;
  let phoneOnline = false;
  let remoteStream = null;
  const receiving = new Map(); // fileId -> {name, mime, size, parts}

  function setPill(on, text) {
    $("#connPill").classList.toggle("on", !!on);
    $("#connText").textContent = text;
  }

  function phoneUrlFor(code) {
    return `${location.origin}/phone.html?code=${encodeURIComponent(code)}`;
  }

  function renderQr(url) {
    const box = $("#qrBox");
    box.innerHTML = "";
    if (window.QRCode) {
      try {
        new QRCode(box, { text: url, width: 176, height: 176, correctLevel: QRCode.CorrectLevel.M });
        return;
      } catch (e) { /* fall through */ }
    }
    box.innerHTML = `<span class="muted">QR unavailable offline — open the link below on your phone, or type the code.</span>`;
  }

  async function newSession() {
    try {
      if (relay) relay.close();
      if (pc) pc.close();
      pc = null; dc = null; phoneOnline = false; remoteStream = null;
      $("#remoteVideo").srcObject = null;
      $("#fileList").innerHTML = `<li class="muted">No files yet.</li>`;
      receiving.clear();

      const data = await apiPost("/api/create");
      room = data.room;
      const url = phoneUrlFor(data.code);
      $("#bigCode").textContent = data.code;
      $("#phoneUrl").value = url;
      renderQr(url);
      setPill(false, "waiting for phone…");
      $("#pairHint").textContent = "Waiting for your phone to enter the code…";
      // If the PC opened this via localhost, the QR points at the phone itself.
      // Nudge the user to re-open via the LAN address (or deploy/tunnel for HTTPS).
      if (["localhost", "127.0.0.1", "::1"].includes(location.hostname)) {
        try {
          const h = await (await fetch("/api/health")).json();
          if (h.lan && h.lan.length) {
            $("#pairHint").innerHTML =
              `📶 Same Wi-Fi trick: open <strong>${h.lan[0]}/pc</strong> on this PC instead — ` +
              `then the QR above will work from your phone. (For camera/mic you still need HTTPS — see README.)`;
          }
        } catch (e) { /* hint is best-effort */ }
      }
      log(`Pairing code ${data.code} created. Open the phone link and enter it.`);

      relay = new Relay(room, "pc", onRelayMessage, (up) => {
        if (!up && phoneOnline) log("Signalling connection lost — retrying automatically.", "warn");
      });
    } catch (e) {
      log(`Could not create a session: ${e.message}`, "err");
    }
  }

  function send(msg) {
    if (!relay) { log("Not connected to the relay yet.", "warn"); return; }
    relay.send(msg);
  }
  function control(action, extra) {
    if (!phoneOnline) { log("Phone is not paired yet — pair it first (step 1).", "warn"); return; }
    send(Object.assign({ type: "control", action }, extra || {}));
    log(`Asked phone: ${action}`);
  }

  function initPeerConnection() {
    if (pc) return;
    pc = new RTCPeerConnection(RTC_CONFIG);
    remoteStream = new MediaStream();
    $("#remoteVideo").srcObject = remoteStream;

    pc.addTransceiver("video", { direction: "recvonly" });
    pc.addTransceiver("audio", { direction: "recvonly" });

    dc = pc.createDataChannel("files");
    setupDataChannel(dc);

    pc.ontrack = (ev) => {
      remoteStream.addTrack(ev.track);
      $("#remoteVideo").srcObject = remoteStream;
      $("#feedHint").textContent = `Live ${ev.track.kind} feed from your phone.`;
      log(`Phone ${ev.track.kind} track started.`, "ok");
      ev.track.onended = () => log(`Phone ${ev.track.kind} track ended.`, "warn");
    };
    pc.onicecandidate = (ev) => {
      if (ev.candidate) send({ type: "ice", candidate: ev.candidate.toJSON() });
    };
    pc.onconnectionstatechange = () => {
      log(`Peer connection: ${pc.connectionState}`);
      if (pc.connectionState === "connected") log("Phone connected peer-to-peer ✓", "ok");
    };

    pc.createOffer()
      .then((offer) => pc.setLocalDescription(offer))
      .then(() => send({ type: "offer", sdp: pc.localDescription }))
      .catch((e) => log(`Could not start call: ${e.message}`, "err"));
  }

  function setupDataChannel(channel) {
    channel.binaryType = "arraybuffer";
    channel.onopen = () => log("File channel open — phone can send files now.", "ok");
    channel.onclose = () => log("File channel closed.", "warn");
    channel.onmessage = (ev) => {
      if (typeof ev.data === "string") {
        let msg;
        try { msg = JSON.parse(ev.data); } catch (e) { return; }
        if (msg.kind === "file-start") {
          receiving.set(msg.id, { name: msg.name, mime: msg.mime, size: msg.size, parts: [] });
          log(`Receiving ${msg.name} (${fmtBytes(msg.size)})…`);
        } else if (msg.kind === "file-end") {
          const f = receiving.get(msg.id);
          receiving.delete(msg.id);
          if (!f) return;
          const blob = new Blob(f.parts, { type: f.mime || "application/octet-stream" });
          addReceivedFile(f.name, blob);
          log(`Received ${f.name}`, "ok");
        }
        return;
      }
      // Binary chunk: append to the (single) in-flight file if ids are not
      // interleaved — the phone sends one file at a time.
      for (const f of receiving.values()) f.parts.push(ev.data);
    };
  }

  function addReceivedFile(name, blob) {
    const list = $("#fileList");
    if (list.querySelector(".muted") && !list.querySelector("a")) list.innerHTML = "";
    const li = document.createElement("li");
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = name;
    a.className = "filemeta";
    a.textContent = `⬇ ${name}`;
    li.appendChild(a);
    // Inline previews for photos/screenshots and voice clips from the Android app.
    if (blob.type.startsWith("image/")) {
      const img = document.createElement("img");
      img.src = url; img.alt = name;
      img.style.cssText = "height:72px;border-radius:8px;border:1px solid var(--line)";
      li.appendChild(img);
    } else if (blob.type.startsWith("audio/")) {
      const au = document.createElement("audio");
      au.controls = true; au.preload = "metadata"; au.src = url;
      au.style.height = "36px";
      li.appendChild(au);
    }
    const meta = document.createElement("span");
    meta.className = "muted";
    meta.textContent = fmtBytes(blob.size);
    li.appendChild(meta);
    list.prepend(li);
  }

  async function onRelayMessage(msg) {
    if (!msg || !msg.type) return;
    switch (msg.type) {
      case "peer":
        if (msg.role === "phone") {
          phoneOnline = !!msg.online;
          if (phoneOnline) {
            setPill(true, "phone paired ✓");
            $("#pairHint").textContent = "Phone paired ✓ — now use the controls below.";
            log("Phone paired ✓", "ok");
            initPeerConnection();
          } else {
            setPill(false, "phone disconnected");
            log("Phone disconnected.", "warn");
          }
        }
        break;
      case "offer": // renegotiation initiated by the phone (new media track)
        try {
          if (!pc) initPeerConnection();
          await pc.setRemoteDescription(new RTCSessionDescription(msg.sdp));
          const answer = await pc.createAnswer();
          await pc.setLocalDescription(answer);
          send({ type: "answer", sdp: pc.localDescription });
        } catch (e) { log(`Renegotiation failed: ${e.message}`, "err"); }
        break;
      case "answer":
        try { await pc.setRemoteDescription(new RTCSessionDescription(msg.sdp)); }
        catch (e) { log(`Answer failed: ${e.message}`, "err"); }
        break;
      case "ice":
        try { if (pc) await pc.addIceCandidate(new RTCIceCandidate(msg.candidate)); }
        catch (e) { /* stale candidate */ }
        break;
      case "location":
        renderLocation(msg);
        break;
      case "info":
        renderInfo(msg.info);
        break;
      case "clipboard":
        $("#clipResult").textContent = `Phone clipboard: “${msg.text}”`;
        log("Phone shared its clipboard.", "ok");
        break;
      case "clipboard-result":
        $("#clipResult").textContent = msg.ok ? "Copied to phone clipboard ✓" : `Phone could not copy: ${msg.error || "blocked by browser"}`;
        log(msg.ok ? "Clipboard copied on phone." : `Clipboard write failed on phone: ${msg.error}`, msg.ok ? "ok" : "warn");
        break;
      case "note":
        log(msg.text, msg.level || "");
        break;
      case "notification": // mirrored phone notification (Android companion)
        renderAndroidItem(`🔔 <strong>${escapeHtml(msg.title || msg.pkg || "notification")}</strong> — ${escapeHtml(msg.text || "")} <span class="muted">(${escapeHtml(msg.pkg || "")}, ${new Date(msg.at).toLocaleTimeString()})</span>`);
        log(`Phone notification: ${msg.title || msg.pkg} — ${msg.text || ""}`);
        break;
      case "sms-list":
        renderAndroidList("💬 Recent SMS", msg.items);
        break;
      case "calls-list":
        renderAndroidList("📞 Recent calls", msg.items);
        break;
      case "contacts-list":
        renderAndroidList("👥 Contacts", msg.items);
        break;
      case "apps-list":
        renderAndroidList("🧩 Installed apps", msg.items);
        break;
      case "file-uploaded":
        try {
          const res = await fetch(`/api/download/${encodeURIComponent(msg.id)}`);
          if (!res.ok) throw new Error(`HTTP ${res.status}`);
          const blob = await res.blob();
          addReceivedFile(msg.name, blob);
          log(`Received ${msg.name} from the Android app (${fmtBytes(msg.size)})`, "ok");
        } catch (e) {
          log(`File "${msg.name}" arrived but download failed: ${e.message}`, "err");
        }
        break;
    }
  }

  function renderLocation(m) {
    const maps = `https://www.google.com/maps?q=${encodeURIComponent(m.lat + "," + m.lng)}`;
    $("#locationBody").innerHTML = `
      <dl class="kv">
        <dt>Latitude</dt><dd>${m.lat.toFixed(6)}</dd>
        <dt>Longitude</dt><dd>${m.lng.toFixed(6)}</dd>
        <dt>Accuracy</dt><dd>±${Math.round(m.accuracy || 0)} m</dd>
        <dt>Updated</dt><dd>${new Date(m.at).toLocaleTimeString()}</dd>
      </dl>
      <div class="controls"><a class="btn" href="${maps}" target="_blank" rel="noopener">🗺️ Open in Maps</a></div>`;
    log("Received phone location.", "ok");
  }

  function renderInfo(info) {
    if (!info) return;
    const rows = Object.entries(info)
      .map(([k, v]) => `<dt>${k}</dt><dd>${(v === null || v === undefined || v === "") ? "—" : String(v)}</dd>`)
      .join("");
    $("#infoBody").innerHTML = `<dl class="kv">${rows}</dl>`;
    log("Received device info.", "ok");
  }

  function escapeHtml(s) {
    return String(s == null ? "" : s).replace(/[&<>"']/g, (c) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
  }
  function renderAndroidItem(html) {
    const box = $("#androidData");
    if (box.querySelector(".muted") && !box.querySelector("div")) box.innerHTML = "";
    const div = document.createElement("div");
    div.style.cssText = "padding:6px 0;border-bottom:1px solid var(--line);font-size:14px";
    div.innerHTML = html;
    box.prepend(div);
  }
  function renderAndroidList(title, items) {
    const box = $("#androidData");
    box.innerHTML = "";
    const h = document.createElement("div");
    h.innerHTML = `<strong>${escapeHtml(title)}</strong> <span class="muted">(${items ? items.length : 0} items)</span>`;
    h.style.cssText = "padding:6px 0 2px;font-size:14px";
    box.appendChild(h);
    if (!items || !items.length) {
      renderAndroidItem("No items returned (permission not granted on the phone yet?)");
      return;
    }
    for (const it of items) renderAndroidItem(escapeHtml(typeof it === "string" ? it : JSON.stringify(it)));
    log(`${title}: ${items.length} items received from phone.`);
  }

  // --- UI wiring -----------------------------------------------------------
  $("#newSessionBtn").addEventListener("click", newSession);
  $("#copyUrlBtn").addEventListener("click", async () => {
    try { await navigator.clipboard.writeText($("#phoneUrl").value); log("Phone link copied."); }
    catch (e) { $("#phoneUrl").select(); }
  });
  $("#reqCameraBtn").addEventListener("click", () => control("camera-on"));
  $("#reqMicBtn").addEventListener("click", () => control("mic-on"));
  $("#reqScreenBtn").addEventListener("click", () => control("screen-on"));
  $("#reqInfoBtn").addEventListener("click", () => control("info"));
  $("#reqFilesBtn").addEventListener("click", () => control("request-files"));
  $("#reqLocationBtn").addEventListener("click", () => control("location-once"));
  $("#readClipBtn").addEventListener("click", () => control("clipboard-read"));
  $("#reqSmsBtn").addEventListener("click", () => control("sms"));
  $("#reqCallsBtn").addEventListener("click", () => control("calls"));
  $("#reqAppsBtn").addEventListener("click", () => control("apps"));
  $("#reqPhotoBtn").addEventListener("click", () => control("photo"));
  $("#reqShotBtn").addEventListener("click", () => control("screenshot"));
  $("#reqAudioBtn").addEventListener("click", () => control("audio-clip"));
  $("#reqContactsBtn").addEventListener("click", () =>
    control("contacts", { query: $("#contactQuery").value.trim() }));
  $("#sendClipBtn").addEventListener("click", () => {
    const text = $("#clipText").value;
    if (!text) { log("Type some text first, then copy it to the phone.", "warn"); return; }
    control("clipboard-write", { text });
  });
  $("#sendAlertBtn").addEventListener("click", () => {
    const text = $("#alertText").value.trim() || "Hello from your PC!";
    control("alert", { text });
  });

  newSession();
})();
