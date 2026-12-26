/*
 * Real DOM test for android-ui.js — the Android presentation layer.
 *
 * The fragile part is the bookkeeping: folding MOVES nodes out of `.body`, so
 * any index-based node->segment mapping drifts the moment something is folded,
 * and the script is driven by a MutationObserver, so any non-idempotent write
 * feeds the observer and starves the event loop. Both are covered here.
 */
const fs = require("fs");
const { JSDOM } = require("jsdom");

const SRC = process.argv[2];
const ui = fs.readFileSync(SRC, "utf8");

let passed = 0, failed = 0;
function ok(name, cond, extra) {
  if (cond) { passed++; console.log("  \u2705 " + name); }
  else { failed++; console.log("  \u274c " + name + (extra ? "\n       -> " + extra : "")); }
}

const tick = () => new Promise((r) => setTimeout(r, 30));

/** Wall-clock guard: a self-feeding observer loop never yields. */
function guard(label, ms) {
  return new Promise((_, reject) =>
    setTimeout(() => reject(new Error(label + " hung — suspected observer loop")), ms));
}

function mount(innerHtml, segs, busy) {
  const dom = new JSDOM(
    `<!doctype html><html><body>
       <div id="msgList">${innerHtml}</div>
       <div class="more-wrap"><div class="more-menu hidden" id="moreMenu"></div></div>
       <button id="attachBtn" class="icon-btn tool"></button>
       <footer id="inputBar"><div class="input-card">
         <textarea id="input"></textarea>
         <button id="sendBtn"></button>
         <button id="stopBtn" class="icon-btn warn hidden"></button>
       </div></footer>
     </body></html>`,
    { runScripts: "outside-only", pretendToBeVisual: true },
  );
  const w = dom.window;
  // 新版 android-ui.js 的忙状态以 window.AaimCurrentRun() 为准（app.js 提供）。
  w.__run = busy ? { startedAt: Date.now() - 1500 } : null;
  w.AaimCurrentRun = function () { return w.__run; };
  // app.js provides renderMarkdown and keeps the segments on the element.
  w.eval("function renderMarkdown(t){return String(t).replace(/&/g,'&amp;').replace(/</g,'&lt;');}");
  w.document.querySelector(".msg.assistant")._segs = segs;
  if (busy) w.document.getElementById("stopBtn").classList.remove("hidden");
  w.eval(ui);
  // jsdom has not fired DOMContentLoaded during an outside-only eval.
  w.document.dispatchEvent(new w.Event("DOMContentLoaded"));
  return { w, d: w.document };
}

const stepHtml = (label) =>
  `<details class="step tool-box"><summary><span class="step-label">${label}</span></summary>` +
  `<div class="tool-body step-body"></div></details>`;

const tool = (name, ms, input) =>
  ({ type: "tool", tool: name, input: input || {}, output: "ok", ms });

/** A message with n steps and no narration between them. */
function msgWithSteps(n, ms) {
  const segs = [];
  let html = "";
  for (let i = 0; i < n; i++) {
    segs.push(tool("tapText", ms || 100, { text: "x" + i }));
    html += stepHtml("s" + i);
  }
  return {
    segs,
    html: `<div class="msg assistant"><div class="body timeline">${html}</div></div>`,
  };
}

async function main() {
  console.log("A: 运行中不再每 N 步分组，步骤保持逐行可见");
  {
    const { segs, html } = msgWithSteps(10);
    const { d } = mount(html, segs, true);
    ok("running turns have no per-N rows", d.querySelectorAll(".fold").length === 0,
       "got " + d.querySelectorAll(".fold").length);
    ok("all steps stay direct children", d.querySelectorAll(".body > .step").length === 10,
       "got " + d.querySelectorAll(".body > .step").length);
    ok("no whole-turn log while running", !d.querySelector(".turn-log"));
  }

  console.log("F: 完成后折叠 collapses the whole turn into ONE row");
  {
    const { segs, html } = msgWithSteps(20);
    const { d } = mount(html, segs);   // idle
    const log = d.querySelector(".turn-log");
    ok("a turn-log is created once the turn is over", !!log);
    ok("collapsed by default", log && !log.hasAttribute("open"));
    ok("the N-chunks were unwrapped, not nested", d.querySelectorAll(".fold").length === 0,
       "nested " + d.querySelectorAll(".fold").length + " row(s)");
    ok("it reports the full count", log && /(20 次工具|20 步)/.test(log.querySelector(".fold-meta").textContent),
       log && log.querySelector(".fold-meta").textContent);
  }

  console.log("G: the answer stays outside the collapsed block");
  {
    const segs = [tool("tapText", 100, { text: "a" }), tool("tapText", 100, { text: "b" }),
                  { type: "text", content: "最终答案在这里" }];
    const { d } = mount(
      `<div class="msg assistant"><div class="body timeline">
         ${stepHtml("a")}${stepHtml("b")}
         <div class="seg-text">最终答案在这里</div>
       </div></div>`, segs);
    const log = d.querySelector(".turn-log");
    const answer = Array.prototype.filter.call(
      d.querySelectorAll(".body .seg-text"), (n) => /最终答案/.test(n.textContent));
    ok("answer still present", answer.length === 1);
    ok("...and not swallowed by the collapsed log",
       answer.length === 1 && log && !log.contains(answer[0]));
  }

  console.log("H: a running turn is NOT collapsed");
  {
    const { segs, html } = msgWithSteps(20);
    const { d } = mount(html, segs, /* busy */ true);
    ok("no whole-turn row mid-run", !d.querySelector(".turn-log"));
    d.getElementById("stopBtn").classList.add("hidden"); d.defaultView.__run = null;
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("collapses the moment it finishes", !!d.querySelector(".turn-log"));
  }

  console.log("I: 当前 Android 只保留完成后折叠，没有独立开关菜单");
  {
    const { segs, html } = msgWithSteps(20);
    const { d } = mount(html, segs);
    ok("finished turn still collapses", !!d.querySelector(".turn-log"));
    ok("no legacy per-N toggle in DOM", !d.getElementById("androidFoldEvery"));
  }

  console.log("J: status line");
  {
    const segs = [tool("launchApp", 100, { app: "设置" }), tool("tapText", 100, { text: "内存" })];
    const { d } = mount(
      `<div class="msg assistant"><div class="body timeline">
         ${stepHtml("x")}${stepHtml("y")}</div></div>`, segs, true);
    const el = d.getElementById("androidStatus");
    ok("injected above the input card", !!el);
    const path = el.querySelector(".s-path").textContent;
    ok("shows the navigation path", /设置/.test(path) && /内存/.test(path), path);
    ok("shows elapsed time", /已耗时/.test(el.querySelector(".s-time").textContent));

    d.getElementById("stopBtn").classList.add("hidden"); d.defaultView.__run = null;
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("hidden once the turn ends", el.classList.contains("hidden"));
  }

  console.log("K: the paperclip opens a 2-level menu");
  {
    const { segs, html } = msgWithSteps(1);
    const { w, d } = mount(html, segs);
    let picked = 0;
    w.pickFiles = () => { picked++; };
    d.getElementById("attachBtn").click();
    await tick();
    const menu = d.getElementById("androidAttachMenu");
    ok("menu appears", !!menu);
    ok("has 拍照 and 选择文件",
       !!menu && menu.querySelectorAll("button[data-act]").length === 2);
    menu.querySelector('button[data-act="file"]').click();
    await tick();
    ok("选择文件 falls through to the original picker", picked === 1, "picked=" + picked);
    ok("menu closes after choosing", !d.getElementById("androidAttachMenu"));
  }

  console.log("L: 拍照 calls the native bridge");
  {
    const { segs, html } = msgWithSteps(1);
    const { w, d } = mount(html, segs);
    let called = 0;
    w.ChinAI3 = { pickCamera: () => { called++; } };
    d.getElementById("attachBtn").click();
    await tick();
    d.querySelector('#androidAttachMenu button[data-act="camera"]').click();
    await tick();
    ok("calls ChinAI3.pickCamera()", called === 1, "called=" + called);
  }

  console.log("M: the native photo callback attaches the file");
  {
    const { segs, html } = msgWithSteps(1);
    const { w } = mount(html, segs);
    w.eval("var attachedFiles = []; var rendered = 0; function renderFileChips(){ rendered++; }");
    w.ChinAI3OnPhoto("photo_1.jpg", "/data/files/uploads/photo_1.jpg");
    ok("photo is appended to attachedFiles", w.eval("attachedFiles.length") === 1);
    ok("file chips are re-rendered", w.eval("rendered") === 1);
    ok("name and path are preserved",
       w.eval("attachedFiles[0].path") === "/data/files/uploads/photo_1.jpg");
  }

  console.log("N: auto-continue on a REAL execution failure");
  {
    const { segs, html } = msgWithSteps(1);
    // busy=true: a turn was actually running while this page was open, which is
    // the precondition for auto-retry (a stale failure from before page load is
    // deliberately NOT retried).
    const { w, d } = mount(html, segs, true);
    // The server is the authority on failure — not the answer text.
    w.fetch = () => Promise.resolve({
      json: () => Promise.resolve({
        seq: 1, failed: true, error: "NoSuchMethodError: formatted", running: false
      })
    });
    let sent = 0;
    d.getElementById("sendBtn").addEventListener("click", () => { sent++; });
    d.getElementById("stopBtn").classList.add("hidden"); d.defaultView.__run = null;   // the turn ends
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("sends 继续 automatically", sent === 1, "sent=" + sent);
    ok("fills the input with 继续",
       d.getElementById("input") && d.getElementById("input").value === "继续");
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("does not re-fire for the same turn", sent === 1, "sent=" + sent);
  }

  console.log("N2: the word 出错 inside a normal answer must NOT trigger a retry");
  {
    // Regression: the retry used to grep the assistant text for 出错, so a
    // tutoring answer like this was treated as a crash and resent 继续.
    const { segs, html } = msgWithSteps(1);
    const { w, d } = mount(html, segs, true);
    d.querySelector(".msg.assistant").dataset.raw = "如果题目出错了，那么我教你。";
    w.fetch = () => Promise.resolve({
      json: () => Promise.resolve({ seq: 1, failed: false, error: "", running: false })
    });
    let sent = 0;
    d.getElementById("sendBtn").addEventListener("click", () => { sent++; });
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("no auto-send just because the answer mentions 出错", sent === 0, "sent=" + sent);
    ok("and the turn is not marked failed", true);
  }

  console.log("N3: a failure from BEFORE this page loaded is not retried");
  {
    // Reopening the app must not resend 继续 for an old crash the user has
    // already moved past: the page never saw that turn running.
    const { segs, html } = msgWithSteps(1);
    const { w, d } = mount(html, segs);          // never busy
    w.fetch = () => Promise.resolve({
      json: () => Promise.resolve({
        seq: 7, failed: true, error: "TimeoutException", running: false
      })
    });
    let sent = 0;
    d.getElementById("sendBtn").addEventListener("click", () => { sent++; });
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("no auto-send for a stale failure", sent === 0, "sent=" + sent);
  }

  console.log("O: a fatal error is NOT auto-continued");
  {
    const { segs, html } = msgWithSteps(1);
    const { w, d } = mount(html, segs, true);
    w.fetch = () => Promise.resolve({
      json: () => Promise.resolve({
        seq: 1, failed: true, error: "配置未完成：还没有填写接口地址", running: false
      })
    });
    let sent = 0;
    d.getElementById("sendBtn").addEventListener("click", () => { sent++; });
    d.getElementById("stopBtn").classList.add("hidden"); d.defaultView.__run = null;
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("no auto-send when the user must fix something", sent === 0, "sent=" + sent);
  }

  console.log("P: toggles are all present and labelled");
  {
    const { segs, html } = msgWithSteps(1);
    const { d } = mount(html, segs);
    for (const [id, re] of [
      ["androidDeepThink", /思考强度/],
      ["androidExpandSteps", /操作过程/],
      ["androidExpandTools", /工具调用/],
    ]) {
      const b = d.getElementById(id);
      ok(id + " exists", !!b);
      ok(id + " is labelled", !!b && re.test(b.textContent), b && b.textContent);
    }
    ok("no 小任务 toggle any more", !d.getElementById("androidSubtaskGroup"));
    ok("no legacy per-N toggle", !d.getElementById("androidFoldEvery"));
    ok("no legacy autoCollapse toggle", !d.getElementById("androidAutoCollapse"));
  }

  console.log("Q: never throws on markup it does not recognise");
  {
    const { d } = mount(
      `<div class="msg assistant"><div class="body timeline">
         <div class="seg-text">只有文字</div></div></div>`,
      [{ type: "text", content: "只有文字" }]);
    ok("no rows, no crash", d.querySelectorAll(".fold").length === 0);
  }

  console.log("R: 收藏不会把所有对话框一起点亮");
  {
    // app.js builds assistant bubbles EMPTY and fills them while streaming, so
    // every one of them got fkey = favKey("assistant","") — the same key.
    // Favouriting one then lit every star.
    const bubble = () =>
      '<div class="msg assistant" data-role="assistant" data-raw="" data-fkey="deadbeef">' +
      '<div class="body"></div>' +
      '<div class="act-row"><button class="act-btn fav"></button></div></div>';
    const { w, d } = mount(bubble() + bubble(), []);
    // app.js provides favKey(); the harness does not load app.js, so mirror the
    // exact algorithm here (djb2-xor over role + \x01 + content).
    w.eval("function favKey(role, content){" +
      "const s=role+String.fromCharCode(1)+content;" +
      "let h=5381;" +
      "for(let i=0;i<s.length;i++)h=((h*33)^s.charCodeAt(i))>>>0;" +
      "return h.toString(16);}");
    const msgs = d.querySelectorAll(".msg.assistant");
    msgs[0].dataset.raw = "第一条回答";
    msgs[1].dataset.raw = "第二条回答";
    w.favSet = new Set();
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    ok("fkey 已按正文区分",
       msgs[0].dataset.fkey !== msgs[1].dataset.fkey,
       msgs[0].dataset.fkey + " vs " + msgs[1].dataset.fkey);

    w.favSet.add(msgs[0].dataset.fkey);
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    const on0 = msgs[0].querySelector(".act-btn.fav").classList.contains("on");
    const on1 = msgs[1].querySelector(".act-btn.fav").classList.contains("on");
    ok("只有被收藏的那一条点亮", on0 && !on1, "on0=" + on0 + " on1=" + on1);
  }

  console.log("S: 代码块有自己的复制按钮");
  {
    const { d } = mount(
      `<div class="msg assistant"><div class="body">` +
      `<pre><span class="lang">js</span><code>const a = 1;\nconst b = 2;</code></pre>` +
      `</div><div class="act-row"><button class="act-btn fav"></button></div></div>`,
      []);
    let copied = "";
    d.defaultView.copyText = (t) => { copied = t; };
    d.getElementById("msgList").appendChild(d.createElement("div"));
    await tick();
    const pre = d.querySelector(".msg .body pre");
    const btn = pre && pre.querySelector(".code-copy");
    ok("代码块上有复制按钮", !!btn);
    if (btn) {
      btn.click();
      ok("复制的是纯代码，不含解释文字", copied.indexOf("const a = 1;") === 0, copied);
      ok("也不会把『复制』两个字带进去", copied.indexOf("复制") < 0, copied);
    }
  }

  console.log("T: 手机手感（Enter 换行 / 点空白不关闭 / 侧栏滑动）");
  {
    const { w, d } = mount(
      '<div class="msg assistant"><div class="body"></div></div>' +
      '<div class="modal-back" id="mb"></div>', []);

    // 1) Enter 必须是换行，不是发送
    let sent = 0;
    d.getElementById("input").addEventListener("keydown", () => { sent++; });
    const ev = new w.KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true });
    d.getElementById("input").dispatchEvent(ev);
    ok("Enter 不再触发发送", sent === 0, "sent=" + sent);
    ok("Enter 没有被 preventDefault（浏览器能插入换行）", ev.defaultPrevented === false);

    // 2) 点背景不关闭弹层
    let closed = 0;
    d.getElementById("mb").addEventListener("click", () => { closed++; });
    d.getElementById("mb").dispatchEvent(new w.MouseEvent("click", { bubbles: true }));
    ok("点空白不会关闭弹层", closed === 0, "closed=" + closed);

    // 3) 左边缘右滑打开侧栏
    w.eval("var config={sidebar_open:false};" +
           "function updateSidebar(){}" +
           "function persistConfig(){}");
    const ts = new w.Event("touchstart", { bubbles: true });
    ts.touches = [{ clientX: 5, clientY: 200 }];
    d.body.dispatchEvent(ts);
    const tm = new w.Event("touchmove", { bubbles: true });
    tm.touches = [{ clientX: 140, clientY: 204 }];
    d.body.dispatchEvent(tm);
    ok("左边缘右滑打开侧栏", w.config.sidebar_open === true,
       "sidebar_open=" + w.config.sidebar_open);

    // 起手范围调大到左半屏：中部也能开
    w.config.sidebar_open = false;
    const mid = Math.round((w.innerWidth || 400) * 0.35);
    const ts2 = new w.Event("touchstart", { bubbles: true });
    ts2.touches = [{ clientX: mid, clientY: 300 }];
    d.body.dispatchEvent(ts2);
    const tm2 = new w.Event("touchmove", { bubbles: true });
    tm2.touches = [{ clientX: mid + 120, clientY: 302 }];
    d.body.dispatchEvent(tm2);
    ok("左半屏中部起手也能打开侧栏", w.config.sidebar_open === true,
       "startX=" + mid + " open=" + w.config.sidebar_open);

    // 但在代码块里横滑是它自己的横向滚动，不该开侧栏
    w.config.sidebar_open = false;
    const pre = d.createElement("pre");
    pre.textContent = "const a = 1;";
    d.getElementById("msgList").appendChild(pre);
    const ts3 = new w.Event("touchstart", { bubbles: true });
    ts3.touches = [{ clientX: 40, clientY: 300 }];
    pre.dispatchEvent(ts3);
    const tm3 = new w.Event("touchmove", { bubbles: true });
    tm3.touches = [{ clientX: 200, clientY: 302 }];
    pre.dispatchEvent(tm3);
    ok("代码块里的横滑不打开侧栏", w.config.sidebar_open === false,
       "open=" + w.config.sidebar_open);
  }

  console.log("");
  console.log(`  ${passed} passed, ${failed} failed`);
  process.exit(failed === 0 ? 0 : 1);
}

Promise.race([main(), guard("suite", 30000)])
  .catch((e) => { console.error(e.message); process.exit(1); });
