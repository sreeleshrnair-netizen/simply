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
  function note(text, level) {
    log(text, level);
    if (relay) relay.send({ type: "note", text: `[phone] ${text}`, level: level || "" });
  }
  function setBtn(btn, on) {
    btn.classList.toggle("active", !!on);
  }
  function setPill(on, text) {
    $("#connPill").classList.toggle("on", !!on);
    $("#connText").textContent = text;
  }

  let relay = null;
  let pc = null;
  let dc = null;
  let remoteSet = false;
  let pendingIce = [];
  let renegInFlight = false;
  let renegQueued = false;

  const sendStream = new MediaStream();
  const camTracks = [];
  const screenTracks = [];
  let micStream = null;
  let watchId = null;

  const cameraBtn = $("#cameraBtn"), micBtn = $("#micBtn"),
        screenBtn = $("#screenBtn"), locationBtn = $("#locationBtn"),
        pickFilesBtn = $("#pickFilesBtn"), fileInput = $("#fileInput");

  // --- Trusted mode: grant once, PC requests then run without re-asking ----
  const trustedToggle = $("#trustedToggle");
  let trustedMode = true;
  try {
    trustedMode = localStorage.getItem("simply.trusted") !== "0";
    trustedToggle.checked = trustedMode;
  } catch (e) { /* storage unavailable */ }
  trustedToggle.addEventListener("change", () => {
    trustedMode = trustedToggle.checked;
    try { localStorage.setItem("simply.trusted", trustedMode ? "1" : "0"); } catch (e) {}
    log(trustedMode
      ? "Trusted mode ON — your paired PC can now request camera/mic/location/clipboard without you tapping again."
      : "Trusted mode OFF — sensitive PC requests will highlight the matching button for you to tap.", "ok");
  });

  async function permState(name) {
    try {
      const s = await navigator.permissions.query({ name });
      return s.state; // granted | denied | prompt
    } catch (e) { return "unknown"; }
  }
  async function refreshPermStatus() {
    const ul = $("#permStatus");
    if (!ul) return;
    const rows = [
      ["🎥 Camera", await permState("camera")],
      ["🎤 Microphone", await permState("microphone")],
      ["📍 Location", await permState("geolocation")],
      ["🔔 Alerts", (typeof Notification === "undefined") ? "unknown" : Notification.permission],
    ];
    ul.innerHTML = rows.map(([label, state]) =>
      `<li><span>${label}</span><span class="muted">${state}</span></li>`).join("");
  }

  $("#grantAllBtn").addEventListener("click", async () => {
    trustedToggle.checked = true;
    trustedMode = true;
    try { localStorage.setItem("simply.trusted", "1"); } catch (e) {}
    log("One-time setup: granting camera, microphone, location and alerts…");
    try {
      if (typeof Notification !== "undefined") await Notification.requestPermission();
    } catch (e) { log(`Alerts: ${e.message}`, "warn"); }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: true });
      stream.getTracks().forEach((t) => t.stop());
      log("Camera + microphone granted ✓", "ok");
    } catch (e) {
      log(`Camera/mic not granted (${e.name}). If this page is HTTP (not HTTPS), the browser blocks it — deploy/tunnel for HTTPS (README), or use the Android app.`, "err");
    }
    try {
      await new Promise((resolve, reject) =>
        navigator.geolocation.getCurrentPosition(resolve, reject, { timeout: 10000 }));
      log("Location granted ✓", "ok");
    } catch (e) {
      log(`Location not granted (${e.message}).`, "warn");
    }
    await refreshPermStatus();
    log("Done — from now on your PC can request these without you tapping again (browser may still expire permissions you never use).", "ok");
  });

  // --- Pairing -------------------------------------------------------------
  const params = new URLSearchParams(location.search);
  if (params.get("code")) $("#codeInput").value = params.get("code");
  if (!isSecureContext_()) $("#insecureNotice").classList.remove("hidden");

  $("#pairBtn").addEventListener("click", pair);
  $("#codeInput").addEventListener("keydown", (e) => { if (e.key === "Enter") pair(); });

  async function pair() {
    const code = $("#codeInput").value.replace(/\D/g, "");
    $("#pairError").textContent = "";
    if (code.length !== 6) { $("#pairError").textContent = "Enter the 6-digit code from your PC."; return; }
    try {
      const data = await apiPost("/api/join", { code });
      $("#appCard").classList.remove("hidden");
      $("#pairCard").classList.add("hidden");
      setPill(false, "connecting…");
      log("Paired with PC session. Waiting for the PC to connect…", "ok");
      if (relay) relay.close();
      relay = new Relay(data.room, "phone", onRelayMessage, (up) => {
        if (!up) setPill(false, "reconnecting…");
      });
      sendDeviceInfo();
      refreshPermStatus();
      if (trustedMode) log("Trusted mode is ON. Tap “Grant camera, mic, location & alerts — once” above if permissions aren't granted yet — after that you won't be asked again.");
    } catch (e) {
      $("#pairError").textContent = e.message;
    }
  }

  function send(msg) { if (relay) relay.send(msg); }

  async function collectInfo() {
    const nav = navigator;
    let battery = null;
    try {
      if (nav.getBattery) {
        const b = await nav.getBattery();
        battery = `${Math.round(b.level * 100)}%${b.charging ? " (charging)" : ""}`;
      }
    } catch (e) { /* unsupported */ }
    return {
      "Device": nav.userAgentData && nav.userAgentData.platform ? nav.userAgentData.platform : nav.platform,
      "Browser": nav.userAgent,
      "Language": nav.language,
      "Screen": `${screen.width}×${screen.height}`,
      "Cores": nav.hardwareConcurrency || "—",
      "Memory (GB)": nav.deviceMemory || "—",
      "Connection": (nav.connection && nav.connection.effectiveType) || "—",
      "Online": nav.onLine ? "yes" : "no",
      "Battery": battery || "—",
      "Secure page": window.isSecureContext ? "yes" : "no (camera/mic/location blocked)",
    };
  }
  async function sendDeviceInfo() {
    send({ type: "info", info: await collectInfo() });
  }

  // --- WebRTC (phone answers, PC offers; phone renegotiates on new tracks) --
  function ensurePeer() {
    if (pc) return pc;
    pc = new RTCPeerConnection(RTC_CONFIG);
    pc.onicecandidate = (ev) => {
      if (ev.candidate) send({ type: "ice", candidate: ev.candidate.toJSON() });
    };
    pc.ondatachannel = (ev) => {
      dc = ev.channel;
      dc.binaryType = "arraybuffer";
      dc.onopen = () => log("File channel open — you can send files now ✓", "ok");
      dc.onclose = () => log("File channel closed.", "warn");
    };
    pc.onnegotiationneeded = () => renegotiate();
    return pc;
  }

  async function renegotiate() {
    if (!pc || !remoteSet) return;
    if (renegInFlight) { renegQueued = true; return; }
    if (pc.signalingState !== "stable") { renegQueued = true; return; }
    renegInFlight = true;
    try {
      const offer = await pc.createOffer();
      await pc.setLocalDescription(offer);
      send({ type: "offer", sdp: pc.localDescription });
    } catch (e) {
      log(`Could not update the stream: ${e.message}`, "err");
    } finally {
      renegInFlight = false;
      if (renegQueued) { renegQueued = false; setTimeout(renegotiate, 150); }
    }
  }

  async function onRelayMessage(msg) {
    if (!msg || !msg.type) return;
    switch (msg.type) {
      case "peer":
        if (msg.role === "pc") {
          if (msg.online) { setPill(true, "paired ✓"); log("PC connected ✓", "ok"); }
          else { setPill(false, "PC offline"); log("PC disconnected.", "warn"); }
        }
        break;
      case "offer":
        try {
          ensurePeer();
          await pc.setRemoteDescription(new RTCSessionDescription(msg.sdp));
          remoteSet = true;
          for (const c of pendingIce) { try { await pc.addIceCandidate(new RTCIceCandidate(c)); } catch (e) {} }
          pendingIce = [];
          const answer = await pc.createAnswer();
          await pc.setLocalDescription(answer);
          send({ type: "answer", sdp: pc.localDescription });
          // If media was toggled before the first offer arrived, push it now.
          if (sendStream.getTracks().length) renegotiate();
        } catch (e) { log(`Connection failed: ${e.message}`, "err"); }
        break;
      case "ice":
        if (pc && remoteSet) {
          try { await pc.addIceCandidate(new RTCIceCandidate(msg.candidate)); } catch (e) {}
        } else pendingIce.push(msg.candidate);
        break;
      case "control":
        handleControl(msg);
        break;
    }
  }

  // --- Media toggles ---------------------------------------------------------
  function addTracksToSend(tracks) {
    ensurePeer();
    for (const t of tracks) { sendStream.addTrack(t); pc.addTrack(t, sendStream); }
  }
  function removeTracks(tracks) {
    for (const t of tracks) {
      try { pc && pc.removeTrack(sendStream.getTracks().find((x) => x === t)); } catch (e) {}
      sendStream.removeTrack(t);
      t.stop();
    }
  }

  async function toggleCamera(on) {
    try {
      if (on) {
        if (camTracks.length) return;
        const stream = await navigator.mediaDevices.getUserMedia({
          video: { facingMode: "environment" }, audio: false,
        });
        $("#localVideo").srcObject = stream;
        for (const t of stream.getVideoTracks()) camTracks.push(t);
        addTracksToSend(camTracks);
        setBtn(cameraBtn, true);
        log("Camera is ON — your PC can see it now.", "ok");
      } else {
        removeTracks(camTracks.splice(0));
        $("#localVideo").srcObject = null;
        setBtn(cameraBtn, false);
        log("Camera off.");
      }
      renegotiate();
    } catch (e) {
      setBtn(cameraBtn, false);
      note(`Camera could not start (${e.name}: ${e.message}). Tap 🎥 Camera here and allow access.`, "err");
    }
  }

  async function toggleMic(on) {
    try {
      if (on) {
        if (micStream) return;
        micStream = await navigator.mediaDevices.getUserMedia({ audio: true });
        addTracksToSend(micStream.getAudioTracks());
        setBtn(micBtn, true);
        log("Microphone is ON.", "ok");
      } else {
        if (micStream) { removeTracks(micStream.getAudioTracks()); micStream = null; }
        setBtn(micBtn, false);
        log("Microphone off.");
      }
      renegotiate();
    } catch (e) {
      setBtn(micBtn, false);
      note(`Microphone could not start (${e.name}: ${e.message}). Tap 🎤 Microphone here and allow access.`, "err");
    }
  }

  async function toggleScreen(on) {
    try {
      if (on) {
        if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
          note("Screen sharing is not supported in this browser (try Chrome on Android, or a desktop browser).", "err");
          return;
        }
        const stream = await navigator.mediaDevices.getDisplayMedia({ video: true });
        $("#screenVideo").classList.remove("hidden");
        $("#screenVideo").srcObject = stream;
        for (const t of stream.getVideoTracks()) {
          screenTracks.push(t);
          t.onended = () => toggleScreen(false);
        }
        addTracksToSend(screenTracks);
        setBtn(screenBtn, true);
        log("Screen sharing is ON.", "ok");
      } else {
        removeTracks(screenTracks.splice(0));
        $("#screenVideo").srcObject = null;
        $("#screenVideo").classList.add("hidden");
        setBtn(screenBtn, false);
        log("Screen sharing off.");
      }
      renegotiate();
    } catch (e) {
      setBtn(screenBtn, false);
      note(`Screen sharing could not start (${e.name}: ${e.message}).`, "err");
    }
  }

  function toggleLocation(on) {
    try {
      if (on) {
        if (watchId !== null) return;
        watchId = navigator.geolocation.watchPosition(
          (pos) => {
            send({
              type: "location",
              lat: pos.coords.latitude, lng: pos.coords.longitude,
              accuracy: pos.coords.accuracy, at: Date.now(),
            });
          },
          (err) => note(`Location error: ${err.message}`, "err"),
          { enableHighAccuracy: true, maximumAge: 5000 }
        );
        setBtn(locationBtn, true);
        log("Location sharing ON — your PC will get updates.", "ok");
      } else {
        if (watchId !== null) { navigator.geolocation.clearWatch(watchId); watchId = null; }
        setBtn(locationBtn, false);
        log("Location sharing off.");
      }
    } catch (e) {
      setBtn(locationBtn, false);
      note(`Location could not start: ${e.message}`, "err");
    }
  }

  // --- Remote control requests from the PC ----------------------------------
  function handleControl(msg) {
    // Trusted mode OFF: sensitive requests wait for a tap on this phone.
    const sensitiveButtons = {
      "camera-on": cameraBtn, "camera-off": cameraBtn,
      "mic-on": micBtn, "mic-off": micBtn,
      "screen-on": screenBtn, "screen-off": screenBtn,
      "location-once": locationBtn, "clipboard-read": $("#shareClipBtn"),
    };
    if (!trustedMode && sensitiveButtons[msg.action]) {
      const b = sensitiveButtons[msg.action];
      if (b) b.classList.add("attn");
      note(`Your PC asked for ${msg.action}, but trusted mode is OFF — tap the highlighted button here to allow it.`, "warn");
      return;
    }
    switch (msg.action) {
      case "camera-on": toggleCamera(true); break;
      case "camera-off": toggleCamera(false); break;
      case "mic-on": toggleMic(true); break;
      case "mic-off": toggleMic(false); break;
      case "screen-on": toggleScreen(true); break;
      case "screen-off": toggleScreen(false); break;
      case "info": sendDeviceInfo(); log("Sent device info to PC."); break;
      case "location-once":
        if (!("geolocation" in navigator)) { note("Location is not available in this browser.", "err"); break; }
        navigator.geolocation.getCurrentPosition(
          (pos) => send({
            type: "location",
            lat: pos.coords.latitude, lng: pos.coords.longitude,
            accuracy: pos.coords.accuracy, at: Date.now(),
          }),
          (err) => note(`Your PC asked for location but it failed: ${err.message}. Tap 📍 Location to allow it.`, "err")
        );
        break;
      case "request-files":
        pickFilesBtn.classList.add("attn");
        note("Your PC asked for files — tap “Pick files / photos to send” below 👇", "warn");
        if (navigator.vibrate) navigator.vibrate([80, 40, 80]);
        break;
      case "clipboard-read":
        (async () => {
          try {
            const text = await navigator.clipboard.readText();
            send({ type: "clipboard", text });
            log("Sent clipboard to PC.");
          } catch (e) {
            note(`Clipboard read was blocked by the browser (${e.name}). Tap this phone’s “Share my clipboard” button instead.`, "warn");
          }
        })();
        break;
      case "clipboard-write":
        (async () => {
          try {
            await navigator.clipboard.writeText(msg.text || "");
            send({ type: "clipboard-result", ok: true });
            log("Copied text from PC to your clipboard ✓", "ok");
          } catch (e) {
            send({ type: "clipboard-result", ok: false, error: `${e.name}: ${e.message}` });
            note("PC tried to copy text, but the browser blocked it — tap the page once, then ask again.", "warn");
          }
        })();
        break;
      case "alert":
        showAlert(msg.text || "Hello from your PC!");
        break;
    }
  }

  async function showAlert(text) {
    log(`Alert from PC: ${text}`, "warn");
    try {
      if (Notification.permission === "granted") {
        const reg = await navigator.serviceWorker.getRegistration();
        if (reg) await reg.showNotification("simply", { body: text, icon: "icon.svg" });
        else new Notification("simply", { body: text });
      }
    } catch (e) { /* alert still shown in the activity log */ }
  }

  // --- Local buttons ---------------------------------------------------------
  cameraBtn.addEventListener("click", () => toggleCamera(camTracks.length === 0));
  micBtn.addEventListener("click", () => toggleMic(!micStream));
  screenBtn.addEventListener("click", () => toggleScreen(screenTracks.length === 0));
  locationBtn.addEventListener("click", () => toggleLocation(watchId === null));

  $("#shareClipBtn").addEventListener("click", async () => {
    try {
      const text = await navigator.clipboard.readText();
      send({ type: "clipboard", text });
      $("#clipHint").innerHTML = `Clipboard shared: “${text.slice(0, 120)}${text.length > 120 ? "…" : ""}”`;
      log("Clipboard shared with PC ✓", "ok");
    } catch (e) {
      $("#clipHint").textContent = `Browser blocked clipboard read (${e.name}). On some browsers you must long-press in a text field — or paste text into any field first, then tap again.`;
    }
  });

  $("#alertsBtn").addEventListener("click", async () => {
    const perm = await Notification.requestPermission();
    $("#clipHint").textContent = perm === "granted"
      ? "Alerts allowed ✓ — your PC can now send you notifications."
      : "Alerts not allowed. You can still see PC alerts in the activity log above.";
    setBtn($("#alertsBtn"), perm === "granted");
  });

  // --- Sending files over the data channel -----------------------------------
  pickFilesBtn.addEventListener("click", () => {
    pickFilesBtn.classList.remove("attn");
    fileInput.click();
  });
  fileInput.addEventListener("change", () => sendFiles(fileInput.files));

  async function waitForDrain() {
    while (dc && dc.bufferedAmount > 1024 * 1024) {
      await new Promise((r) => setTimeout(r, 60));
    }
  }

  async function sendFiles(fileList) {
    const files = Array.from(fileList || []);
    fileInput.value = "";
    if (!files.length) return;
    if (!dc || dc.readyState !== "open") {
      log("File channel isn't open yet — wait for “paired ✓”, then try again.", "err");
      return;
    }
    for (const file of files) {
      const id = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
      const li = document.createElement("li");
      li.innerHTML = `<span class="filemeta"></span><progress max="100" value="0"></progress>`;
      li.querySelector(".filemeta").textContent = `${file.name} (${fmtBytes(file.size)})`;
      const bar = li.querySelector("progress");
      $("#sendList").prepend(li);

      dc.send(JSON.stringify({ kind: "file-start", id, name: file.name, mime: file.type, size: file.size }));
      const CHUNK = 60 * 1024;
      let offset = 0;
      while (offset < file.size) {
        const slice = file.slice(offset, offset + CHUNK);
        const buf = await slice.arrayBuffer();
        await waitForDrain();
        dc.send(buf);
        offset += CHUNK;
        bar.value = Math.min(100, Math.round((offset / file.size) * 100));
      }
      if (file.size === 0) bar.value = 100;
      await waitForDrain();
      dc.send(JSON.stringify({ kind: "file-end", id }));
      log(`Sent ${file.name} to PC ✓`, "ok");
    }
  }

  // --- Disconnect --------------------------------------------------------------
  $("#disconnectBtn").addEventListener("click", () => {
    toggleCamera(false); toggleMic(false); toggleScreen(false); toggleLocation(false);
    if (pc) { pc.close(); pc = null; dc = null; }
    if (relay) relay.close();
    setPill(false, "not paired");
    $("#appCard").classList.add("hidden");
    $("#pairCard").classList.remove("hidden");
    log("Disconnected. Re-pair any time with a new code.");
  });

  log("Enter the code from your PC to pair.");
})();
