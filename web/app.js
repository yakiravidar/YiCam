"use strict";
const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];
const pad = n => String(n).padStart(2, "0");
const hms = t => { const d = new Date(t * 1000); return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`; };
const hm = t => { const d = new Date(t * 1000); return `${pad(d.getHours())}:${pad(d.getMinutes())}`; };
const dateStr = d => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const dur = s => s < 60 ? `${Math.round(s)} שנ׳` : `${Math.floor(s / 60)}:${pad(Math.round(s % 60))} דק׳`;
const gb = b => (b / 1024 ** 3).toFixed(b > 10 * 1024 ** 3 ? 0 : 1) + " GB";

async function api(path, opts = {}) {
  if (opts.json !== undefined) {
    opts.method = opts.method || "POST";
    opts.headers = { "Content-Type": "application/json" };
    opts.body = JSON.stringify(opts.json);
  }
  const r = await fetch(path, opts);
  if (r.status === 401) { location.reload(); throw new Error("login"); }
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || r.statusText);
  return data;
}

let toastTimer;
function toast(msg, alert = false) {
  const t = $("#toast");
  t.textContent = msg;
  t.className = "toast show" + (alert ? " alert" : "");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (t.className = "toast"), 3500);
}

/* ------------------------------------------------------------ tabs */
let currentTab = "live";
function showTab(name) {
  currentTab = name;
  $$("#tabs button").forEach(b => b.classList.toggle("active", b.dataset.tab === name));
  $$(".tab").forEach(s => s.classList.toggle("active", s.id === "tab-" + name));
  // the MJPEG stream holds a connection open - only keep it while visible
  const live = $("#live");
  if (name === "live") { if (!live.src.includes("live.mjpg")) live.src = "/api/live.mjpg?" + Date.now(); }
  else live.removeAttribute("src");
  if (name === "history") loadHistory();
  if (name === "sd") loadSdDirs();
  if (name === "settings") loadSettings();
  canonTab(name === "canon");
  if (name !== "history") $("#vid").pause();
  history.replaceState(null, "", "#" + name);
}
$("#tabs").addEventListener("click", e => { if (e.target.dataset.tab) showTab(e.target.dataset.tab); });
$$("[data-goto]").forEach(b => b.addEventListener("click", () => showTab(b.dataset.goto)));
document.addEventListener("visibilitychange", () => {
  const live = $("#live");
  if (document.hidden) live.removeAttribute("src");
  else if (currentTab === "live") live.src = "/api/live.mjpg?" + Date.now();
});

/* ------------------------------------------------------------ status */
let status = {}, liveStalls = 0, lastBoot = null, wasOnline = true;
$("#live").addEventListener("error", () => {
  setTimeout(() => { if (currentTab === "live" && !document.hidden) $("#live").src = "/api/live.mjpg?" + Date.now(); }, 3000);
});
async function pollStatus() {
  try {
    status = await api("/api/status");
    $("#camName").textContent = status.name;
    document.title = status.name;
    $("#dot").className = "dot " + (status.online ? "on" : "off");
    $("#testTag").hidden = !status.test_source;
    const recState = status.workers.recorder?.state;
    const rb = $("#recBadge");
    rb.textContent = status.record_mode === "off" ? "הקלטה כבויה" : status.record_mode === "motion" ? "● מקליט בתנועה" : "● מקליט 24/7";
    rb.classList.toggle("rec-on", recState === "recording");
    $("#motionBadge").hidden = !status.motion.active;
    const msg = $("#liveMsg");
    if (status.online) msg.textContent = "";
    else {
      const err = status.workers.live?.error || "";
      msg.textContent = "אין חיבור למצלמה\n" +
        "אם עוד לא הותקנה קושחת yi-hack – זה צפוי (ראו README).\n" +
        "אחרת: בדקו שהמצלמה דולקת ושכתובת ה-IP בהגדרות נכונה.\n" +
        (err ? "(" + err.slice(0, 120) + ")\n" : "") + "מנסה שוב אוטומטית…";
    }
    // reconnect the live stream if it broke (server restart, Wi-Fi drop)
    const live = $("#live");
    const reconnect = (lastBoot && lastBoot !== status.boot) || (status.online && !wasOnline);
    lastBoot = status.boot; wasOnline = status.online;
    if (currentTab === "live" && !document.hidden && status.online) {
      if (reconnect || (!live.naturalWidth && ++liveStalls >= 3)) { liveStalls = 0; live.src = "/api/live.mjpg?" + Date.now(); }
      else if (live.naturalWidth) liveStalls = 0;
    }
    const lvl = status.motion.level;
    $("#levelBar").style.width = Math.min(100, lvl * 5) + "%";
    $("#levelVal").textContent = lvl.toFixed(1) + "%";
    const st = status.storage;
    $("#storageInfo").textContent = `בשימוש: ${gb(st.used)} (${st.segments} קטעים) · פנוי בדיסק: ${gb(st.free)} · ${st.dir}` +
      (status.restart_needed ? " · ⚠ יש להפעיל מחדש את YiCam כדי להחיל" : "");
  } catch (e) {
    $("#dot").className = "dot off";
    $("#liveMsg").textContent = "השרת של YiCam לא זמין";
  }
}
setInterval(pollStatus, 2000);

/* ------------------------------------------------------------ live events (SSE) */
function connectStream() {
  const es = new EventSource("/api/stream");
  es.onmessage = ev => {
    const m = JSON.parse(ev.data);
    if (m.type === "motion_start") {
      toast("🚨 זוהתה תנועה – " + hms(m.start), true);
      if (window.Notification && Notification.permission === "granted" && document.hidden) {
        new Notification(status.name || "YiCam", { body: "זוהתה תנועה " + hms(m.start), icon: "/thumb/" + m.id + ".jpg", tag: "yicam" });
      }
    }
    loadRecent();
    if (currentTab === "history" && $("#day").value === dateStr(new Date())) loadHistory(true);
  };
  es.onerror = () => { es.close(); setTimeout(connectStream, 5000); };
}

/* ------------------------------------------------------------ event cards */
function card(ev, onClick, tools = true) {
  const el = document.createElement("div");
  el.className = "card";
  el.dataset.id = ev.id;
  const length = ev.end ? ev.end - ev.start : null;
  const kind = ev.kind === "manual" ? `<span class="kind manual">ידני</span>` : `<span class="kind">תנועה</span>`;
  el.innerHTML = `<img loading="lazy" src="/thumb/${ev.id}.jpg?${ev.end || ""}" alt="">
    <div class="meta"><span>${hms(ev.start)}</span>${length === null ? '<span class="live-dot">● עכשיו</span>' : `<small>${dur(length)}</small>`}${kind}</div>`;
  if (tools) {
    const t = document.createElement("div");
    t.className = "tools";
    t.innerHTML = `<a title="הורדה" href="/api/clip?start=${ev.start - 5}&end=${(ev.end || ev.start + 30) + 5}">⬇</a><button title="מחיקה">🗑</button>`;
    t.querySelector("a").addEventListener("click", e => { e.stopPropagation(); toast("מכין את הקובץ להורדה…"); });
    t.querySelector("button").addEventListener("click", async e => {
      e.stopPropagation();
      if (!confirm("למחוק את האירוע?")) return;
      await api("/api/event?id=" + ev.id, { method: "DELETE" });
      el.remove();
    });
    el.appendChild(t);
  }
  el.addEventListener("click", () => onClick(ev, el));
  return el;
}

async function loadRecent() {
  const evs = await api("/api/events?limit=12").catch(() => []);
  const box = $("#recent");
  box.innerHTML = "";
  if (!evs.length) box.innerHTML = `<div class="empty">עדיין אין אירועים</div>`;
  evs.forEach(ev => box.appendChild(card(ev, openEvent, false)));
}

function openEvent(ev) {
  const d = new Date(ev.start * 1000);
  $("#day").value = dateStr(d);
  showTab("history");
  pendingPlay = ev;
}

/* ------------------------------------------------------------ history */
let hist = { segments: [], events: [] }, dayStart = 0, curSeg = null, pendingPlay = null, playingEvent = null;
const vid = $("#vid");

function dayRange() {
  const [y, m, d] = $("#day").value.split("-").map(Number);
  const s = new Date(y, m - 1, d).getTime() / 1000;
  const e = new Date(y, m - 1, d + 1).getTime() / 1000;
  return [s, e];
}

async function loadHistory(quiet = false) {
  if (!$("#day").value) $("#day").value = dateStr(new Date());
  const [s, e] = dayRange();
  dayStart = s;
  hist = await api(`/api/history?start=${s}&end=${e}`).catch(err => { if (!quiet) toast(err.message); return { segments: [], events: [] }; });
  drawTimeline();
  drawEvents();
  if (pendingPlay) { const ev = pendingPlay; pendingPlay = null; playEvent(ev); }
}

function drawEvents() {
  const f = $("#filter").value;
  const list = hist.events.filter(e => f === "all" || e.kind === f);
  $("#evTitle").textContent = `אירועים (${list.length})`;
  const box = $("#events");
  box.innerHTML = "";
  if (!list.length) box.innerHTML = `<div class="empty">אין אירועים ביום הזה</div>`;
  list.forEach(ev => {
    const c = card(ev, playEvent);
    if (playingEvent && playingEvent.id === ev.id) c.classList.add("playing");
    box.appendChild(c);
  });
}

function tlScale() {
  const zoom = parseFloat($("#zoom").value);
  const wrapW = $("#tlWrap").clientWidth;
  return { width: Math.round(wrapW * 24 / zoom), span: 86400 };
}
const xOf = (t, w) => ((t - dayStart) / 86400) * w;

function drawTimeline() {
  const tl = $("#timeline");
  const { width } = tlScale();
  tl.style.width = width + "px";
  const parts = [];
  const zoom = parseFloat($("#zoom").value);
  const step = zoom <= 0.5 ? 300 : zoom <= 2 ? 900 : zoom <= 6 ? 3600 : 3600 * 2;
  for (let t = 0; t <= 86400; t += step) {
    parts.push(`<div class="tick" style="left:${(t / 86400) * width}px"><span>${hm(dayStart + t)}</span></div>`);
  }
  for (const s of hist.segments) {
    const l = xOf(s.start, width), w = Math.max(1, xOf(s.end, width) - l);
    parts.push(`<div class="seg" style="left:${l}px;width:${w}px"></div>`);
  }
  const now = Date.now() / 1000;
  for (const e of hist.events) {
    const l = xOf(e.start, width), w = Math.max(3, xOf(e.end || now, width) - l);
    parts.push(`<div class="ev ${e.kind}" style="left:${l}px;width:${w}px" title="${hms(e.start)}"></div>`);
  }
  if (now > dayStart && now < dayStart + 86400) parts.push(`<div class="now" style="left:${xOf(now, width)}px"></div>`);
  parts.push(`<div class="head" id="playhead" hidden></div><div class="hover" id="tlHover" hidden></div>`);
  tl.innerHTML = parts.join("");
  updatePlayhead();
}

function timeFromEvent(e) {
  const tl = $("#timeline");
  const r = tl.getBoundingClientRect();
  return dayStart + ((e.clientX - r.left) / r.width) * 86400;
}
$("#timeline").addEventListener("click", e => { playingEvent = null; playAt(timeFromEvent(e)); drawEvents(); });
$("#timeline").addEventListener("mousemove", e => {
  const h = $("#tlHover");
  if (!h) return;
  const r = $("#timeline").getBoundingClientRect();
  h.hidden = false;
  h.style.left = e.clientX - r.left + "px";
  h.textContent = hms(timeFromEvent(e));
});
$("#timeline").addEventListener("mouseleave", () => { const h = $("#tlHover"); if (h) h.hidden = true; });

function playEvent(ev) {
  playingEvent = ev;
  playAt(ev.start - 3);
  drawEvents();
  const { width } = tlScale();
  const wrap = $("#tlWrap");
  wrap.scrollLeft = xOf(ev.start, width) - wrap.clientWidth / 2;
}

function playAt(t) {
  const segs = hist.segments;
  let s = segs.find(s => t >= s.start && t < s.end) || segs.find(s => s.start >= t);
  if (!s) {
    const live = Date.now() / 1000 - t < 120;
    $("#vidMsg").textContent = live ? "הקטע הזה עדיין מוקלט – יהיה זמין בעוד כדקה" : "אין הקלטה בזמן הזה";
    vid.removeAttribute("src"); vid.load();
    return;
  }
  curSeg = s;
  $("#vidMsg").textContent = "";
  const off = Math.max(0, t - s.start);
  vid.src = "/media/" + s.file;
  vid.onloadedmetadata = () => {
    vid.currentTime = off;
    vid.playbackRate = parseFloat($("#rate").value);
    vid.play().catch(() => {});
  };
}

vid.addEventListener("ended", () => {
  const i = hist.segments.indexOf(curSeg);
  const next = hist.segments[i + 1];
  if (next && next.start - curSeg.end < 5) playAt(next.start);
});
vid.addEventListener("timeupdate", updatePlayhead);
function curTime() { return curSeg ? curSeg.start + vid.currentTime : null; }
function updatePlayhead() {
  const ph = $("#playhead");
  const t = curTime();
  if (!ph || t === null) return;
  ph.hidden = false;
  ph.style.left = xOf(t, $("#timeline").clientWidth) + "px";
  $("#vidTime").textContent = new Date(t * 1000).toLocaleDateString("he-IL") + " " + hms(t);
}
$("#back30").onclick = () => { const t = curTime(); if (t) playAt(t - 30); };
$("#fwd30").onclick = () => { const t = curTime(); if (t) playAt(t + 30); };
$("#rate").onchange = () => (vid.playbackRate = parseFloat($("#rate").value));
$("#clipBtn").onclick = () => {
  let s, e;
  if (playingEvent) { s = playingEvent.start - 5; e = (playingEvent.end || playingEvent.start + 30) + 5; }
  else if (curSeg) { const t = curTime(); s = t - 30; e = t + 60; }
  else return toast("בחרו קודם אירוע או זמן בציר");
  toast("מכין את הקובץ להורדה…");
  location.href = `/api/clip?start=${s}&end=${e}`;
};
function shiftDay(n) {
  const [y, m, d] = $("#day").value.split("-").map(Number);
  $("#day").value = dateStr(new Date(y, m - 1, d + n));
  loadHistory();
}
$("#dayPrev").onclick = () => shiftDay(-1);
$("#dayNext").onclick = () => shiftDay(1);
$("#day").onchange = () => loadHistory();
$("#zoom").onchange = () => {
  drawTimeline();
  const t = curTime() || Date.now() / 1000;
  $("#tlWrap").scrollLeft = xOf(t, tlScale().width) - $("#tlWrap").clientWidth / 2;
};
$("#filter").onchange = drawEvents;
window.addEventListener("resize", () => { if (currentTab === "history") drawTimeline(); });

/* ------------------------------------------------------------ live actions */
$("#recBtn").onclick = async () => {
  try { await api("/api/record", { json: { seconds: 60 } }); toast("מקליט את הדקה הקרובה ✔"); }
  catch (e) { toast(e.message); }
};
let privacyOn = false;
$("#privacyBtn").onclick = async () => {
  try {
    await api("/api/camera/action", { json: { action: privacyOn ? "privacy_off" : "privacy_on" } });
    privacyOn = !privacyOn;
    $("#privacyBtn").classList.toggle("on", privacyOn);
    toast(privacyOn ? "מצב פרטיות הופעל – המצלמה לא משדרת" : "מצב פרטיות כובה");
  } catch (e) { toast("לא הצליח: " + e.message); }
};
$("#fullBtn").onclick = () => {
  const st = $("#liveStage");
  if (document.fullscreenElement) document.exitFullscreen();
  else st.requestFullscreen?.().catch(() => {});
};

/* ------------------------------------------------------------ camera SD */
async function loadSdDirs() {
  const box = $("#sdDirs");
  box.innerHTML = `<p class="hint" style="padding:10px">טוען…</p>`;
  try {
    const dirs = await api("/api/sd/dirs");
    box.innerHTML = dirs.length ? "" : `<p class="hint" style="padding:10px">אין קליפים בכרטיס</p>`;
    dirs.forEach(d => {
      const m = d.match(/(\d{4})Y(\d{2})M(\d{2})D(\d{2})H/);
      const b = document.createElement("button");
      b.textContent = `${m[3]}/${m[2]}/${m[1]}  ${m[4]}:00`;
      b.onclick = () => { $$("#sdDirs button").forEach(x => x.classList.remove("active")); b.classList.add("active"); loadSdFiles(d); };
      box.appendChild(b);
    });
  } catch (e) {
    box.innerHTML = `<p class="hint" style="padding:10px">לא ניתן לקרוא את הכרטיס של המצלמה.<br>${e.message}</p>`;
  }
}
async function loadSdFiles(dir) {
  const box = $("#sdFiles");
  box.innerHTML = "";
  const files = await api("/api/sd/files?dir=" + dir).catch(e => { toast(e.message); return []; });
  const hour = dir.match(/(\d{2})H/)[1];
  files.forEach(f => {
    const b = document.createElement("button");
    b.textContent = `${hour}:${f.name.slice(0, 2)}:${f.name.slice(3, 5)}`;
    b.onclick = () => {
      $$("#sdFiles button").forEach(x => x.classList.remove("active"));
      b.classList.add("active");
      const v = $("#sdVid");
      v.src = "/api/sd/file?path=" + encodeURIComponent(f.path);
      v.play().catch(() => {});
    };
    box.appendChild(b);
  });
}

/* ------------------------------------------------------------ settings */
let cfg = null, grid = [16, 9], ignore = new Set();
const CAM_LABELS = {
  switch_on: ["מצלמה פועלת", "yesno"],
  led: ["נורית סטטוס", "yesno"],
  ir: ["תאורת IR לראיית לילה", "yesno"],
  rotate: ["סיבוב תמונה 180°", "yesno"],
  save_video_on_motion: ["המצלמה שומרת ל-SD רק בתנועה", "yesno"],
  sensitivity: ["רגישות תנועה במצלמה", ["low", "medium", "high"], ["נמוכה", "בינונית", "גבוהה"]],
  baby_crying_detect: ["זיהוי בכי תינוק", "yesno"],
  sound_detection: ["זיהוי קול", "yesno"],
};

function getPath(o, p) { return p.split(".").reduce((a, k) => (a == null ? a : a[k]), o); }
function setPath(o, p, v) { const ks = p.split("."); const last = ks.pop(); ks.reduce((a, k) => (a[k] = a[k] || {}), o)[last] = v; }

async function loadSettings() {
  cfg = await api("/api/config");
  grid = cfg.grid;
  ignore = new Set(cfg.motion.ignore_cells || []);
  for (const el of $$("#settingsForm [name]")) {
    const v = getPath(cfg, el.name);
    if (el.type === "checkbox") el.checked = !!v;
    else el.value = v ?? "";
  }
  updateRangeLabels();
  loadZoneImage();
  loadCamSettings();
  loadTimezone();
  loadCamInfo();
}

function updateRangeLabels() {
  const f = $("#settingsForm");
  $("#sensVal").textContent = f["motion.sensitivity"].value;
  $("#areaVal").textContent = f["motion.min_area"].value + "%";
  $("#areaMark").style.left = Math.min(100, f["motion.min_area"].value * 5) + "%";
}
$("#settingsForm").addEventListener("input", updateRangeLabels);

$("#settingsForm").addEventListener("submit", async e => {
  e.preventDefault();
  const out = {};
  for (const el of $$("#settingsForm [name]")) {
    let v = el.type === "checkbox" ? el.checked : el.value;
    if (el.type === "range" || el.type === "number") v = parseFloat(v);
    setPath(out, el.name, v);
  }
  out.motion.ignore_cells = [...ignore].sort((a, b) => a - b);
  try {
    const r = await api("/api/config", { json: out });
    $("#saveMsg").textContent = r.restart_needed ? "נשמר ✔ – חלק מהשינויים דורשים הפעלה מחדש של YiCam" : "נשמר ✔";
    setTimeout(() => ($("#saveMsg").textContent = ""), 5000);
  } catch (err) { $("#saveMsg").textContent = "שגיאה: " + err.message; }
});

async function loadCamSettings() {
  const box = $("#camSettings");
  if (status.test_source) { box.innerHTML = `<p class="hint">במצב בדיקה אין מצלמה אמיתית להגדיר.</p>`; return; }
  try {
    const { values } = await api("/api/camera/settings");
    box.innerHTML = "";
    for (const [key, [label, type, names]] of Object.entries(CAM_LABELS)) {
      const row = document.createElement("label");
      row.className = "row";
      const cur = values[key];
      if (type === "yesno") {
        row.innerHTML = `<span>${label}</span><input type="checkbox" ${cur === "yes" ? "checked" : ""} ${cur === undefined ? "disabled" : ""}>`;
        row.querySelector("input").onchange = ev => setCam(key, ev.target.checked ? "yes" : "no", ev.target);
      } else {
        row.innerHTML = `<span>${label}</span><select>${type.map((v, i) => `<option value="${v}" ${cur === v ? "selected" : ""}>${names[i]}</option>`).join("")}</select>`;
        row.querySelector("select").onchange = ev => setCam(key, ev.target.value, ev.target);
      }
      box.appendChild(row);
    }
  } catch (e) {
    box.innerHTML = `<p class="hint">לא ניתן להתחבר ל-yi-hack במצלמה (${e.message}).<br>ודאו שהקושחה הותקנה ושכתובת ה-IP נכונה.</p>`;
  }
}
async function setCam(key, value, el) {
  el.disabled = true;
  try { await api("/api/camera/settings", { json: { [key]: value } }); toast("עודכן במצלמה ✔"); }
  catch (e) { toast("לא עודכן: " + e.message); }
  el.disabled = false;
}
const TZ_NAMES = { "<-05>5": "אקוודור (UTC-5)", "IST-2IDT,M3.4.4/26,M10.5.0": "ישראל", "UTC0": "UTC" };
async function loadTimezone() {
  const sel = $("#tzSelect");
  if (status.test_source) { sel.disabled = true; return; }
  try {
    const { current, options } = await api("/api/camera/timezone");
    sel.innerHTML = Object.keys(options).map(k => `<option value="${k}" ${k === current ? "selected" : ""}>${TZ_NAMES[k] || options[k]}</option>`).join("") +
      (current in options ? "" : `<option selected disabled>${current || "לא מוגדר"}</option>`);
    sel.dataset.current = current;
  } catch (e) { sel.innerHTML = `<option>לא זמין</option>`; sel.disabled = true; }
}
$("#tzSelect").onchange = async ev => {
  const sel = ev.target;
  if (!confirm(`לשנות את שעון המצלמה ל"${sel.selectedOptions[0].textContent}"? המצלמה תופעל מחדש ותהיה מנותקת כדקה.`)) { sel.value = sel.dataset.current; return; }
  sel.disabled = true;
  try { await api("/api/camera/timezone", { json: { tz: sel.value } }); sel.dataset.current = sel.value; toast("נשמר ✔ – המצלמה מופעלת מחדש"); }
  catch (e) { toast("לא נשמר: " + e.message); sel.value = sel.dataset.current; }
  sel.disabled = false;
};

$("#rebootBtn").onclick = async () => {
  if (!confirm("להפעיל מחדש את המצלמה? היא תהיה מנותקת כדקה.")) return;
  try { await api("/api/camera/action", { json: { action: "reboot" } }); toast("המצלמה מופעלת מחדש…"); }
  catch (e) { toast(e.message); }
};

async function loadCamInfo() {
  const box = $("#camInfo");
  if (status.test_source) { box.innerHTML = `<p class="hint">מצב בדיקה.</p>`; return; }
  try {
    const info = await api("/api/camera/info");
    const flat = [];
    (function walk(o, p) {
      for (const [k, v] of Object.entries(o)) {
        if (v && typeof v === "object") walk(v, p + k + ".");
        else flat.push([p + k, v]);
      }
    })(info, "");
    box.innerHTML = flat.map(([k, v]) => `<span>${k}</span><span dir="ltr">${String(v).replace(/</g, "&lt;")}</span>`).join("");
  } catch (e) { box.innerHTML = `<p class="hint">לא זמין (${e.message})</p>`; }
}

$("#notifBtn").onclick = async () => {
  if (!window.Notification) return toast("הדפדפן לא תומך בהתראות");
  if (!window.isSecureContext) return toast("התראות דפדפן עובדות רק במחשב עצמו (localhost). בטלפון השתמשו ב-ntfy.");
  const p = await Notification.requestPermission();
  toast(p === "granted" ? "התראות הופעלו ✔" : "ההרשאה נדחתה");
};

/* motion zones editor */
function loadZoneImage() {
  const img = $("#zoneImg");
  img.onload = drawZones;
  img.src = "/api/frame.jpg?" + Date.now();
  drawZones();
}
function drawZones() {
  const c = $("#zoneCanvas");
  const r = c.getBoundingClientRect();
  c.width = r.width * devicePixelRatio; c.height = r.height * devicePixelRatio;
  const ctx = c.getContext("2d");
  const [gw, gh] = grid, cw = c.width / gw, ch = c.height / gh;
  ctx.clearRect(0, 0, c.width, c.height);
  for (let i = 0; i < gw * gh; i++) {
    const x = (i % gw) * cw, y = Math.floor(i / gw) * ch;
    if (ignore.has(i)) { ctx.fillStyle = "rgba(244,63,94,.45)"; ctx.fillRect(x, y, cw, ch); }
    ctx.strokeStyle = "rgba(255,255,255,.18)"; ctx.strokeRect(x, y, cw, ch);
  }
}
(() => {
  const c = $("#zoneCanvas");
  let painting = null;
  const cellAt = e => {
    const r = c.getBoundingClientRect();
    const x = Math.floor(((e.clientX - r.left) / r.width) * grid[0]);
    const y = Math.floor(((e.clientY - r.top) / r.height) * grid[1]);
    if (x < 0 || y < 0 || x >= grid[0] || y >= grid[1]) return -1;
    return y * grid[0] + x;
  };
  c.addEventListener("pointerdown", e => {
    const i = cellAt(e); if (i < 0) return;
    painting = !ignore.has(i);
    painting ? ignore.add(i) : ignore.delete(i);
    c.setPointerCapture(e.pointerId);
    drawZones();
  });
  c.addEventListener("pointermove", e => {
    if (painting === null) return;
    const i = cellAt(e); if (i < 0) return;
    painting ? ignore.add(i) : ignore.delete(i);
    drawZones();
  });
  c.addEventListener("pointerup", () => (painting = null));
  $("#zonesClear").onclick = () => { ignore.clear(); drawZones(); };
})();

/* ------------------------------------------------------------ boot */
$("#day").value = dateStr(new Date());
pollStatus().then(() => {
  const start = (location.hash || "#live").slice(1);
  showTab(["live", "history", "sd", "settings"].includes(start) ? start : "live");
});
loadRecent();
connectStream();


/* ------------------------------------------------------------ Canon PowerShot */
let canonTimer = null, canonLastSeq = 0, canonStreaming = false, canonGalLoaded = false, canonState = {};
let canonSeries = null, canonSeriesShots = 0, canonNoteTimer = null;
const DRIVE = { 0: "⏱ כבוי", 16: "⏱ 10 שנ׳", 17: "⏱ 2 שנ׳", 7: "⏱ רצף" };
const FLASH = { 0: "⚡ כבוי", 1: "⚡ אוטו", 2: "⚡ מופעל", 3: "⚡ אוטו" };
function canonTab(active) {
  clearInterval(canonTimer);
  canonTimer = null;
  if (active) { canonPoll(); canonTimer = setInterval(canonPoll, 400); }
  else { $("#canonLive").removeAttribute("src"); canonStreaming = false; }
}
function canonNote(t) {
  const n = $("#canonNote");
  n.textContent = t; n.hidden = false;
  clearTimeout(canonNoteTimer);
  canonNoteTimer = setTimeout(() => (n.hidden = true), 3500);
}
function fillSelect(sel, values, labels, cur) {
  if (document.activeElement === sel) return;
  const key = values.join(",");
  if (sel.dataset.key !== key) {
    sel.innerHTML = "";
    for (const v of values) { const o = document.createElement("option"); o.value = v; o.textContent = labels[v] || v; sel.appendChild(o); }
    sel.dataset.key = key;
  }
  if (cur != null) sel.value = cur;
}
async function canonPoll() {
  let s;
  try { s = await api("/api/canon/status"); } catch (e) { return; }
  canonState = s;
  const live = s.stage === "live";
  $("#canonMsg").textContent = s.text || "";
  $("#canonMsg").hidden = live || !s.text;
  if (s.stage === "idle") { $("#canonMsg").hidden = false; $("#canonMsg").textContent = 'לחצו "התחבר ל-Canon"'; }
  $("#canonStart").hidden = s.running;
  $("#canonStop").hidden = !s.running;
  ["#canonControls", "#canonZoomCol", "#canonHud", "#canonKeys", "#canonGalHead"].forEach(id => ($(id).hidden = !live));
  if (live && !canonGalLoaded) { canonGalLoaded = true; canonLoadFolders(); }
  if (!live) { canonGalLoaded = false; if (canonSeries) canonStopSeries(); }
  canonShowDownloads(s.downloads || []);
  if (live && !canonStreaming) { $("#canonLive").src = "/api/canon/live.mjpg?" + Date.now(); canonStreaming = true; }
  if (!s.running && canonStreaming) { $("#canonLive").removeAttribute("src"); canonStreaming = false; }
  const z = $("#canonZoom");
  z.max = s.zoom_max || 201;
  if (document.activeElement !== z && canonGlide == null) z.value = s.zoom_pos ?? s.zoom ?? 0;
  if (!canonSeries) { $("#canonShoot").disabled = !!s.busy; $("#canonShoot").textContent = s.busy ? "…" : "◉"; }
  $("#canonSave").checked = s.save_to_pc;
  const sets = Object.fromEntries((s.settings || []).map(x => [x.code, x]));
  const drv = sets[0xD106], fl = sets[0xD056];
  fillSelect($("#canonTimer"), drv && drv.options.length ? drv.options.map(o => o.value) : [0, 17, 16], DRIVE, drv ? drv.value : 0);
  fillSelect($("#canonFlash"), fl && fl.options.length ? fl.options.map(o => o.value) : [fl ? fl.value : 3], FLASH, fl ? fl.value : null);
  const bat = s.battery >= 0 ? `🔋 ${s.battery >= 2 ? "מלאה" : s.battery == 1 ? "בינונית" : "חלשה"}` : "";
  const shots = s.shots >= 0 ? `📷 ${s.shots}` : "";
  const zp = Math.round(100 * (s.zoom_pos ?? s.zoom ?? 0) / (s.zoom_max || 201));
  $("#canonHud").textContent = [bat, shots, `🔍 ${zp}%${s.zoom_target != null ? " ➜" : ""}`, canonSeries ? `⏲ ${canonSeriesShots}` : ""].filter(Boolean).join("   ");
  if (s.shot_seq && s.shot_seq !== canonLastSeq) {
    if (canonLastSeq && s.last_shot) {
      if (canonSeries) { if (s.last_shot.name) canonSeriesShots++; canonNote(`⏲ ${canonSeriesShots} · ${s.last_shot.name || "לא צולם"}`); }
      else canonNote(s.last_shot.name ? `✓ ${s.last_shot.name}` + (s.last_shot.saved ? " · נשמר במחשב" : "") : "המצלמה לא צילמה (אולי לא נמצא פוקוס)");
    }
    canonLastSeq = s.shot_seq;
  }
}
const canonSpeed = () => +$("#canonSpeed").value;
function canonShootOnce() {
  const d = +$("#canonTimer").value;
  if (d === 16 || d === 17) canonNote(`⏱ מצלם בעוד ${d === 16 ? 10 : 2} שנ׳…`);
  api("/api/canon/shoot", { json: {} });
}
function canonStopSeries() {
  clearInterval(canonSeries); canonSeries = null;
  $("#canonShoot").classList.remove("series"); $("#canonShoot").textContent = "◉";
  canonNote(`⏲ הסדרה נעצרה אחרי ${canonSeriesShots} תמונות`);
}
function canonShutter() {
  if (canonSeries) return canonStopSeries();
  const every = +$("#canonInterval").value;
  if (every > 0) {
    canonSeriesShots = 0;
    canonSeries = setInterval(() => { if (!canonState.busy) canonShootOnce(); }, every * 1000);
    $("#canonShoot").classList.add("series"); $("#canonShoot").textContent = "■";
    canonNote(`⏲ סדרה: צילום כל ${every} שנ׳ – לחיצה נוספת עוצרת`);
  }
  canonShootOnce();
}
/* zoom: "glide" = hold to pick a target, release = one continuous move (smooth, the camera's own motor speed);
   other speeds = the lens steps while held */
let canonGlide = null, canonGlideTimer = null;
function canonZoomKey(dir) {
  if (canonSpeed() > 0) {
    if (dir) api("/api/canon/zoom_hold", { json: { dir, ms: canonSpeed() } }); else api("/api/canon/zoom_release", { json: {} });
    return;
  }
  const z = $("#canonZoom"), max = +z.max || 201;
  if (dir) {
    if (canonGlideTimer) return;
    canonGlide = canonState.zoom_pos ?? canonState.zoom ?? 0;
    canonGlideTimer = setInterval(() => { canonGlide = Math.max(0, Math.min(max, canonGlide + dir * Math.max(1, Math.round(max / 60)))); z.value = canonGlide; }, 50);
    return;
  }
  clearInterval(canonGlideTimer); canonGlideTimer = null;
  if (canonGlide != null) { api("/api/canon/zoom", { json: { value: canonGlide } }); canonGlide = null; }
}
function canonHold(btn, dir) {
  const start = e => { e.preventDefault(); btn.classList.add("held"); canonZoomKey(dir); };
  const stop = () => { if (!btn.classList.contains("held")) return; btn.classList.remove("held"); canonZoomKey(0); };
  btn.addEventListener("pointerdown", start);
  ["pointerup", "pointerleave", "pointercancel"].forEach(ev => btn.addEventListener(ev, stop));
}
canonHold($("#canonZIn"), +1);
canonHold($("#canonZOut"), -1);
$("#canonZoom").addEventListener("change", e => {
  const v = +e.target.value, ms = canonSpeed();
  if (ms === 0) api("/api/canon/zoom", { json: { value: v } });
  else api("/api/canon/zoom_smooth", { json: { value: v, speed: ms } });
  e.target.blur();
});
$("#canonStart").addEventListener("click", () => api("/api/canon/start", { json: {} }).then(canonPoll));
$("#canonStop").addEventListener("click", () => api("/api/canon/stop", { json: {} }).then(canonPoll));
$("#canonShoot").addEventListener("click", canonShutter);
$("#canonTimer").addEventListener("change", e => { api("/api/canon/set", { json: { code: 0xD106, value: +e.target.value } }); canonNote(DRIVE[e.target.value] || ""); e.target.blur(); });
$("#canonFlash").addEventListener("change", e => { api("/api/canon/set", { json: { code: 0xD056, value: +e.target.value } }); e.target.blur(); });
$("#canonFlash").addEventListener("mousedown", () => { if ($("#canonFlash").options.length < 2) canonNote("⚡ המצלמה מאפשרת כרגע רק את המצב הזה – אם הפלאש סגור, הרימו אותו"); });
$("#canonSpeed").addEventListener("change", e => { localStorage.canonSpeed2 = e.target.value; e.target.blur(); });
if (localStorage.canonSpeed2) $("#canonSpeed").value = localStorage.canonSpeed2;
$("#canonGridOn").checked = localStorage.canonGrid === "1";
$("#canonThirds").hidden = !$("#canonGridOn").checked;
$("#canonGridOn").addEventListener("change", e => { $("#canonThirds").hidden = !e.target.checked; localStorage.canonGrid = e.target.checked ? "1" : "0"; });
$("#canonSave").addEventListener("change", e => api("/api/canon/save", { json: { on: e.target.checked } }));

/* keyboard: hold ↑/↓ to zoom, space to shoot; in the viewer ←/→ browse, Esc closes */
let canonKeyHeld = 0;
document.addEventListener("keydown", e => {
  if (currentTab !== "canon" || /INPUT|SELECT|TEXTAREA/.test(document.activeElement.tagName) && document.activeElement.type !== "checkbox") return;
  if (!$("#canonView").hidden) {
    if (e.key === "ArrowLeft") { canonStep(-1); e.preventDefault(); }
    else if (e.key === "ArrowRight") { canonStep(+1); e.preventDefault(); }
    else if (e.key === "Escape") canonCloseView();
    return;
  }
  if (canonState.stage !== "live") return;
  const dir = e.key === "ArrowUp" ? 1 : e.key === "ArrowDown" ? -1 : 0;
  if (dir) { e.preventDefault(); if (!e.repeat && !canonKeyHeld) { canonKeyHeld = dir; canonZoomKey(dir); } }
  else if (e.key === " " && !e.repeat) { e.preventDefault(); canonShutter(); }
});
document.addEventListener("keyup", e => {
  if ((e.key === "ArrowUp" || e.key === "ArrowDown") && canonKeyHeld) { canonKeyHeld = 0; canonZoomKey(0); }
});

/* camera gallery */
let canonFolderH = 0, canonOffset = 0, canonTotal = 0, canonDlSeen = {}, canonItems = [], canonIdx = -1;
const mb = b => b >= 1e9 ? (b / 1e9).toFixed(2) + " GB" : (b / 1e6).toFixed(1) + " MB";
const fmtDate = d => (d || "").replace(/^(\d{4})(\d\d)(\d\d)T(\d\d)(\d\d).*/, "$3/$2/$1 $4:$5");
async function canonLoadFolders() {
  const sel = $("#canonFolder");
  sel.innerHTML = "<option>טוען…</option>";
  try {
    const fs = await api("/api/canon/folders");
    sel.innerHTML = "";
    for (const f of fs) { const o = document.createElement("option"); o.value = f.handle; o.textContent = "📁 " + f.name; sel.appendChild(o); }
    if (fs.length) canonLoadFiles(true); else $("#canonGallery").textContent = "לא נמצאו תיקיות בכרטיס";
  } catch (e) { sel.innerHTML = ""; canonNote("לא הצלחתי לקרוא את הכרטיס"); }
}
async function canonLoadFiles(reset) {
  if (reset) { canonFolderH = +$("#canonFolder").value; canonOffset = 0; canonItems = []; $("#canonGallery").innerHTML = ""; }
  $("#canonMore").hidden = true;
  const r = await api(`/api/canon/files?folder=${canonFolderH}&offset=${canonOffset}&limit=48`).catch(() => null);
  if (!r) return false;
  canonTotal = r.total;
  canonOffset += 48;
  for (const it of r.items) { canonItems.push(it); $("#canonGallery").appendChild(canonCard(it, canonItems.length - 1)); }
  $("#canonMore").hidden = canonOffset >= canonTotal;
  return true;
}
function canonCard(it, idx) {
  const c = document.createElement("div");
  c.className = "card";
  c.dataset.h = it.handle;
  const img = document.createElement("img");
  img.loading = "lazy";
  img.src = `/api/canon/thumb?h=${it.handle}`;
  img.onerror = () => img.removeAttribute("src");
  c.appendChild(img);
  const m = document.createElement("div");
  m.className = "meta";
  m.innerHTML = `<span>${it.video ? "🎬 " : ""}${it.name}<br><small>${fmtDate(it.date)} · ${mb(it.size)}</small></span>`;
  const k = document.createElement("span");
  k.className = "kind got"; k.textContent = "✓"; k.title = "נמצא במחשב"; k.hidden = !it.local;
  m.appendChild(k);
  c.appendChild(m);
  c.onclick = () => canonOpen(idx);
  return c;
}
function canonOpen(idx) {
  const it = canonItems[idx];
  if (!it) return;
  canonIdx = idx;
  const v = $("#canonViewVid"), im = $("#canonViewImg");
  v.pause(); v.hidden = true; im.hidden = true;
  $("#canonViewDl").hidden = !!it.local;
  $("#canonViewCap").textContent = `${idx + 1}/${canonTotal}   ${it.video ? "🎬 " : ""}${it.name}   ${fmtDate(it.date)}   ${mb(it.size)}` + (it.local ? "   ✓ במחשב" : "");
  if (it.video) {
    if (it.local) { v.src = `/api/canon/file?name=${encodeURIComponent(it.local)}`; v.hidden = false; }
    else { im.src = `/api/canon/thumb?h=${it.handle}`; im.hidden = false; $("#canonViewCap").textContent += "   ·   ⬇ כדי לצפות"; }
  } else {
    im.src = it.local ? `/api/canon/file?name=${encodeURIComponent(it.local)}` : `/api/canon/object?h=${it.handle}`;
    im.hidden = false;
  }
  $("#canonView").hidden = false;
}
async function canonStep(d) {
  const n = canonIdx + d;
  if (n < 0) return;
  if (n >= canonItems.length) {
    if (canonOffset < canonTotal && await canonLoadFiles(false)) return canonOpen(n);
    return;
  }
  canonOpen(n);
}
function canonCloseView() { $("#canonViewVid").pause(); $("#canonView").hidden = true; }
$("#canonViewClose").onclick = canonCloseView;
$("#canonViewPrev").onclick = () => canonStep(-1);
$("#canonViewNext").onclick = () => canonStep(+1);
$("#canonViewDl").onclick = () => { const it = canonItems[canonIdx]; if (it) api("/api/canon/download", { json: { handles: [it.handle] } }).then(() => ($("#canonViewCap").textContent += "   ·   ⬇ מוריד…")); };
let vx0 = null;
$("#canonView").addEventListener("pointerdown", e => (vx0 = e.clientX));
$("#canonView").addEventListener("pointerup", e => { if (vx0 != null && Math.abs(e.clientX - vx0) > 60) canonStep(e.clientX < vx0 ? 1 : -1); vx0 = null; });
$("#canonFolder").addEventListener("change", () => canonLoadFiles(true));
$("#canonReload").addEventListener("click", canonLoadFolders);
$("#canonMore").addEventListener("click", () => canonLoadFiles(false));
$("#canonDlAll").addEventListener("click", async () => {
  if (!confirm(`להוריד את כל ${canonTotal} הקבצים בתיקייה למחשב? (קבצים שכבר במחשב יידלגו)`)) return;
  const hs = [];
  for (let off = 0; off < canonTotal; off += 200) {
    const r = await api(`/api/canon/files?folder=${canonFolderH}&offset=${off}&limit=200`);
    r.items.filter(i => !i.local).forEach(i => hs.push(i.handle));
  }
  await api("/api/canon/download", { json: { handles: hs } });
  canonNote(`⬇ ${hs.length} קבצים בתור להורדה`);
});
function canonShowDownloads(list) {
  const run = list.filter(d => d.state === "running");
  const done = list.filter(d => d.state === "done").length, err = list.filter(d => d.state === "error");
  let t = "";
  if (run.length) t = `⬇ מוריד ${run.length}: ` + run.slice(0, 3).map(d => `${d.name} ${Math.round(100 * d.done / Math.max(1, d.size))}%`).join(" · ");
  if (done) t += (t ? "   ·   " : "") + `✓ ${done} הורדו ל-Pictures\\Canon`;
  if (err.length) t += `   ·   ⚠ ${err.length} נכשלו`;
  $("#canonDlState").textContent = t;
  for (const d of list) {
    if (d.state === "done" && !canonDlSeen[d.handle]) {
      canonDlSeen[d.handle] = true;
      const idx = canonItems.findIndex(i => i.handle === d.handle);
      if (idx >= 0) {
        canonItems[idx].local = d.name;
        const card = $(`#canonGallery .card[data-h="${d.handle}"]`);
        if (card) card.replaceWith(canonCard(canonItems[idx], idx));
        if (!$("#canonView").hidden && canonIdx === idx) canonOpen(idx);
      }
    }
  }
}
