/*
 * android-ui.js — Android-only presentation layer for the reused Chinai3 UI.
 *
 * What it does:
 *  1. Every N tool calls are folded into one collapsible row (N is configurable),
 *     so a long run does not bury the conversation in one-line-per-call noise.
 *  2. When a turn finishes, the whole thing collapses into a single row.
 *  3. A live status line above the composer says what is happening right now.
 *  4. The paperclip gets a two-item menu (拍照 / 选择文件).
 *  5. Menu toggles for 深度思考 / 操作过程.
 *  6. If a turn dies on a retryable error, "继续" is sent automatically.
 *
 * A separate file rather than a patch to app.js so the desktop UI stays the
 * untouched source of truth. Everything is additive.
 *
 * The script is driven by a MutationObserver, so every DOM write here MUST be
 * idempotent — writing a value that is already there re-triggers the observer
 * and can starve the event loop. Class changes go through setClass().
 */
(function () {
  "use strict";

  var PATH_STEPS = 4;   // recent navigational steps shown in the status line
  var MAX_AUTO = 2;     // automatic "继续" attempts per turn

  /** 展开操作过程: start every folded row open instead of collapsed. */
  var expandSteps = false;




  // ---------------------------------------------------------------- helpers

  function fmtSec(ms) {
    if (!ms || ms < 0) return "";
    if (ms < 10000) return (ms / 1000).toFixed(1) + "s";
    if (ms < 60000) return Math.round(ms / 1000) + "s";
    var m = Math.floor(ms / 60000);
    var s = Math.round((ms % 60000) / 1000);
    return m + "m" + (s ? " " + s + "s" : "");
  }

  function clip(s, n) {
    s = String(s == null ? "" : s).replace(/\s+/g, " ").trim();
    return s.length > n ? s.slice(0, n - 1) + "…" : s;
  }

  function arg(seg, key) {
    var i = seg && seg.input;
    if (!i || typeof i !== "object") return "";
    var v = i[key];
    return v == null ? "" : String(v);
  }

  /**
   * Toggles a class only when it actually changes.
   *
   * Not cosmetic: the MutationObserver below would otherwise fire on this
   * script's own writes, which re-runs scan(), which writes again — a
   * self-feeding loop that starves the event loop.
   */
  function setClass(node, name, on) {
    if (!node || !node.classList) return;
    if (on) {
      if (!node.classList.contains(name)) node.classList.add(name);
    } else if (node.classList.contains(name)) {
      node.classList.remove(name);
    }
  }

  /** A single tool call, described in the user's terms. */
  function describe(seg) {
    var t = String((seg && seg.tool) || "");
    switch (t) {
      case "launchApp": return "打开「" + clip(arg(seg, "app") || arg(seg, "pkg"), 16) + "」";
      case "tapText": return "点击「" + clip(arg(seg, "text"), 16) + "」";
      case "tap": return "点击 (" + arg(seg, "x") + "," + arg(seg, "y") + ")";
      case "typeText": return "输入「" + clip(arg(seg, "text"), 16) + "」";
      case "swipe": return "滑动";
      case "scroll": return "滚动" + (arg(seg, "direction") ? " " + arg(seg, "direction") : "");
      case "longPress": return "长按";
      case "press": return "按键 " + arg(seg, "key");
      case "readScreen": return "读屏";
      case "look": return "截屏";
      case "wait": return "等待";
      case "openUrl": return "打开网页";
      case "webSearch": return "搜索「" + clip(arg(seg, "query"), 16) + "」";
      case "fetchUrl": return "抓取网页";
      case "remember": return "记住一条";
      case "forget": return "忘记一条";
      case "readFile": case "writeFile": case "appendFile":
        return "读写 " + clip(arg(seg, "path"), 20);
      case "listDir": case "mkdir": case "deleteFile": case "renameFile": case "copyFile":
        return "整理文件";
      default: return t || "操作";
    }
  }

  /** Only steps that say WHERE the agent went; used for the status path. */
  function navStep(seg) {
    var t = String((seg && seg.tool) || "");
    if (t === "launchApp") return clip(arg(seg, "app") || arg(seg, "pkg"), 12);
    if (t === "tapText") return clip(arg(seg, "text"), 12);
    if (t === "typeText") return "“" + clip(arg(seg, "text"), 12) + "”";
    if (t === "press") return clip(arg(seg, "key"), 8);
    if (t === "openUrl") return clip(arg(seg, "url").replace(/^https?:\/\//, ""), 16);
    if (t === "webSearch") return "搜索:" + clip(arg(seg, "query"), 14);
    return "";
  }

  function stepish(n) {
    return !!n && !!n.classList && (
      n.classList.contains("step") ||
      n.classList.contains("fold") ||
      n.classList.contains("turn-log")
    );
  }

  /** The rotating chevron that marks a collapsible row. */
  function marker() {
    var s = document.createElement("span");
    s.className = "fold-ic";
    s.innerHTML = '<svg class="icon"><use href="#i-chevron"/></svg>';
    return s;
  }

  /**
   * Wall-clock stamp for a segment, recorded the first time we see it.
   *
   * Written onto the segment object, which app.js keeps by reference inside
   * `messages` — so the stamp is saved with history and durations are just as
   * accurate after a reload as they were live.
   */
  function stamp(seg) {
    if (!seg || typeof seg !== "object") return;
    if (!seg.at) seg.at = Date.now();
  }

  function groupMs(segs) {
    if (!segs.length) return 0;
    var sum = segs.reduce(function (a, s) { return a + ((s && s.ms) || 0); }, 0);

    // Wall clock spans the model's thinking time between calls, which is most of
    // what the user actually waited for. It is only meaningful when the stamps
    // were recorded as the nodes ARRIVED — a conversation loaded from history
    // gets stamped all at once, which would read as ~0 elapsed. So take the
    // larger of the two: the tool-time sum is always true, and the observed span
    // wins only when it is genuinely bigger.
    var first = segs[0];
    var last = segs[segs.length - 1];
    var wall = 0;
    if (first && last && first.at && last.at && last.at > first.at) {
      wall = (last.at - first.at) + (first.ms || 0);
    }
    return Math.max(wall, sum);
  }

  /**
   * Map each direct child of `.body` back to its segment.
   *
   * Cannot be a plain index lookup: folding MOVES nodes out of `.body` into a
   * wrapper, so indices drift. Wrappers therefore record how many segments they
   * swallowed, and the walk advances past them.
   */
  function assignSegs(msgEl) {
    var body = msgEl.querySelector(".body");
    var segs = msgEl._segs || [];
    var map = new Map();
    if (!body) return map;
    var si = 0;
    Array.prototype.forEach.call(body.children, function (child) {
      if (child.classList && (child.classList.contains("fold") ||
                              child.classList.contains("turn-log"))) {
        si += child._segCount || 0;
        return;
      }
      // The usage chip is appended after the segments and is not one of them.
      if (child.classList && child.classList.contains("usage")) return;
      // 等模型的占位和提示行也不是工具/思考步骤；跳过它们，但不要让后面的
      // 段整体错位（不增加 si）。
      if (child.classList && (child.classList.contains("phase-box") ||
                              child.classList.contains("notice"))) return;
      if (si < segs.length) map.set(child, segs[si]);
      si++;
    });
    return map;
  }

  // ----------------------------------------------------------- folding

  function unwrap(el) {
    var p = el.parentNode;
    if (!p) return;
    // MUST be the wrapper's OWN container. querySelector searches descendants,
    // and a .turn-log contains .fold elements each with a .fold-body — it would
    // grab a nested one, move someone else's children, then delete the wrapper.
    var container = null;
    for (var i = 0; i < el.children.length; i++) {
      var c = el.children[i];
      if (c.classList && (c.classList.contains("fold-body") ||
                          c.classList.contains("turn-log-body"))) {
        container = c;
        break;
      }
    }
    if (container) {
      while (container.firstChild) p.insertBefore(container.firstChild, el);
    }
    p.removeChild(el);
  }

  function unwrapAll(msgEl) {
    var body = msgEl.querySelector(".body");
    if (!body) return;
    ["turn-log", "fold"].forEach(function (cls) {
      Array.prototype.slice.call(body.querySelectorAll("." + cls))
        .forEach(function (el) { if (el.parentNode) unwrap(el); });
    });
  }

  /** Segments behind a set of nodes, de-duplicated, for totals. */
  function segsOf(nodes) {
    var out = [];
    nodes.forEach(function (n) {
      if (n._seg) { out.push(n._seg); return; }
      Array.prototype.slice.call(n.querySelectorAll(".step")).forEach(function (s) {
        if (s._seg) out.push(s._seg);
      });
    });
    return out;
  }

  /** Wraps an explicit list of nodes into one collapsible row. */
  function foldNodes(body, nodes, className, segs, labelText, bodyClass) {
    var anchor = nodes[0];
    var det = document.createElement("details");
    det.className = className;
    det._segCount = segs.length;
    // 「完成后折叠」生成的 turn-log 必须始终收起：否则用户把「思考/操作过程」
    // 设为展开后，autoCollapse 只是在外面套了一层默认展开的壳，看起来完全没折叠。
    if (expandSteps && className !== "turn-log") det.open = true;

    var sum = document.createElement("summary");
    sum.appendChild(marker());
    var lab = document.createElement("span");
    lab.className = "fold-label";
    lab.textContent = labelText;
    var meta = document.createElement("span");
    meta.className = "fold-meta";
    // segs.length 是时间线段数（think + tool + text），不是模型步数/工具数。
    var toolCount = 0;
    var thinkCount = 0;
    segs.forEach(function (s) {
      if (!s) return;
      if (s.type === "tool") toolCount++;
      else if (s.type === "think") thinkCount++;
    });
    var stats = [];
    if (toolCount) stats.push(toolCount + " 次工具");
    if (thinkCount) stats.push(thinkCount + " 段思考");
    if (!stats.length) stats.push(segs.length + " 段");
    meta.textContent = stats.join(" · ") + " · " + (fmtSec(groupMs(segs)) || "0s");
    sum.appendChild(lab);
    sum.appendChild(meta);
    det.appendChild(sum);

    var wrap = document.createElement("div");
    wrap.className = bodyClass;
    det.appendChild(wrap);

    body.insertBefore(det, anchor);
    nodes.forEach(function (n) { wrap.appendChild(n); });
    return det;
  }

  /**
   * 完成后折叠: {first step … last tool call} becomes one row.
   *
   * Any N-step chunks are unwrapped first, so a finished turn is exactly ONE
   * row holding the flat log — nesting "everything" inside "every 5" would just
   * add a level to click through.
   */
  function collapseTurn(msgEl, body) {
    Array.prototype.slice.call(body.querySelectorAll(".fold"))
      .forEach(function (el) { if (el.parentNode) unwrap(el); });
    if (body.querySelector(".turn-log")) return;

    var kids = Array.prototype.slice.call(body.children);
    var idx = [];
    kids.forEach(function (n, i) { if (stepish(n)) idx.push(i); });
    if (!idx.length) return;
    // 单步也折叠，但只在这个回合还有正文时这样做；只剩一个错误步骤时保持可见。
    var hasText = kids.some(function (n) {
      return n.classList && n.classList.contains("seg-text") && (n.textContent || "").trim();
    });
    if (idx.length < 2 && !hasText) return;

    var range = kids.slice(idx[0], idx[idx.length - 1] + 1);
    var segs = segsOf(range);
    if (!segs.length) return;
    if (segs.length < 2 && !hasText) return;
    foldNodes(body, range, "turn-log", segs, "操作过程", "turn-log-body");
  }

  function enhance(msgEl) {
    if (!msgEl || !msgEl._segs) return;
    var body = msgEl.querySelector(".body");
    if (!body) return;

    // Toggling a mode has to reshape what is ALREADY on screen, not only what
    // arrives next — so unwrap everything and rebuild under the new rules.
    var key = structureKey();
    if (msgEl._structure !== key) {
      unwrapAll(msgEl);
      msgEl._structure = key;
    }

    var map = assignSegs(msgEl);
    map.forEach(function (seg, node) {
      if (!node._seg) node._seg = seg;
      stamp(seg);
    });

    // 保留「完成后折叠」：一轮结束后把步骤收成一行，但不做每 N 步分组。
    if (!busy()) collapseTurn(msgEl, body);
  }

  function structureKey() {
    return "c1";
  }

  // ------------------------------------------------------------ status line

  var statusEl = null;
  var turnStart = 0;
  var lastPath = "";

  function ensureStatus() {
    if (statusEl && statusEl.isConnected) return statusEl;
    var footer = document.getElementById("inputBar");
    if (!footer) return null;
    statusEl = document.createElement("div");
    statusEl.id = "androidStatus";
    statusEl.className = "android-status hidden";
    statusEl.innerHTML =
      '<span class="dot"></span><span class="s-path">就绪</span>' +
      '<span class="s-time"></span>';
    footer.insertBefore(statusEl, footer.firstChild);
    return statusEl;
  }

  function busy() {
    // 只看「当前对话」是否在跑。别的对话在后台运行时，新对话不应显示
    // “正在操作 / 已耗时”，否则会让人误以为这个新对话卡住了。
    if (typeof window.AaimCurrentRun === "function") {
      try { return !!window.AaimCurrentRun(); } catch (e) { }
    }
    var stop = document.getElementById("stopBtn");
    return !!stop && !stop.classList.contains("hidden");
  }

  function currentPath() {
    var list = document.getElementById("msgList");
    if (!list) return "";
    var msgs = list.querySelectorAll(".msg.assistant");
    for (var i = msgs.length - 1; i >= 0; i--) {
      var segs = msgs[i]._segs;
      if (!segs || !segs.length) continue;
      var tools = segs.filter(function (s) { return s && s.type === "tool"; });
      var steps = tools.map(navStep).filter(Boolean);
      if (steps.length) return steps.slice(-PATH_STEPS).join(" → ");
      if (tools.length) return describe(tools[tools.length - 1]);
      return "";
    }
    return "";
  }

  function refreshStatus() {
    var el = ensureStatus();
    if (!el) return;
    var run = (typeof window.AaimCurrentRun === "function") ? window.AaimCurrentRun() : null;
    if (run) sawBusy = true;
    if (!run) {
      setClass(el, "hidden", true);
      turnStart = 0;
      lastPath = "";
      return;
    }
    var startedAt = (run && run.startedAt) ? run.startedAt : (turnStart || Date.now());
    turnStart = startedAt;
    var path = currentPath();
    if (path) lastPath = path;
    setClass(el, "hidden", false);
    el.querySelector(".s-path").textContent =
      lastPath ? "正在操作：" + lastPath : "正在思考…";
    el.querySelector(".s-time").textContent =
      "（已耗时 " + Math.round((Date.now() - startedAt) / 1000) + "s）";
  }

  // ---------------------------------------------------------- auto-continue

  /*
   * When a turn dies on an execution error, the user's next move is almost
   * always to type "继续". Do it for them — but only for errors a retry can
   * plausibly fix, and never more than MAX_AUTO times.
   */
  var autoCount = 0;
  var autoSending = false;

  /** Errors where "继续" is pointless — the user has to change something first. */
  var FATAL = [
    "配置未完成", "未配置 API Key", "模型尚未配置", "API Key", "Unauthorized",
    "401", "403",
    "未获得屏幕录制权限", "手势服务未启用", "无权", "权限",
    "消息序列不合法",
    "未找到应用", "没有找到",
  ];

  function isFatal(raw) {
    for (var i = 0; i < FATAL.length; i++) {
      if (raw.indexOf(FATAL[i]) >= 0) return true;
    }
    return false;
  }

  /*
   * Whether the turn failed is a FACT the server reports (/api/turn/state), not
   * something read out of the answer text.
   *
   * It used to grep the assistant's prose for "出错". That meant a perfectly
   * normal answer like "如果题目出错了，那么我教你" was taken for a crash and the
   * app auto-sent 「继续」 — retrying a turn that had already succeeded. Model
   * prose cannot be evidence about the runtime.
   */
  var lastTurnSeq = 0;
  var autoCheckBusy = false;
  var autoCheckAt = 0;
  /*
   * Only a turn this page actually watched run can be auto-retried. Without
   * this, opening the app after an earlier failure would immediately resend
   * 「继续」 for something the user has long moved on from.
   */
  var sawBusy = false;

  function maybeAutoContinue() {
    if (busy()) return;
    if (typeof fetch !== "function") return;
    // scan() fires on every DOM mutation; a localhost GET per mutation would be
    // wasteful, and nothing changes faster than 1s anyway.
    var now = Date.now();
    if (autoCheckBusy || now - autoCheckAt < 900) return;
    autoCheckAt = now;
    autoCheckBusy = true;

    fetch("/api/turn/state").then(function (r) { return r.json(); }).then(function (d) {
      autoCheckBusy = false;
      if (!d || typeof d.seq !== "number") return;
      if (d.seq <= lastTurnSeq) return;
      lastTurnSeq = d.seq;

      if (!d.failed) { autoCount = 0; sawBusy = false; return; }
      if (!sawBusy) return;   // stale failure from before this page load
      sawBusy = false;

      var err = d.error || "";
      if (isFatal(err)) {
        notice("执行失败，且需要你先处理：" + err.slice(0, 60), 8000);
        return;
      }
      if (autoCount >= MAX_AUTO) {
        notice("已连续自动重试 " + MAX_AUTO + " 次，仍失败，请手动处理", 6000);
        return;
      }

      var input = document.getElementById("input");
      var send = document.getElementById("sendBtn");
      if (!input || !send) return;

      autoCount++;
      autoSending = true;
      input.value = "继续";
      // Let app.js see the value before the click handler reads it.
      setTimeout(function () {
        try { send.click(); } finally { autoSending = false; }
      }, 0);
      notice("执行失败，已自动发送「继续」（" + autoCount + "/" + MAX_AUTO + "）", 6000);
    }).catch(function () {
      autoCheckBusy = false;
    });
  }

  /** Transient banner in the status row. */
  var noticeTimer = 0;
  function notice(text, ms) {
    var el = ensureStatus();
    if (!el) return;
    setClass(el, "hidden", false);
    el.querySelector(".s-path").textContent = text;
    el.querySelector(".s-time").textContent = "";
    clearTimeout(noticeTimer);
    noticeTimer = setTimeout(function () {
      if (!busy()) setClass(el, "hidden", true);
    }, ms || 4000);
  }

  /** A manual send starts a fresh auto-continue budget. */
  function watchSend() {
    var send = document.getElementById("sendBtn");
    if (!send || send._androidWatched) return;
    send._androidWatched = true;
    send.addEventListener("click", function () {
      if (!autoSending) { autoCount = 0; }
    }, true);
  }

  // ------------------------------------------------------------- attach menu

  /*
   * The paperclip used to jump straight into the file picker. Photography is a
   * first-class way to ask about something, so it gets a two-item menu.
   */
  function initAttachMenu() {
    var btn = document.getElementById("attachBtn");
    if (!btn || btn._androidMenu) return;
    // app.js bound pickFiles() to this node; cloning drops that listener without
    // touching app.js, and app.js keeps no other reference to the element.
    var clone = btn.cloneNode(true);
    btn.parentNode.replaceChild(clone, btn);
    clone._androidMenu = true;
    clone.addEventListener("click", function (e) {
      e.stopPropagation();
      showAttachMenu(clone);
    });
  }

  function closeAttachMenu() {
    var old = document.getElementById("androidAttachMenu");
    if (old) old.remove();
  }

  function showAttachMenu(btn) {
    closeAttachMenu();
    var m = document.createElement("div");
    m.id = "androidAttachMenu";
    m.className = "android-attach-menu";
    m.innerHTML =
      '<button data-act="camera"><svg class="icon"><use href="#i-camera"/></svg>拍照</button>' +
      '<button data-act="file"><svg class="icon"><use href="#i-clip"/></svg>选择文件</button>';
    document.body.appendChild(m);

    var r = btn.getBoundingClientRect();
    var h = m.offsetHeight || 84;
    m.style.left = Math.max(8, Math.min(r.left - 120, window.innerWidth - m.offsetWidth - 8)) + "px";
    m.style.top = Math.max(8, r.top - h - 8) + "px";

    m.addEventListener("click", function (ev) {
      var b = ev.target && ev.target.closest ? ev.target.closest("button[data-act]") : null;
      if (!b) return;
      ev.stopPropagation();
      var act = b.getAttribute("data-act");
      closeAttachMenu();
      if (act === "camera") takePhoto();
      else if (typeof pickFiles === "function") pickFiles();
    });

    setTimeout(function () {
      document.addEventListener("click", closeAttachMenu, { once: true, capture: true });
    }, 0);
  }

  function takePhoto() {
    try {
      if (window.ChinAI3 && typeof ChinAI3.pickCamera === "function") {
        ChinAI3.pickCamera();
      } else {
        toast("拍照只在手机 App 里可用，浏览器里请用「选择文件」");
      }
    } catch (e) {
      toast("无法调用相机");
    }
  }

  /*
   * Called back from the native side once the photo is saved. app.js keeps
   * `attachedFiles` as a top-level `let` and `renderFileChips` as a top-level
   * function, both reachable from here — so the photo joins the attachment list
   * exactly like an uploaded file, and /api/chat sends it as a real image.
   */
  window.ChinAI3OnPhoto = function (name, path) {
    try {
      if (typeof attachedFiles === "undefined") return;
      attachedFiles.push({ name: name, path: path });
      if (typeof renderFileChips === "function") renderFileChips();
      if (typeof openImagePreview === "function") openImagePreview(path, name);
      else if (typeof toast === "function") toast("已拍照，随下条消息一起发送");
    } catch (e) {
      if (typeof toast === "function") toast("照片已保存，但附加失败");
    }
  };

  // ------------------------------------------------------------- menu items

  /** fetch is absent in some embedded contexts and throws synchronously. */
  function postConfig(body) {
    try {
      if (typeof fetch !== "function") return;
      fetch("/api/config", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body),
      }).catch(function () {});
    } catch (e) { /* config persistence is best-effort */ }
  }

  function getConfig() {
    try {
      if (typeof fetch !== "function") return Promise.resolve(null);
      return fetch("/api/config").then(function (r) { return r.json(); });
    } catch (e) {
      return Promise.resolve(null);
    }
  }

  /** Drop every message's cached structure so the next scan rebuilds it. */
  function rebuildAll() {
    var list = document.getElementById("msgList");
    if (!list) return;
    Array.prototype.forEach.call(list.querySelectorAll(".msg.assistant"), function (m) {
      m._structure = null;
    });
    scan();
  }

  /** Adds a persisted on/off item to the ⋯ menu. */
  function addMenuToggle(id, icon, labelFor, titleFor, configKey, initial, onChange, reshape) {
    var menu = document.getElementById("moreDynGroup") || document.getElementById("moreMenu");
    if (!menu || document.getElementById(id)) return;
    var btn = document.createElement("button");
    btn.className = "more-item";
    btn.id = id;
    btn.setAttribute("role", "menuitem");
    var lab = document.createElement("span");
    btn.innerHTML = '<svg class="icon"><use href="#' + icon + '"/></svg>';
    btn.appendChild(lab);
    menu.appendChild(btn);

    var on = !!initial;
    function render() {
      lab.textContent = labelFor(on);
      btn.title = titleFor(on);
    }
    render();

    btn.addEventListener("click", function (e) {
      e.stopPropagation();
      on = !on;
      render();
      postConfig((function () { var o = {}; o[configKey] = on; return o; })());
      if (typeof onChange === "function") onChange(on);
      if (reshape) rebuildAll();
      if (typeof toast === "function") toast(titleFor(on));
    });

    getConfig().then(function (d) {
      if (d && typeof d[configKey] === "boolean") {
        on = d[configKey];
        render();
        if (typeof onChange === "function") onChange(on);
        if (reshape) rebuildAll();
      }
    }).catch(function () {});
  }

  /** Adds a persisted value-cycling item to the ⋯ menu. */
  function addMenuCycle(id, icon, values, labelFor, titleFor, configKey, initial, onChange, resolveInitial) {
    var menu = document.getElementById("moreDynGroup") || document.getElementById("moreMenu");
    if (!menu || document.getElementById(id)) return;
    var btn = document.createElement("button");
    btn.className = "more-item";
    btn.id = id;
    btn.setAttribute("role", "menuitem");
    var lab = document.createElement("span");
    btn.innerHTML = '<svg class="icon"><use href="#' + icon + '"/></svg>';
    btn.appendChild(lab);
    menu.appendChild(btn);

    var idx = Math.max(0, values.indexOf(initial));
    function render() {
      lab.textContent = labelFor(values[idx]);
      btn.title = titleFor(values[idx]);
    }
    render();

    btn.addEventListener("click", function (e) {
      e.stopPropagation();
      idx = (idx + 1) % values.length;
      render();
      var o = {}; o[configKey] = values[idx];
      postConfig(o);
      if (typeof onChange === "function") onChange(values[idx]);
      rebuildAll();
      if (typeof toast === "function") toast(titleFor(values[idx]));
    });

    getConfig().then(function (d) {
      var cur = d ? d[configKey] : null;
      if ((cur === undefined || cur === null) && typeof resolveInitial === "function") {
        cur = resolveInitial(d || {});
      }
      if (cur !== undefined && cur !== null) {
        var at = values.indexOf(cur);
        if (at >= 0) {
          idx = at;
          render();
          if (typeof onChange === "function") onChange(values[idx]);
          rebuildAll();
        }
      }
    }).catch(function () {});
  }

  /*
   * 思考强度 needs two things to be true before the user sees anything: the
   * server must ask the model to reason AND return that reasoning, and
   * AgentRuntime emits it as aim_think, which the reused UI renders as a 思考
   * box. The four levels map 1:1 to the `reasoning_effort` values the desktop
   * build uses; the old boolean is still read as a migration fallback.
   */
  function initDeepThink() {
    var label = { off: "关", low: "低", medium: "中", high: "高" };
    var desc = {
      off: "不做额外推理，回答最快（思考过程也不显示）",
      low: "少量推理，适合日常问答，通常几秒",
      medium: "中等推理，速度和质量的折中",
      high: "深度推理，复杂任务用；简单问题也可能想几十秒",
    };
    addMenuCycle(
      "androidDeepThink",
      "i-sparkle",
      // 从高往下降：点一下就是“降一档”，不用先绕过关/低。
      ["high", "medium", "low", "off"],
      function (v) { return "思考强度：" + (label[v] || v); },
      function (v) { return desc[v] || ""; },
      "think_level",
      "off",
      null,
      function (d) { return d.think_level || (d.deep_think ? "high" : "off"); },
    );
  }

  /**
   * 「思考与操作过程」的默认展开状态。
   *
   * 同一个开关管两件事：思考块（.think-box）和操作过程行（.turn-log / .fold）。
   * 以前只对后者生效，思考块在 app.js 里写死 `d.open = !s.ms`，所以用户把这里
   * 切成「折叠」，思考过程照样展开 —— 这就是「默认展开关不掉」。
   */
  function initExpandSteps() {
    addMenuToggle(
      "androidExpandSteps",
      "i-layers",
      function (on) { return "思考与操作过程：" + (on ? "展开" : "折叠"); },
      function (on) {
        return on
          ? "已展开：思考文字和每一步默认都能看到"
          : "已折叠：只留标题，点一下才展开";
      },
      "expand_steps",
      false,
      function (on) {
        expandSteps = on;
        // 同步给 app.js 的 config：思考块是它渲染的，它读的就是这个字段。
        // 不写回去的话，要等下次 /api/config 才会生效。
        if (typeof config !== "undefined" && config) config.expand_steps = on;
      },
      true,
    );
  }

  /** 工具调用（命令 + 输出）的默认展开状态。 */
  function initExpandTools() {
    addMenuToggle(
      "androidExpandTools",
      "i-pen",
      function (on) { return "工具调用：" + (on ? "展开" : "折叠"); },
      function (on) {
        return on
          ? "已展开：每条命令和输出直接显示"
          : "已折叠：只占一行，点一下看命令和输出";
      },
      "expand_tools",
      false,
      function (on) {
        if (typeof config !== "undefined" && config) config.expand_tools = on;
      },
      true,
    );
  }

  // -------------------------------------------------------------- observers


  /* ================= 收藏按钮的 fkey 同步（Android 修正） ================= */

  /*
   * app.js 只在 msgEl() 创建消息时算一次 fkey：favKey(role, content)。
   *
   * 但助手消息是**先建空元素再流式填内容**的（addMsg("assistant","") →
   * updateMsg/setSegs 只改 dataset.raw），fkey 从来没跟着更新。所以每一条助手
   * 消息的 fkey 都是 favKey("assistant","") ——**完全相同**。
   *
   * 结果：收藏其中一条，favSet 里那个 key 会命中所有助手消息的收藏按钮，
   * 于是所有对话框的星标一起点亮。这里在每次扫描时把 fkey 重新对齐到当前正文。
   *
   * 注：桌面版 app.js 也有同样的问题（updateMsg/setSegs 不改 dataset.fkey），
   * 这里放在 Android 展示层修，是为了让 web-src 保持"上游原样、可随时同步"。
   */
  function syncFavKey(msg) {
    if (typeof favKey !== "function") return;
    var role = msg.dataset.role || "";
    var raw = msg.dataset.raw || "";
    var key = favKey(role, raw);
    if (!key) return;
    // 只写属性，不写 childList —— MutationObserver 不监听 attributes，
    // 所以这里不会自激。
    if (msg.dataset.fkey !== key) msg.dataset.fkey = key;
    var b = msg.querySelector(".act-btn.fav");
    if (!b) return;
    if (typeof favSet === "undefined") return;
    var on = favSet.has(key);
    setClass(b, "on", on);
    b.title = on ? "已收藏" : "收藏";
  }


  /* ================= 手机手感：复制代码 / 选中文字 ================= */

  /**
   * 每个代码块右上角一个「复制」。
   *
   * 桌面版靠拖选+右键；手机上长按选中一段代码再复制很笨拙，而整条回答的复制
   * 按钮会把解释文字一起复制走。所以给每个 <pre> 单独一个按钮。
   */
  function decorateCodeBlocks() {
    var list = document.getElementById("msgList");
    if (!list) return;
    Array.prototype.forEach.call(list.querySelectorAll(".msg .body pre"), function (pre) {
      if (pre.dataset.copyBtn === "1") return;
      pre.dataset.copyBtn = "1";
      var btn = document.createElement("button");
      btn.type = "button";
      btn.className = "code-copy";
      btn.textContent = "复制";
      btn.addEventListener("click", function (e) {
        e.stopPropagation();
        var code = pre.querySelector("code");
        var text = code ? code.textContent : pre.textContent;
        copyPlain(text || "");
      });
      pre.appendChild(btn);
    });
  }

  function copyPlain(text) {
    if (!text) return;
    if (typeof copyText === "function") {
      try { copyText(text); return; } catch (e) { /* 退回后端剪贴板 */ }
    }
    try {
      fetch("/api/clipboard/set", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ text: text }),
      }).then(function () {
        if (typeof toast === "function") toast("已复制");
      }).catch(function () {});
    } catch (e) { /* 复制失败不该打断阅读 */ }
  }

  /**
   * 让长按能选中文字。
   *
   * app.js 在 document 冒泡阶段对 contextmenu 一律 preventDefault（桌面版为了
   * 屏蔽右键菜单）。在 WebView 里，长按正是选中文字/弹出复制菜单的入口，被拦掉
   * 之后就「长按没反应」。这里在捕获阶段截住消息正文上的 contextmenu，
   * 让它根本到不了 app.js 的那个监听器。
   */
  function initTextSelection() {
    if (document._androidSelection) return;
    document._androidSelection = true;
    document.addEventListener("contextmenu", function (e) {
      var t = e.target;
      if (t && t.closest && t.closest(".msg .body")) {
        e.stopPropagation();   // 不 preventDefault：把默认行为留还给 WebView
      }
    }, true);
  }


  /* ================= 手机手感 2：Enter 换行 / 空白不关闭 / 侧栏滑动 ================= */

  /**
   * Enter 换行，只有发送按钮才发送。
   *
   * app.js 的输入框监听是桌面习惯：Enter 直接发送。手机软键盘上按 Enter 多数
   * 时候只是想换行，结果半句话就发了出去。这里在**捕获阶段**（document）截住，
   * 让事件到不了 app.js 的处理器，同时**不 preventDefault**，浏览器照常插入换行。
   * Ctrl/⌘+Enter 仍然发送，留一个快捷方式。
   */
  function initEnterNewline() {
    if (document._androidEnter) return;
    document._androidEnter = true;
    document.addEventListener("keydown", function (e) {
      if (e.key !== "Enter") return;
      var t = e.target;
      if (!t || t.id !== "input") return;
      if (e.isComposing) return;             // 输入法正在选词，Enter 是"确认候选"
      if (e.ctrlKey || e.metaKey) return;    // Ctrl+Enter = 发送
      e.stopPropagation();
    }, true);
  }

  /**
   * 点空白不关闭弹层。
   *
   * 桌面版把「点背景关闭」当便利，手机上却很容易在滚动/点按时误触，
   * 尤其是模型/API 面板这种填了一半的表单。捕获阶段拦掉背景点击，
   * 弹层只能用它自己的 × / 完成 / 取消 关闭。
   */
  /**
   * 子页面层级：后打开的那个必须压在最上面。
   *
   * 上游把每个浮层都排在 DOM 里，靠文档顺序决定谁盖谁：设置排在收藏前面，
   * 所以「设置开着时点我的收藏」收藏会被设置盖住（手机上两层都是整屏，
   * 盖住就等于完全看不见）。DOM 顺序表达不了「我刚点了哪个」，
   * 所以这里在每次打开时给它一个递增的 z-index。
   *
   * 只包全局的 openModal/closeModal：app.js 是普通 script，内部调用
   * `openModal(...)` 会解析到这里的 window.openModal，所以不用改上游源码。
   */
  function initModalStacking() {
    if (window._androidModalStack) return;
    window._androidModalStack = true;

    var base = 100;          // 与 .modal-back/.modal-mask 的 CSS z-index 对齐
    var top = base;

    var origOpen = window.openModal;
    if (typeof origOpen !== "function") return;

    window.openModal = function (id) {
      var r = origOpen.apply(this, arguments);
      var m = document.getElementById(id);
      if (m) {
        top += 2;
        m.style.zIndex = String(top);
      }
      return r;
    };

    var origClose = window.closeModal;
    if (typeof origClose === "function") {
      window.closeModal = function (id) {
        var r = origClose.apply(this, arguments);
        var m = document.getElementById(id);
        // 关掉的页面回到基础层级，否则反复开关会把 z-index 一路堆上去。
        if (m) m.style.zIndex = "";
        if (!document.querySelector(".modal-back.open, .modal-mask.open")) {
          top = base;
        }
        return r;
      };
    }
  }

  function initModalBackdropGuard() {
    if (document._androidBackdrop) return;
    document._androidBackdrop = true;
    document.addEventListener("click", function (e) {
      var t = e.target;
      if (!t || !t.classList) return;
      if (t.classList.contains("modal-back") || t.classList.contains("modal-mask")) {
        e.stopPropagation();
      }
    }, true);
  }

  /**
   * 返回键：先关最上面那一层，再退出。
   *
   * 原来按下返回会直接退出应用（单页应用 history 是空的，`web.canGoBack()` 永远
   * false）。手机上打开设置/收藏/记忆后，第一反应就是按返回关掉它，结果整个
   * 应用退了 —— 这就是「返回键不行」。
   *
   * 这里把"最上层可关的东西"排成优先级：临时菜单 → 弹层（后开的在上）→ 侧栏抽屉。
   * `window.AaimBack()` 返回 true 表示这次返回被吃掉了，原生侧据此决定是否退出。
   */
  function initBackHandler() {
    if (window._aaimBackHandler) return;
    window._aaimBackHandler = true;

    /** 当前最上层、可以被返回键关掉的东西。 */
    function topDismissable() {
      // 附件菜单：动态插进 body，点外面才关
      var attach = document.querySelector(".android-attach-menu");
      if (attach) return { kind: "attach", el: attach };

      // 顶栏下拉 / 历史项里的「更多」
      var menu = document.querySelector(".more-menu:not(.hidden), .h-more-menu:not(.hidden)");
      if (menu) return { kind: "menu", el: menu };

      // 弹层：DOM 顺序里最后一个打开的就是视觉上最上面那层
      var modals = document.querySelectorAll(".modal-back.open, .modal-mask.open");
      if (modals.length) return { kind: "modal", el: modals[modals.length - 1] };

      // 侧栏：只有窄屏（抽屉模式）才盖在聊天区上，才该被返回键关掉。
      // 宽屏下侧栏是常驻的一栏，返回键去关它反而莫名其妙。
      if (window.matchMedia && window.matchMedia("(max-width: 900px)").matches) {
        var sb = document.getElementById("sidebar");
        // 新版桌面逻辑用 config.sidebar_open + .collapsed，不再用 .hidden。
        var sideOpen = (typeof config !== "undefined")
          ? !!config.sidebar_open
          : (sb && !sb.classList.contains("hidden") && !sb.classList.contains("collapsed"));
        if (sb && sideOpen) return { kind: "sidebar", el: sb };
      }

      return null;
    }

    /** 原生调用：关掉最上面一层，返回是否处理了。 */
    window.AaimBack = function () {
      var t = topDismissable();
      if (!t) return false;
      try {
        if (t.kind === "attach") {
          t.el.remove();
        } else if (t.kind === "menu") {
          t.el.classList.add("hidden");
          var mb = document.getElementById("moreBtn");
          if (mb) mb.setAttribute("aria-expanded", "false");
        } else if (t.kind === "modal") {
          if (typeof closeModal === "function") closeModal(t.el.id);
          else t.el.classList.add("hidden");
        } else if (t.kind === "sidebar") {
          setSidebar(false);
        }
      } catch (e) {
        return false;
      }
      sync();
      return true;
    };

    /** 告诉原生「现在有没有东西可关」，免得返回键被白吞或误退出。 */
    function sync() {
      var has = !!topDismissable();
      if (has === window._aaimBackPending) return;
      window._aaimBackPending = has;
      try {
        if (window.ChinAI3 && ChinAI3.setBackConsumed) ChinAI3.setBackConsumed(has);
      } catch (e) { /* 桌面浏览器里没有这个桥 */ }
    }

    // 弹层/抽屉都靠 class 开关，观察 class 就够；rAF 合并避免每帧多次计算
    var pending = false;
    var mo = new MutationObserver(function () {
      if (pending) return;
      pending = true;
      (window.requestAnimationFrame || function (f) { setTimeout(f, 16); })(function () {
        pending = false;
        sync();
      });
    });
    mo.observe(document.body, {
      subtree: true,
      childList: true,
      attributes: true,
      attributeFilter: ["class", "style"],
    });

    sync();
    // 兜底：极少数弹层只改别的属性，这里定期对一次
    setInterval(sync, 800);
  }

  /**
   * 手机端抽屉的两个问题：
   *
   * 1. 打开后**没有关闭按钮**。顶栏那个 ☰ 的 z-index 是 20，抽屉是 90，
   *    抽屉一盖上来按钮就点不到了，只剩"从左往右滑"这一种关法。
   * 2. 遮罩是 `#layout::after` + `pointer-events:none`（纯装饰），点空白处
   *    也关不掉。
   *
   * 所以在抽屉顶部加一条"对话记录 + ✕"，并把遮罩换成真实元素（点击即关）。
   */
  function initSidebarClose() {
    if (document._androidSideClose) return;
    document._androidSideClose = true;

    var sb = document.getElementById("sidebar");
    if (!sb) return;

    if (!document.getElementById("androidSideHead")) {
      var head = document.createElement("div");
      head.id = "androidSideHead";
      head.className = "android-side-head";
      head.innerHTML =
        '<span class="t">对话记录</span>' +
        '<button type="button" class="x" id="androidSideClose" title="关闭" aria-label="关闭">' +
        '<svg class="icon"><use href="#i-x"/></svg></button>';
      sb.insertBefore(head, sb.firstChild);
      var btn = head.querySelector("#androidSideClose");
      if (btn) {
        btn.addEventListener("click", function (e) {
          e.stopPropagation();
          e.preventDefault();
          setSidebar(false);
        });
      }
    }

    var scrim = document.getElementById("androidScrim");
    if (!scrim) {
      scrim = document.createElement("div");
      scrim.id = "androidScrim";
      // 点抽屉右边的空白就收起来（原来点了没反应）
      scrim.addEventListener("click", function () { setSidebar(false); });
      // 放进 #layout：这样遮罩和抽屉在同一个层叠上下文里，
      // 抽屉(z90)在遮罩(z85)之上，又能一起盖住顶栏(z20)。
      (document.getElementById("layout") || document.body).appendChild(scrim);
    }

    function follow() {
      // 新版桌面 app.js 用 .collapsed（窄屏还有 .mobile-open），没有 .hidden。
      var open = (typeof config !== "undefined")
        ? !!config.sidebar_open
        : (!sb.classList.contains("hidden") && !sb.classList.contains("collapsed"));
      if (open) scrim.classList.add("on");
      else scrim.classList.remove("on");
    }
    // 点历史对话或「新对话」后自动收起抽屉（桌面 app.js 只在 ≤760 收起，
    // 而 Android 抽屉在 ≤900 就生效）。
    document.addEventListener("click", function (e) {
      if (window.innerWidth > 900) return;
      var t = e.target;
      if (!t || !t.closest) return;
      if (t.closest("#historyList .h-item") || t.closest("#newChatBtn")) {
        setTimeout(function () { setSidebar(false); }, 30);
      }
    }, true);
    // 抽屉开关都走 updateSidebar() 改 class，观察它即可
    var mo = new MutationObserver(follow);
    mo.observe(sb, { attributes: true, attributeFilter: ["class"] });
    follow();
  }

  /** 侧栏开合（存在 app.js 的 config 里，所以调它的函数而不是自己记状态）。 */
  function setSidebar(open) {
    if (typeof config === "undefined" || typeof updateSidebar !== "function") return;
    if (!!config.sidebar_open === !!open) return;
    config.sidebar_open = !!open;
    updateSidebar();
    if (typeof persistConfig === "function") persistConfig();
  }

  /**
   * 左边缘右滑打开侧栏，侧栏上左滑关闭。
   *
   * 起点：屏幕**左半边**任意位置都能起手（不是贴边 20dp）。
   * 贴边会被 Android 手势导航的「返回」抢走，所以从更里面开始；范围给大一点，
   * 手指不用精确找边缘。代码块是横向滚动区，起点落在 <pre> 里就不接管。
   * 只有横向位移明显大于纵向时才判定，避免和上下滚动打架。
   */
  function initSidebarSwipe() {
    if (document._androidSwipe) return;
    document._androidSwipe = true;
    var sx = 0, sy = 0, tracking = false, decided = false, openAtStart = false;

    document.addEventListener("touchstart", function (e) {
      if (!e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      var open = !!(typeof config !== "undefined" && config.sidebar_open);
      if (open) {
        var side = document.getElementById("sidebar");
        if (!side || !(e.target === side || (side.contains && side.contains(e.target)))) return;
      } else {
        var edge = Math.round((window.innerWidth || 400) * 0.5);
        if (t.clientX > edge) return;
        // 代码块自己横向滚动，别抢它的手势。
        if (e.target && e.target.closest && e.target.closest("pre")) return;
      }
      sx = t.clientX; sy = t.clientY;
      tracking = true; decided = false; openAtStart = open;
    }, { passive: true });

    document.addEventListener("touchmove", function (e) {
      if (!tracking || !e.touches || e.touches.length !== 1) return;
      var t = e.touches[0];
      var dx = t.clientX - sx, dy = t.clientY - sy;
      if (!decided) {
        if (Math.abs(dx) < 10 && Math.abs(dy) < 10) return;
        if (Math.abs(dy) > Math.abs(dx) * 1.2) { tracking = false; return; }  // 纵向=滚动
        decided = true;
      }
      if (!openAtStart && dx > 56) { tracking = false; setSidebar(true); }
      else if (openAtStart && dx < -56) { tracking = false; setSidebar(false); }
    }, { passive: true });

    var end = function () { tracking = false; };
    document.addEventListener("touchend", end, { passive: true });
    document.addEventListener("touchcancel", end, { passive: true });
  }


  /* ================= 悬浮窗消息同步（Android 专属） ================= */

  /*
   * 悬浮小窗和主界面是两个 WebView，各自维护自己的 transcript。主界面每次
   * 发完整历史给服务端，小窗只发一句——所以服务端存了一份共享转录，带 origin。
   *
   * 这里只回灌 origin === "mini" 的条目：主界面自己发的不需要重复插入。
   * 首次轮询只取基线（不插入），避免把上一次会话的旧消息倒进新对话。
   */
  var miniSeq = 0;
  var miniBaselineDone = false;
  var miniPolling = false;

  function syncMiniMessages() {
    if (miniPolling || typeof fetch !== "function") return;
    miniPolling = true;
    fetch("/api/live/transcript?since=" + miniSeq, { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        miniPolling = false;
        if (!d) return;
        if (!miniBaselineDone) {
          miniBaselineDone = true;
          miniSeq = d.last || 0;
          return;
        }
        var entries = d.entries || [];
        entries.forEach(function (e) {
          var seq = e && e.seq ? e.seq : 0;
          if (seq <= miniSeq) return;
          miniSeq = seq;
          if (e.origin !== "mini") return;   // 主界面自己发的不回灌
          try {
            var role = e.role === "user" ? "user" : "assistant";
            var text = e.content || "";
            if (!text) return;
            if (typeof addMessage === "function") addMessage(role, text);
            if (typeof messages !== "undefined") messages.push({ role: role, content: text });
          } catch (err) { /* 同步失败不该打断聊天 */ }
        });
      })
      .catch(function () { miniPolling = false; });
  }


  /* ================= 刷新后接回正在跑的回合 ================= */

  /*
   * 页面消费的是一次性的流式响应：刷新/重开 = 断开，正在输出的半截内容就没了，
   * 而且用户会以为 AI 也停了。
   *
   * 服务端把本轮的原始流留了一份（/api/turn/state 的 partial），这里在页面加载后：
   *  1. 先把服务端的共享转录整个铺回来（对话本身不该因刷新而消失）；
   *  2. 如果还有回合在跑，按 partial 重新渲染，并持续跟着刷新；
   *  3. 回合结束时收尾，把它并入 messages。
   */
  var restoreEl = null;
  var restoreSig = 0;
  var restoreDone = false;

  function restoreTranscript() {
    if (restoreDone) return;
    restoreDone = true;
    fetch("/api/live/transcript?since=0", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        var entries = (d && d.entries) || [];
        entries.forEach(function (e) {
          if (!e || !e.content) return;
          try {
            var role = e.role === "user" ? "user" : "assistant";
            addMessage(role, e.content);
            if (typeof messages !== "undefined") {
              messages.push({ role: role, content: e.content });
            }
          } catch (err) { /* 恢复失败不该阻止新对话 */ }
        });
      })
      .catch(function () {})
      .then(attachRunningTurn);
  }

  function attachRunningTurn() {
    // 自己正在发消息时，页面本来就有流，别插一脚。
    if (typeof generating !== "undefined" && generating) return;
    fetch("/api/turn/state", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        if (!d) return;
        var partial = d.partial || "";
        if (d.running) {
          // 页面不是这轮的发起来源，app.js 的 send() 从没跑过——发送/停止按钮
          // 还停在"空闲"状态，用户会找不到停止。这里手动切过去。
          setRunningChrome(true);
          if (partial) {
            try {
              if (!restoreEl) restoreEl = addMessage("assistant", "");
              if (typeof parseSegments === "function" && typeof renderStream === "function") {
                var p = parseSegments(partial);
                renderStream(restoreEl, p.segs, p.usage, false);
              } else if (restoreEl.querySelector(".body")) {
                restoreEl.querySelector(".body").textContent = partial;
              }
            } catch (e) { /* 渲染失败就保持原文 */ }
          }
        } else if (restoreEl) {
          // 回合结束了：收尾并记进 messages，后续追问才有上下文。
          try {
            var text = (restoreEl.dataset && restoreEl.dataset.raw) || "";
            if (!d.running && text && typeof messages !== "undefined") {
              messages.push({ role: "assistant", content: text });
            }
          } catch (e) { /* ignore */ }
          restoreEl = null;
          setRunningChrome(false);
        }
      })
      .catch(function () {});
  }

  /** 同步"发送/停止"两个按钮的状态（停止按钮在 app.js 里已经绑好了 /api/stop）。 */
  function setRunningChrome(running) {
    var sb = document.getElementById("sendBtn");
    var tb = document.getElementById("stopBtn");
    // 发送按钮不再隐藏：运行中点击它会把文字放进队列，等这轮结束自动发。
    if (sb) {
      setClass(sb, "hidden", false);
      setClass(sb, "queue-mode", !!running);
      sb.title = running ? "排队发送（当前任务结束后自动发送）" : "发送";
    }
    if (tb) setClass(tb, "hidden", !running);
  }


  /* ================= 顶栏整理：只留一个「设置」 ================= */

  /*
   * 顶栏原来排着 截图 / 上下文 / 界面上下文 / API(钥匙) / 设置 五个图标，
   * ⋯ 里又塞进了 API 管理、权限/设置、工具、显示开关……手机上两层菜单都太挤。
   *
   * 现在的分工：
   *   ⋯      = 当前模型 + 思考强度 + 设置（三个最常用的）
   *   设置   = 权限/设备、工具、对话显示、帮助（低频但需要时找得到）
   */
  function initTopbarCleanup() {
    var menu = document.getElementById("moreMenu");
    if (!menu) return;
    var api = document.getElementById("apiBtn");
    if (api) setClass(api, "hidden", true);      // API 管理已经并入设置里的「模型 / API 管理」
    // 桌面窗口操作在手机上无意义，直接移除
    // 桌面/AI 的截图提问入口在 Android 上不提供（AI 自己的 look() 截图工具不受影响）
    var shot = document.getElementById("shotAskBtn");
    if (shot) shot.remove();
    ["newWindowBtn", "quitBtn"].forEach(function (id) {
      var n = document.getElementById(id);
      if (n) n.remove();
    });
    // 两个窗口项都删掉后，"窗口"分组只剩一个空标题，去掉它和上面的分隔线。
    document.querySelectorAll("#moreMenu .more-group").forEach(function (g) {
      if ((g.textContent || "").trim() !== "窗口") return;
      var prev = g.previousElementSibling;
      if (prev && prev.classList && prev.classList.contains("more-sep")) prev.remove();
      g.remove();
    });
    var src = document.getElementById("settingsBtn");
    if (!src) return;
    setClass(src, "hidden", true);
    if (document.getElementById("androidSettingsItem")) return;
    var item = document.createElement("button");
    item.className = "more-item";
    item.id = "androidSettingsItem";
    item.setAttribute("role", "menuitem");
    item.innerHTML = '<svg class="icon"><use href="#i-settings"/></svg>设置';
    item.addEventListener("click", function (e) {
      e.stopPropagation();
      try { src.click(); } catch (err) {}
    });
    menu.appendChild(item);
  }

  /* ================= 设置 / 权限 合并 + 帮助中心 ================= */

  /*
   * 原生「权限 / 设置」面板曾经是 ⋯ 里的独立入口，和 Web 的「设置」并列；
   * 用户要在两个地方找东西。现在 ⋯ 只留一个「设置」，原生入口被移进设置面板的
   * 「权限与设备」一节——同一处能到所有设置，权限仍然是原生面板（录屏/无障碍
   * 必须由 Activity 拉起）。
   *
   * 低频项（AI 记忆 / 日程 / 收藏 / 折叠显示）也一起搬进来；常用项（模型、思考
   * 强度）留在 ⋯，免得每次都要先开设置。
   */
  function initSettingsMerge() {
    var body = document.querySelector("#settingsModal .modal-body");
    if (!body) return;
    // Android 上不可用的设置页：开机自启/AI 应用（桌面概念）和日志（没有该接口）。
    ["apps", "logs"].forEach(function (tab) {
      document.querySelectorAll('#settingsTabs [data-tab="' + tab + '"]').forEach(function (n) { n.remove(); });
    });
    ["setTabApps", "setTabLogs"].forEach(function (id) {
      var n = document.getElementById(id);
      if (n) n.remove();
    });
    // 如果上次停留在已删掉的页，回到模型页。
    var activeTab = document.querySelector("#settingsTabs .seg-item.selected");
    if (!activeTab || ["apps", "logs"].indexOf(activeTab.dataset.tab) >= 0) {
      try { if (typeof setSettingsTab === "function") setSettingsTab("model"); } catch (e) { }
    }
    // Android 没有 ASR 后端，麦克风按钮点开只会报错，直接移除。
    var mic = document.getElementById("micBtn");
    if (mic) mic.remove();
    // Enter 在 Android 是换行，桌面那行「Enter 发送」提示是错的，整行移除。
    var hint = document.querySelector("#inputBar .input-hint");
    if (hint) hint.remove();

    // 接口页：厂商预设/上下文窗口在 Android 没有实现，删掉入口；
    // 保留并接通「接口地址 + 模型」和 API Key。
    var preset = document.getElementById("providerPreset");
    if (preset) {
      var pl = preset.previousElementSibling;
      if (pl && pl.classList && pl.classList.contains("lbl")) pl.remove();
      var pn = document.getElementById("providerNote");
      if (pn) pn.remove();
      preset.remove();
    }
    var cw = document.getElementById("ctxWindowInput");
    if (cw) {
      var cl = cw.previousElementSibling;
      if (cl && cl.classList && cl.classList.contains("lbl")) cl.remove();
      var cn = document.getElementById("ctxWindowNote");
      if (cn) cn.remove();
      cw.remove();
    }
    var baseSave = document.getElementById("baseUrlSave");
    if (baseSave && baseSave.dataset.androidWired !== "1") {
      baseSave.dataset.androidWired = "1";
      baseSave.textContent = "保存接口与模型";
      var baseNote = baseSave.parentElement && baseSave.parentElement.querySelector(".muted");
      if (baseNote) baseNote.textContent = "地址 + 模型；Key 在下面单独保存";
      var baseInp = document.getElementById("baseUrlInput");
      var modelInp = document.getElementById("modelInput");
      if (typeof getConfig === "function") {
        getConfig().then(function (d) {
          if (!d) return;
          if (baseInp && !baseInp.value) baseInp.value = d.base_url || "";
          if (modelInp && !modelInp.value) modelInp.value = d.model || d.aim_model || "";
        }).catch(function () { });
      }
      baseSave.addEventListener("click", function () {
        var body = { base_url: (baseInp ? baseInp.value : "").trim() };
        var m = modelInp ? modelInp.value.trim() : "";
        if (m) body.model = m;
        fetch("/api/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(body),
        }).then(function (r) { return r.json(); }).then(function (d) {
          if (d && d.ok) {
            if (typeof config !== "undefined") {
              config.base_url = body.base_url;
              if (m) config.aim_model = m;
            }
            if (typeof toast === "function") toast("已保存");
            if (typeof loadModels === "function") loadModels({ silent: true });
          } else if (typeof toast === "function") toast("保存失败");
        }).catch(function () { if (typeof toast === "function") toast("保存失败"); });
      });
    }

    // 设置页描述文字精简：模型页只留「当前模型」。
    var modelLbl = document.querySelector("#setTabModel > .lbl");
    if (modelLbl && /当前模型/.test(modelLbl.textContent || "")) modelLbl.textContent = "当前模型";
    // Android 侧没有上下文压缩/旧工具输出缩写，隐藏这一节，避免开关无效。
    var ctxSeg = document.getElementById("ctxSlimSeg");
    if (ctxSeg) {
      var ctxLabel = ctxSeg.previousElementSibling;
      if (ctxLabel && ctxLabel.classList && ctxLabel.classList.contains("lbl")) ctxLabel.remove();
      var ctxNote = ctxSeg.nextElementSibling;
      if (ctxNote && ctxNote.classList && ctxNote.classList.contains("muted")) ctxNote.remove();
      ctxSeg.remove();
    }
    var extra = document.getElementById("androidSettingsExtra");
    if (!extra) {
      extra = document.createElement("div");
      extra.id = "androidSettingsExtra";
      extra.innerHTML =
        '<label class="lbl" style="margin-top:18px;">权限与设备</label>' +
        '<div class="android-settings-list" id="androidSettingsPerms"></div>' +
        '<label class="lbl" style="margin-top:16px;">工具</label>' +
        '<div class="android-settings-list" id="androidSettingsTools"></div>' +
        '<label class="lbl" style="margin-top:16px;">对话显示</label>' +
        '<div class="android-settings-list" id="androidSettingsDisplay"></div>' +
        '<label class="lbl" style="margin-top:16px;">帮助</label>' +
        '<div class="android-settings-list" id="androidSettingsHelp"></div>';
      body.appendChild(extra);
    }

    var perms = document.getElementById("androidSettingsPerms");
    var setup = document.getElementById("androidSetupBtn");
    if (setup && perms) {
      // 保留原有的 onclick="ChinAI3.openSetup()"，只改文案。
      setup.className = "more-item";
      setup.innerHTML =
        '<svg class="icon"><use href="#i-settings"/></svg>' +
        '<span>权限与设备</span>';
      setup.title = "打开设备权限与系统设置";
      if (setup.parentNode !== perms) perms.appendChild(setup);
    } else if (perms && !perms.querySelector(".android-perm-hint")) {
      // 浏览器里没有原生桥时，至少说明该做什么。
      var hint = document.createElement("div");
      hint.className = "android-perm-hint";
      hint.textContent = "录屏、无障碍、文件夹授权只能在手机 App 里设置。";
      perms.appendChild(hint);
    }

    var tools = document.getElementById("androidSettingsTools");
    ["memBtn", "schedBtn", "favBtn"].forEach(function (id) {
      var n = document.getElementById(id);
      if (n && tools && n.parentNode !== tools) tools.appendChild(n);
    });

    var display = document.getElementById("androidSettingsDisplay");
    ["androidExpandSteps", "androidFoldEvery", "androidAutoCollapse"].forEach(function (id) {
      var n = document.getElementById(id);
      if (n && display && n.parentNode !== display) display.appendChild(n);
    });

    // 背景在设置里本来就有黑白/彩色分段，⋯ 里那个重复的入口收起来。
    var bg = document.getElementById("bgToggleBtn");
    if (bg) setClass(bg, "hidden", true);

    // 只有一个 AI 应用 / 一个会话时，这两块是纯噪音；保留 DOM 让 app.js 的
    // 绑定不受影响，只隐藏。
    ["appPinList", "sysAppList"].forEach(function (id) {
      var el = document.getElementById(id);
      if (!el) return;
      setClass(el, "hidden", true);
      var prev = el.previousElementSibling;
      if (prev && prev.classList && prev.classList.contains("lbl")) setClass(prev, "hidden", true);
    });

    var help = document.getElementById("androidSettingsHelp");
    if (help && !document.getElementById("androidHelpBtn")) {
      var hb = document.createElement("button");
      hb.className = "more-item";
      hb.id = "androidHelpBtn";
      hb.innerHTML = '<svg class="icon"><use href="#i-book"/></svg>帮助中心';
      hb.addEventListener("click", function (e) {
        e.stopPropagation();
        openHelp();
      });
      help.appendChild(hb);
    }
  }

  function openHelp() {
    if (typeof openModal === "function") openModal("helpModal");
  }

  /**
   * 思考文字在实时更新时贴底。
   *
   * `.think-body` 有 max-height（320px）+ overflow:auto。思考边生成边长，内容
   * 早就超出可视高度，但 scrollTop 一直停在 0 —— 用户看到的是最开始那几行，
   * 后面的新字全在折叠线以下，观感就是"这块卡住了、根本没在动"，
   * 明明后端在往外吐字。所以流式思考必须跟着滚到底。
   *
   * 但用户手动往上翻的时候不能抢：他正在读前面那段，我们一贴底就把人拽回去了。
   * 所以记住"他是不是自己滚上去了"，滚回底部再恢复自动跟随。
   */
  function initThinkAutoScroll() {
    if (document._androidThinkScroll) return;
    document._androidThinkScroll = true;

    function streamingBodies() {
      var list = document.getElementById("msgList");
      if (!list) return [];
      return Array.prototype.slice.call(
        list.querySelectorAll(".think-box.streaming .think-body")
      );
    }

    function pin() {
      streamingBodies().forEach(function (b) {
        if (b._userScrolledUp) return;
        // +2 容差：亚像素和最后一行的高度差不算"用户滚上去了"
        var gap = b.scrollHeight - b.scrollTop - b.clientHeight;
        if (gap > 2) b.scrollTop = b.scrollHeight;
      });
    }

    // 用户的滚动意图：离开底部超过 24px 就算"在看前面的内容"。
    document.addEventListener("scroll", function (e) {
      var t = e.target;
      if (!t || !t.classList || !t.classList.contains("think-body")) return;
      var gap = t.scrollHeight - t.scrollTop - t.clientHeight;
      t._userScrolledUp = gap > 24;
    }, true);

    // 文字是整段重设的（textContent），所以内容一变就 childList 变更。
    // 用 rAF 合并同一帧内的多次变更，避免每个增量都触发布局。
    var pending = false;
    var mo = new MutationObserver(function () {
      if (pending) return;
      pending = true;
      (window.requestAnimationFrame || function (f) { setTimeout(f, 16); })(function () {
        pending = false;
        pin();
      });
    });
    var list = document.getElementById("msgList");
    if (list) mo.observe(list, { childList: true, subtree: true, characterData: true });

    // 兜底：思考块刚建出来时内容还是空的，MutationObserver 那一下可能赶不上。
    setInterval(pin, 700);
  }

  function initHelp() {
    var close = document.getElementById("helpClose");
    if (close && !close._androidHelp) {
      close._androidHelp = true;
      close.addEventListener("click", function () {
        if (typeof closeModal === "function") closeModal("helpModal");
      });
    }
    var ok = document.getElementById("helpOk");
    if (ok && !ok._androidHelp) {
      ok._androidHelp = true;
      ok.addEventListener("click", function () {
        if (typeof closeModal === "function") closeModal("helpModal");
      });
    }
    // 例子点一下就填进输入框：帮助中心不是说明书，是可直接用的起点。
    Array.prototype.forEach.call(document.querySelectorAll(".help-ex"), function (btn) {
      if (btn._androidHelp) return;
      btn._androidHelp = true;
      btn.addEventListener("click", function () {
        var q = btn.dataset.q || "";
        if (!q) return;
        if (typeof closeModal === "function") closeModal("helpModal");
        if (typeof input !== "undefined") {
          input.value = q;
          try { autosize(); } catch (e) { }
          input.focus();
          try { input.setSelectionRange(q.length, q.length); } catch (e) { }
        }
      });
    });
  }


  /* ================= 局域网消息（收件箱） ================= */

  /*
   * 别的设备往这台手机发消息时，服务端先写进收件箱。这里把它当作用户消息
   * 插进对话——AI 就能像平常一样看见并回应，而且会进入 messages，追问有上下文。
   */
  var lanSeq = 0;
  var lanBusy = false;
  // 收到的局域网消息是**给 AI 的任务**，不是只显示在屏幕上。
  var lanQueue = [];
  var lanFlushTimer = 0;

  function queueLanTask(text) {
    lanQueue.push(text);
    flushLanQueue();
  }

  function flushLanQueue() {
    if (!lanQueue.length) return;
    var busyNow = typeof generating !== "undefined" && generating;
    if (busyNow) {
      clearTimeout(lanFlushTimer);
      lanFlushTimer = setTimeout(flushLanQueue, 1500);
      return;
    }
    var next = lanQueue.shift();
    try {
      if (typeof send === "function") send({ reuse: next, keepInput: true });
      else return;
    } catch (e) { /* 发送失败就丢掉这条，别卡住队列 */ }
    if (lanQueue.length) {
      clearTimeout(lanFlushTimer);
      lanFlushTimer = setTimeout(flushLanQueue, 2500);
    }
  }

  function syncLanInbox() {
    if (lanBusy || typeof fetch !== "function") return;
    lanBusy = true;
    fetch("/api/lan/inbox?since=" + lanSeq, { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        lanBusy = false;
        (d.entries || []).forEach(function (e) {
          var seq = e && e.seq ? e.seq : 0;
          if (seq <= lanSeq) return;
          lanSeq = seq;
          // 自动执行：交给 send()，它会插入用户消息并跑一轮。
          var text = "【局域网·" + (e.from || "设备") + "】" + (e.text || "");
          try { queueLanTask(text); } catch (err) { /* 不该打断聊天 */ }
        });
      })
      .catch(function () { lanBusy = false; });
  }

  function scan() {
    var list = document.getElementById("msgList");
    if (!list) return;
    try { decorateCodeBlocks(); } catch (e) { /* 复制按钮不该打断渲染 */ }
    // 先把每条消息的 fkey 对齐到它的真实正文，再做后续处理。
    Array.prototype.forEach.call(list.querySelectorAll(".msg"), function (m) {
      try { syncFavKey(m); } catch (e) { /* 收藏状态不该打断渲染 */ }
    });
    Array.prototype.forEach.call(list.querySelectorAll(".msg.assistant"), function (m) {
      try { enhance(m); }
      catch (e) {
        // Never break the chat, but DO say so: a silent catch here once turned a
        // ReferenceError into "folding just stopped working".
        if (window.console && console.error) console.error("[android-ui] enhance failed", e);
      }
    });
    refreshStatus();
    try { watchSend(); maybeAutoContinue(); } catch (e) { /* never break the chat */ }
    try {
      initAttachMenu(); initDeepThink(); initExpandSteps(); initExpandTools();

      initModelAdmin(); initWebSettings();
      // 在动态菜单项创建之后搬家，否则它们会被重新追加回 ⋯。
      initSettingsMerge();
    } catch (e) { /* never break the chat */ }
  }


  /* ================= 模型勾选 & 联网设置（Android 专属） ================= */

  /*
   * 横竖屏切换时，计划面板的可用高度会变（30vh 在竖屏是 228px、横屏 130px）。
   * 重新算一次提示，不然会留着上一种朝向的"还有 N 项"或者干脆没提示。
   */
  (function watchPlanResize() {
    if (window._androidPlanResize) return;
    window._androidPlanResize = true;
    var t = 0;
    window.addEventListener("resize", function () {
      clearTimeout(t);
      t = setTimeout(function () {
        var panel = document.getElementById("androidPlan");
        if (panel) refreshPlanScrollHint(panel);
      }, 200);
    });
  })();


  // null = 还没从服务端读过；[] = 明确“一个都没勾”
  var enabledModels = null;

  function loadEnabled() {
    if (enabledModels) return Promise.resolve(enabledModels);
    return getConfig().then(function (d) {
      enabledModels = (d && Array.isArray(d.enabled_models)) ? d.enabled_models : [];
      return enabledModels;
    }).catch(function () { enabledModels = []; return enabledModels; });
  }

  /**
   * 给“模型管理”里每一行加一个勾选框。
   *
   * 勾上的模型才会出现在顶部的下拉框里 —— 服务商常常返回几十个模型，全塞进
   * <select> 里根本没法选。幂等：row.dataset.ck 保证重复扫描不会再插一个。
   */
  function decorateModelChecks() {
    var box = document.getElementById("aimModelList");
    if (!box) return;
    var rows = box.querySelectorAll(".model-item");
    if (!rows.length) return;
    loadEnabled().then(function (on) {
      Array.prototype.forEach.call(rows, function (row) {
        if (row.dataset.ck === "1") return;
        var nameEl = row.querySelector(".n");
        if (!nameEl) return;
        row.dataset.ck = "1";
        var name = (nameEl.textContent || "").trim();
        if (!name) return;
        var cb = document.createElement("input");
        cb.type = "checkbox";
        cb.className = "model-ck";
        // 一个都没勾 = 显示全部（旧行为），所以此时全部呈现为勾上。
        cb.checked = on.length === 0 || on.indexOf(name) >= 0;
        cb.title = "勾选的模型会出现在顶部下拉框";
        cb.addEventListener("click", function (e) { e.stopPropagation(); });
        cb.addEventListener("change", function () { saveModelChecks(name, cb.checked); });
        row.insertBefore(cb, row.firstChild);
      });
    });
  }

  function saveModelChecks(name, on) {
    var box = document.getElementById("aimModelList");
    var names = [];
    if (box) {
      Array.prototype.forEach.call(box.querySelectorAll(".model-item"), function (row) {
        var cb = row.querySelector(".model-ck");
        var n = row.querySelector(".n");
        if (cb && cb.checked && n) names.push((n.textContent || "").trim());
      });
    }
    enabledModels = names;
    try {
      fetch("/api/aim/models/enabled", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ models: names }),
      }).then(function () { refreshModelSelect(); }).catch(function () {});
    } catch (e) { /* 保存失败不阻断界面 */ }
    if (typeof toast === "function") {
      toast(names.length ? "已勾选 " + names.length + " 个模型" : "未勾选任何模型 · 显示全部");
    }
  }

  /** 勾选变化后，顶部下拉框要立刻跟着变。 */
  function refreshModelSelect() {
    var sel = document.getElementById("modelSelect");
    if (!sel || typeof fetch !== "function") return;
    fetch("/api/models").then(function (r) { return r.json(); }).then(function (d) {
      var list = (d && d.models) || [];
      if (!list.length) return;
      var cur = sel.value;
      sel.innerHTML = "";
      list.forEach(function (m) {
        var o = document.createElement("option");
        o.value = m; o.textContent = m;
        sel.appendChild(o);
      });
      if (list.indexOf(cur) >= 0) sel.value = cur;
    }).catch(function () {});
  }

  var webConfig = { mode: "device", style: "deepseek", base: "", keySet: false, strategy: "turbo" };
  var webLoaded = false;

  function initWebSettings() {
    var pane = document.getElementById("keysTabPane");
    if (!pane) return;
    if (!document.getElementById("webSettings")) {
      var box = document.createElement("div");
      box.id = "webSettings";
      box.innerHTML =
        '<div class="lbl" style="margin-top:14px;">联网方式</div>' +
        '<div class="seg" id="webModeSeg" style="margin-bottom:6px;">' +
          '<button class="chip seg-item" data-mode="device">本机</button>' +
          '<button class="chip seg-item" data-mode="api">服务商 API</button>' +
        '</div>' +
        '<div class="muted" id="webModeHint" style="font-size:12px;margin-bottom:8px;line-height:1.5;"></div>' +
        '<div id="webApiFields">' +
          '<select id="webStyle" class="search-in" style="margin-bottom:8px;" title="服务商">' +
            '<option value="deepseek">DeepSeek</option>' +
            '<option value="qwen">通义千问</option>' +
            '<option value="custom">自定义</option>' +
          '</select>' +
          '<select id="webStrategy" class="search-in" style="margin-bottom:8px;" title="搜索策略">' +
            '<option value="turbo">turbo</option>' +
            '<option value="max">max</option>' +
            '<option value="agent">agent</option>' +
          '</select>' +
          '<input id="webBase" class="search-in" style="margin-bottom:8px;" ' +
            'placeholder="接口地址（留空用服务商默认）" autocomplete="off">' +
          '<div style="display:flex;gap:6px;">' +
            '<input id="webKey" class="search-in" style="margin:0;flex:1;" type="password" ' +
              'placeholder="搜索 Key（留空 = 用模型 API Key）" autocomplete="off">' +
            '<button class="chip primary" id="webSave">保存</button>' +
          '</div>' +
        '</div>';
      pane.appendChild(box);

      document.querySelectorAll("#webModeSeg .seg-item").forEach(function (b) {
        b.addEventListener("click", function () {
          webConfig.mode = b.dataset.mode;
          renderWeb();
          postConfig({ web_mode: webConfig.mode });
        });
      });
      var save = document.getElementById("webSave");
      save.addEventListener("click", function () {
        var style = document.getElementById("webStyle").value;
        var base = (document.getElementById("webBase").value || "").trim();
        var key = (document.getElementById("webKey").value || "").trim();
        webConfig.style = style;
        webConfig.base = base;
        var body = { web_api_style: style, web_api_base: base };
        // An empty field means "leave the saved key alone", not "delete it" —
        // the key is never sent back to the page, so it cannot be pre-filled.
        if (key) { webConfig.keySet = true; body.web_api_key = key; }
        postConfig(body);
        document.getElementById("webKey").value = "";
        if (typeof toast === "function") toast("联网设置已保存");
      });
    }
    renderWeb();
    // scan() runs on every mutation, so read /api/config exactly once.
    if (webLoaded) return;
    webLoaded = true;
    getConfig().then(function (d) {
      if (!d) return;
      webConfig.mode = d.web_mode || "device";
      webConfig.style = d.web_api_style || "tavily";
      webConfig.base = d.web_api_base || "";
      webConfig.keySet = !!d.web_api_key_set;
      webConfig.strategy = d.web_search_strategy || "turbo";
      var st = document.getElementById("webStyle");
      var bs = document.getElementById("webBase");
      var sg = document.getElementById("webStrategy");
      if (st) st.value = webConfig.style;
      if (bs) bs.value = webConfig.base;
      if (sg) sg.value = webConfig.strategy;
      renderWeb();
    }).catch(function () {});
  }

  function renderWeb() {
    var api = webConfig.mode === "api";
    document.querySelectorAll("#webModeSeg .seg-item").forEach(function (b) {
      setClass(b, "selected", b.dataset.mode === webConfig.mode);
    });
    var fields = document.getElementById("webApiFields");
    if (fields) setClass(fields, "hidden", !api);
    // 搜索策略只有千问的 enable_search 用得上。
    var sg = document.getElementById("webStrategy");
    if (sg) setClass(sg, "hidden", webConfig.style !== "qwen");
    var base = document.getElementById("webBase");
    if (base) {
      base.placeholder = webConfig.style === "custom"
        ? "服务地址，如 https://your-proxy.example.com"
        : "接口地址（留空用服务商默认）";
    }
    var hint = document.getElementById("webModeHint");
    if (!hint) return;
    if (!api) {
      hint.textContent = "由手机自己搜索（Bing RSS）并下载网页正文。";
      return;
    }
    var keyNote = webConfig.keySet ? "（已填独立 Key）" : "（未填 Key 时用模型 API Key）";
    if (webConfig.style === "qwen") {
      hint.textContent = "搜索由通义千问服务端完成（enable_search），模型回答时自己联网" + keyNote +
        "；抓取仍在本机——Chat Completions 没有抓取接口。";
    } else if (webConfig.style === "custom") {
      hint.textContent = "地址需实现 /v1/tools/search 与 /v1/tools/fetch（同 DeepSeek），搜索和抓取都在那边完成" + keyNote + "。";
    } else {
      hint.textContent = "搜索和抓取都由 DeepSeek 的 /v1/tools 完成，手机不访问目标网站" + keyNote + "。";
    }
  }

  function initModelAdmin() {
    var modal = document.getElementById("modelsModal");
    if (!modal || modal.dataset.admin === "1") return;
    modal.dataset.admin = "1";
    if (window.MutationObserver) {
      new MutationObserver(function () {
        try { decorateModelChecks(); } catch (e) { /* 不影响聊天 */ }
      }).observe(modal, { childList: true, subtree: true });
    }
    decorateModelChecks();
  }

  /* ================= 实时执行计划（输入框上方） ================= */

  /*
   * planSet / planUpdate 是阻塞工具，没法往流里写事件；这里每秒拉一次快照。
   * 手机屏幕窄，做成「一行摘要 + 展开看完整列表」：默认展开，用户点标题可收起。
   */
  var androidPlanSig = "";
  var androidPlanExpanded = true;
  /** 用户手动关掉的那一版计划（签名）。同一个计划别自己蹦回来。 */
  var androidPlanDismissed = "";

  function ensureAndroidPlan() {
    var footer = document.getElementById("inputBar");
    if (!footer) return null;
    var panel = document.getElementById("androidPlan");
    if (panel) return panel;
    panel = document.createElement("div");
    panel.id = "androidPlan";
    panel.className = "android-plan hidden";
    panel.innerHTML =
      '<button type="button" class="android-plan-head" id="androidPlanHead">' +
        '<span class="android-plan-badge">任务拆解</span>' +
        '<span class="android-plan-count" id="androidPlanCount"></span>' +
        '<span class="android-plan-current" id="androidPlanCurrent"></span>' +
        '<span class="android-plan-chev" id="androidPlanChev">⌄</span>' +
      '</button>' +
      // 关闭按钮和 head 平级：<button> 里不能再嵌 <button>
      '<button type="button" class="android-plan-close" id="androidPlanClose" ' +
        'title="隐藏计划" aria-label="隐藏计划">' +
        '<svg class="icon"><use href="#i-x"/></svg></button>' +
      '<div class="android-plan-body" id="androidPlanBody">' +
        '<div class="android-plan-title" id="androidPlanTitle"></div>' +
        '<ol class="android-plan-steps" id="androidPlanSteps"></ol>' +
      '</div>' +
      // 底部提示条：绝对定位在面板下沿，不会插进文字里
      '<div class="android-plan-more hidden" id="androidPlanMore"></div>';
    var card = footer.querySelector(".input-card");
    if (card) footer.insertBefore(panel, card);
    else footer.appendChild(panel);
    /*
     * 横屏（视口很矮）默认只显示标题行。
     *
     * 实测 1016x516：展开的计划面板 168px + 输入框 76px = 244px，占掉 56%
     * 屏幕，聊天区只剩一条缝。所以矮屏下先收起，想看得点一下标题。
     */
    if (window.innerHeight && window.innerHeight < 620) androidPlanExpanded = false;

    var head = panel.querySelector("#androidPlanHead");
    if (head) head.addEventListener("click", function () {
      androidPlanExpanded = !androidPlanExpanded;
      setClass(panel.querySelector("#androidPlanBody"), "hidden", !androidPlanExpanded);
      var chev = panel.querySelector("#androidPlanChev");
      if (chev) chev.textContent = androidPlanExpanded ? "⌄" : "›";
      refreshPlanScrollHint(panel);
    });

    var scrollBody = panel.querySelector("#androidPlanBody");
    if (scrollBody) {
      scrollBody.addEventListener("scroll", function () {
        refreshPlanScrollHint(panel);
      }, { passive: true });
    }
    var cls = panel.querySelector("#androidPlanClose");
    if (cls) cls.addEventListener("click", function (e) {
      e.stopPropagation();
      e.preventDefault();
      // 记住"这一版被关掉了"：不然下一次轮询（每秒一次）又把它拉回屏幕
      androidPlanDismissed = androidPlanSig;
      setClass(panel, "hidden", true);
    });
    return panel;
  }

  function renderAndroidPlan(p) {
    var panel = ensureAndroidPlan();
    if (!panel) return;
    if (!p || !p.total) {
      setClass(panel, "hidden", true);
      // 计划清空 → 下次有新计划时重新显示
      androidPlanDismissed = "";
      return;
    }
    // 用户关掉过这一版就先别弹回来（计划内容一变，签名也会变，会自动显示）
    if (androidPlanSig && androidPlanSig === androidPlanDismissed) {
      setClass(panel, "hidden", true);
      return;
    }
    setClass(panel, "hidden", false);
    var count = panel.querySelector("#androidPlanCount");
    if (count) count.textContent = (p.done || 0) + "/" + p.total;
    var steps = p.steps || [];
    var current = "";
    for (var i = 0; i < steps.length; i++) {
      if (steps[i] && steps[i].status === "doing") { current = steps[i].text || ""; break; }
    }
    if (!current) {
      for (var j = 0; j < steps.length; j++) {
        if (steps[j] && steps[j].status !== "done") { current = steps[j].text || ""; break; }
      }
    }
    if (!current) current = "全部完成";
    var curEl = panel.querySelector("#androidPlanCurrent");
    if (curEl) curEl.textContent = current;
    var titleEl = panel.querySelector("#androidPlanTitle");
    if (titleEl) titleEl.textContent = p.title || "任务拆解";
    var list = panel.querySelector("#androidPlanSteps");
    if (list) {
      list.innerHTML = "";
      steps.forEach(function (s, idx) {
        var li = document.createElement("li");
        li.className = "android-plan-step " + (s.status || "todo");
        var mark = document.createElement("span");
        mark.className = "android-plan-mark " + (s.status || "todo");
        mark.textContent = s.status === "done" ? "✓"
          : s.status === "doing" ? "›"
          : s.status === "blocked" ? "!"
          : "○";
        var body = document.createElement("span");
        body.className = "android-plan-text";
        body.textContent = (idx + 1) + ". " + (s.text || "");
        var note = document.createElement("span");
        note.className = "android-plan-note";
        note.textContent = s.note || "";
        if (!note.textContent) note.style.display = "none";
        body.appendChild(note);
        li.append(mark, body);
        list.appendChild(li);
      });
    }
    var body = panel.querySelector("#androidPlanBody");
    setClass(body, "hidden", !androidPlanExpanded);
    var chev = panel.querySelector("#androidPlanChev");
    if (chev) chev.textContent = androidPlanExpanded ? "⌄" : "›";
    setClass(panel, "has-blocked", steps.some(function (s) { return s && s.status === "blocked"; }));
    refreshPlanScrollHint(panel);
  }

  /**
   * 内容超出可视高度时，给一个"还能往下滑"的提示。
   *
   * 手机上没有滚动条：最后一行被 max-height 截断时，用户只会觉得"渲染坏了"，
   * 而不是"可以滑"。所以底部压一层渐变 + 一行「↓ 还有 N 项」，滚到底就收起来。
   */
  function refreshPlanScrollHint(panel) {
    if (!panel) return;
    var body = panel.querySelector("#androidPlanBody");
    var more = panel.querySelector("#androidPlanMore");
    if (!body || !more) return;

    // 收起状态：不需要提示
    if (body.classList.contains("hidden")) {
      body.classList.remove("scrollable");
      setClass(more, "hidden", true);
      return;
    }

    var over = body.scrollHeight - body.clientHeight;
    // 滚到接近底部就不用再提示了
    var atBottom = body.scrollTop + body.clientHeight >= body.scrollHeight - 8;

    if (over <= 2 || atBottom) {
      body.classList.remove("scrollable");
      setClass(more, "hidden", true);
      return;
    }

    // 还有几项没露出来：从后往前数，底部被挡住的都算
    var items = panel.querySelectorAll("#androidPlanSteps li");
    var remain = 0;
    var br = body.getBoundingClientRect();
    for (var i = items.length - 1; i >= 0; i--) {
      var r = items[i].getBoundingClientRect();
      if (r.top >= br.bottom) remain++;
      else break;
    }
    if (remain <= 0) remain = 1;

    body.classList.add("scrollable");
    more.textContent = "↓ 还有 " + remain + " 项";
    setClass(more, "hidden", false);
  }

  function pollAndroidPlan() {
    if (typeof fetch !== "function") return;
    fetch("/api/plan", { cache: "no-store" })
      .then(function (r) { return r.json(); })
      .then(function (p) {
        if (!p) return;
        var sig = JSON.stringify({
          t: p.title || "",
          d: p.done || 0,
          n: p.total || 0,
          s: (p.steps || []).map(function (x) { return [x.text, x.status, x.note]; }),
        });
        if (sig === androidPlanSig) return;
        androidPlanSig = sig;
        renderAndroidPlan(p);
      })
      .catch(function () { });
  }

  /**
   * 手机/平板窄屏默认收起侧栏抽屉。
   * 桌面 app.js 只在 ≤760 自动收起，而 Android 抽屉在 ≤900 就已生效；
   * 不补这一步，横屏手机一打开就被侧栏盖住。
   */
  function initMobileSidebarDefault() {
    function apply() {
      try {
        if (window.innerWidth <= 900 && typeof config !== "undefined" && config.sidebar_open) {
          config.sidebar_open = false;
          if (typeof updateSidebar === "function") updateSidebar();
        }
      } catch (e) { }
    }
    // 等 app.js 从 /api/config 拉回 sidebar_open
    setTimeout(apply, 1000);
    // 只处理横竖屏切换；键盘弹出也会触发 resize，不能在 resize 里反复关抽屉。
    window.addEventListener("orientationchange", function () { setTimeout(apply, 300); });
  }

  function boot() {
    scan();
    try { restoreTranscript(); } catch (e) { /* 恢复失败不影响新对话 */ }
    // 全平台任务拆解：输入框上方显示计划，每秒刷新进度。
    try { ensureAndroidPlan(); pollAndroidPlan(); setTimeout(pollAndroidPlan, 200); } catch (e) { /* 不影响聊天 */ }
    var list = document.getElementById("msgList");
    if (list && window.MutationObserver) {
      // 加载长历史时每条消息都会触发一次 mutation。以前每次直接跑 scan()，
      // 而 scan() 又改 DOM，等于把一次加载放大成成百上千次全量扫描——切对话会卡死。
      var scanPending = 0;
      var scheduleScan = function () {
        if (scanPending) return;
        scanPending = (window.requestAnimationFrame || function (f) { return setTimeout(f, 16); })(function () {
          scanPending = 0;
          try { scan(); } catch (e) { }
        });
      };
      new MutationObserver(scheduleScan).observe(list, {
        // childList/subtree only. Watching class attributes made the observer
        // fire on this script's own writes, which is how a stray classList call
        // turned into a loop that never yielded.
        childList: true, subtree: true,
      });
    }
    // The elapsed counter, and "did the turn just end?", have to be answered
    // even when no mutation fires — the stop button lives outside #msgList.
    setInterval(function () {
      refreshStatus();
      try { maybeAutoContinue(); } catch (e) { /* never break the chat */ }
      try { syncMiniMessages(); } catch (e) { /* never break the chat */ }
      try { attachRunningTurn(); } catch (e) { /* never break the chat */ }
      try { syncLanInbox(); } catch (e) { /* never break the chat */ }
      try { pollAndroidPlan(); } catch (e) { /* 计划面板失败不影响聊天 */ }
    }, 1000);
    try {
      initModelAdmin(); initWebSettings(); initTextSelection();
      initEnterNewline(); initModalBackdropGuard(); initSidebarSwipe();
      initTopbarCleanup(); initHelp(); initModalStacking(); initThinkAutoScroll();
      initBackHandler(); initSidebarClose(); initMobileSidebarDefault();
    } catch (e) { /* 不影响聊天 */ }
    // A background WebView throttles timers, so messages sent from the floating
    // window during that time are not picked up. Sync the moment we are visible
    // again — otherwise continuing the conversation here loses that context.
    document.addEventListener("visibilitychange", function () {
      if (!document.hidden) {
        try { syncMiniMessages(); } catch (e) { /* never break the chat */ }
      }
    });
    window.addEventListener("focus", function () {
      try { syncMiniMessages(); } catch (e) { /* never break the chat */ }
    });
    window.addEventListener("load", scan);
    // Loading a conversation from history replaces the whole list.
    document.addEventListener("click", function () { setTimeout(scan, 0); }, true);
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", boot);
  } else {
    boot();
  }
})();
